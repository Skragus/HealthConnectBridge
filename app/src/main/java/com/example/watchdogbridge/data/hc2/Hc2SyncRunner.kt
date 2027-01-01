package com.example.watchdogbridge.data.hc2

import android.content.Context
import com.example.healthconnectbridge.BuildConfig
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.export.RoomExportStore
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.data.local.Hc2PendingAck
import com.example.watchdogbridge.network.Hc2Api
import com.example.watchdogbridge.network.RemoteAck
import com.google.gson.JsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Runs the hc/2 pipeline for a bounded date range (split into <=31-day windows)
 * and reports durable results for remote sync requests on the Kernel channel.
 * Dated remote requests persist per-window progress so a re-claimed range
 * continues from the first unfinished window instead of restarting; configured
 * lookback remote requests and manual syncs keep the legacy loop and ack shape.
 */
class Hc2SyncRunner(
    private val context: Context,
    private val prefs: PreferencesRepository,
    private val database: AppDatabase,
    private val progressStore: RemoteProgressStore = PrefsRemoteProgressStore(prefs),
    private val backendOverride: Hc2Backend? = null,
    private val transportOverride: Hc2Transport? = null,
    private val ackSender: (suspend (String, String) -> RemoteAck)? = null,
) {
    private val dao get() = database.hc2Dao()
    private val api get() = Hc2Api(
        baseUrl = BuildConfig.BASE_URL,
        apiKey = { prefs.getV2ApiKey() },
        device = { prefs.getDeviceId() },
    )

    data class RemoteRangeOutcome(
        val requestedStartDate: String,
        val requestedEndDate: String,
        val readStartDate: String?,
        val readEndDate: String?,
        val windows: List<AckWindow>,
        val complete: Boolean,
        val receipts: List<String>,
        /** Last active window/type checkpoint, named in the ack's blocking_reason. */
        val checkpoint: WindowCheckpoint? = null,
    )

    data class RemoteAckPayload(val status: String, val blockingReason: String?, val bodyJson: String)

    data class RunResult(
        val reports: List<SyncReport>,
        val needsRetry: Boolean,
        val authRejected: Boolean,
        val range: RemoteRangeOutcome? = null,
    ) {
        fun merged(): SyncReport {
            if (reports.isEmpty()) {
                val now = Instant.now()
                return SyncReport(now, now, emptyList(), emptyMap(), false, "not_configured", emptyList())
            }
            return mergeSyncReports(reports)
        }
    }

    companion object {
        const val UNSUPPORTED_TYPES = "unsupported_types"

        /** A retryable blocking run lets WorkManager retry before any terminal ack. */
        fun shouldReportRemote(outcome: RunResult): Boolean = !outcome.needsRetry

        /** Blocking report for requested types that match no supported hc/2 record type. */
        fun unsupportedTypesReport(now: Instant): SyncReport =
            SyncReport(now, now, emptyList(), emptyMap(), false, UNSUPPORTED_TYPES, emptyList())

        /** Short-circuit result for a request whose resolved record types are empty. */
        fun unsupportedTypesResult(startDate: LocalDate, endDate: LocalDate, dated: Boolean): RunResult {
            val report = unsupportedTypesReport(Instant.now())
            val range = if (dated) {
                RemoteRangeOutcome(
                    requestedStartDate = startDate.toString(),
                    requestedEndDate = endDate.toString(),
                    readStartDate = null,
                    readEndDate = null,
                    windows = emptyList(),
                    complete = false,
                    receipts = emptyList(),
                )
            } else {
                null
            }
            return RunResult(listOf(report), false, false, range)
        }

        /**
         * Bound a blocking reason to [maxLength] (at most the Kernel 200-char limit,
         * stripped). A `failed_types=Type:count,...` list is cut at a comma boundary
         * so every surviving entry stays well formed.
         */
        fun boundBlockingReason(reason: String, maxLength: Int = Hc2Json.MAX_BLOCKING_REASON): String {
            val limit = maxLength.coerceIn(1, Hc2Json.MAX_BLOCKING_REASON)
            val trimmed = reason.trim()
            if (trimmed.length <= limit) return trimmed
            val cut = trimmed.take(limit)
            val comma = cut.lastIndexOf(',')
            val base = if (comma > 0) cut.substring(0, comma) else cut
            return base.trimEnd(',', ':', ';', ' ').ifEmpty { cut.trimEnd(',', ':', ';', ' ') }
        }

        /** Append a bounded `;last=Type@start..end` label naming the last active window/type. */
        fun withCheckpoint(reason: String, checkpoint: WindowCheckpoint?): String {
            val label = checkpoint?.label()?.takeIf { it.isNotEmpty() } ?: return reason
            val room = Hc2Json.MAX_BLOCKING_REASON - reason.length - ";last=".length
            if (room <= 0) return reason
            val suffix = label.take(room).trimEnd(',', ':', ';', '@', '.')
            if (suffix.isEmpty()) return reason
            return "$reason;last=$suffix"
        }

        /**
         * Build the exact remote result ack payload. A configured-lookback request
         * ([range] null) keeps the legacy overallStatus() outcome with no dated
         * fields; only an actually dated request carries read range and windows.
         * `blocking_reason` is bounded to the Kernel limit and, for a dated
         * request, names the last active window/type; the canonical body is
         * trimmed (receipts, then units, then windows) to stay inside the Kernel
         * 16384-byte result limit.
         */
        fun buildRemoteAck(
            device: String,
            claimToken: String,
            merged: SyncReport,
            range: RemoteRangeOutcome?,
        ): RemoteAckPayload {
            val failedTypes = merged.failedTypesReason()
            val status: String
            val blocking: String?
            if (range == null) {
                status = merged.overallStatus()
                blocking = if (status == "succeeded") {
                    null
                } else {
                    boundBlockingReason(
                        merged.blockingReason ?: failedTypes ?: when {
                            merged.authRejected -> "authorization_rejected"
                            (merged.counts["failed"] ?: 0) + (merged.counts["partial"] ?: 0) > 0 -> "units_failed"
                            else -> "sync_incomplete"
                        }
                    )
                }
            } else {
                val allReceipts = (range.receipts + merged.receipts).distinct()
                val reason = when {
                    merged.authRejected -> "authorization_rejected"
                    merged.blockingReason != null -> merged.blockingReason
                    failedTypes != null -> failedTypes
                    !range.complete -> "sync_incomplete"
                    allReceipts.isEmpty() -> "no_receipts"
                    else -> null
                }
                blocking = reason?.let {
                    // Reserve room for the `;last=Type@start..end` suffix so a long
                    // failed_types list never crowds out the last active window/type.
                    val label = range.checkpoint?.label()?.takeIf { it.isNotEmpty() }
                    val budget = if (label != null) {
                        Hc2Json.MAX_BLOCKING_REASON - ";last=".length - label.length
                    } else {
                        Hc2Json.MAX_BLOCKING_REASON
                    }
                    withCheckpoint(boundBlockingReason(it, budget), range.checkpoint)
                }
                status = when {
                    blocking == null -> "succeeded"
                    allReceipts.isNotEmpty() -> "partial"
                    else -> "failed"
                }
            }
            val unchanged = merged.unchangedOnly() ||
                ((merged.counts["unchanged"] ?: 0) > 0 && (merged.counts["complete"] ?: 0) == 0)
            val outcomeReceipts = (if (range == null) merged.receipts else range.receipts + merged.receipts).distinct()
            val allWindows = range?.windows.orEmpty().take(Hc2Json.MAX_WINDOWS)
            var receiptCap = outcomeReceipts.size
            var maxUnits = Hc2Json.MAX_ACK_UNITS
            var windows = allWindows
            fun body(): String {
                val outcome = Hc2Json.outcome(
                    report = merged,
                    unchanged = unchanged,
                    blockingReason = blocking,
                    maxUnits = maxUnits,
                    readStartDate = range?.readStartDate,
                    readEndDate = range?.readEndDate,
                    windows = windows,
                    receiptsOverride = outcomeReceipts.take(receiptCap),
                )
                return CanonicalJson.canonical(JsonObject().apply {
                    addProperty("device", device)
                    addProperty("claim_token", claimToken)
                    addProperty("status", status)
                    add("outcome", outcome)
                })
            }
            var bodyJson = body()
            var guard = 0
            while (bodyJson.length > Hc2Json.MAX_ACK_BODY_BYTES && guard++ < 24) {
                when {
                    receiptCap > 1 -> receiptCap = maxOf(1, receiptCap / 2)
                    maxUnits > 0 -> maxUnits /= 2
                    windows.size > 1 -> windows = windows.take(windows.size / 2)
                    // A succeeded dated ack must keep a non-empty window list; other
                    // statuses may drop the last window if the body is still too large.
                    windows.size == 1 && status != "succeeded" -> windows = emptyList()
                    else -> break
                }
                bodyJson = body()
            }
            return RemoteAckPayload(status, blocking, bodyJson)
        }
    }

    suspend fun run(
        startDate: LocalDate,
        endDate: LocalDate,
        zone: ZoneId = ZoneId.systemDefault(),
    ): RunResult = run(
        startDate = startDate,
        endDate = endDate,
        zone = zone,
        types = HC2_RECORD_TYPES,
        fullRead = false,
        remoteRequestId = null,
        resumed = false,
        datedRemote = false,
    )

    /**
     * A dated remote request ([remoteRequestId] with [datedRemote] true) uses
     * [RemoteRangeOrchestrator] so each completed window is persisted and a
     * resumed claim starts at the first unfinished window. Configured-lookback
     * remote requests, manual runs and periodic syncs use the legacy loop and
     * legacy ack shape.
     */
    suspend fun run(
        startDate: LocalDate,
        endDate: LocalDate,
        zone: ZoneId,
        types: List<String>,
        fullRead: Boolean,
        remoteRequestId: String?,
        resumed: Boolean,
        datedRemote: Boolean = false,
    ): RunResult {
        if (types.isEmpty()) {
            return unsupportedTypesResult(startDate, endDate, remoteRequestId != null && datedRemote)
        }
        val backend = backendOverride ?: HealthConnectHc2Backend(context, prefs)
        val store = RoomHc2Store(dao)
        val transport = transportOverride ?: object : Hc2Transport {
            override suspend fun sendUnit(canonicalBody: String): SendResult =
                api.sendUnit(canonicalBody)
        }
        val exportStore = RoomExportStore(database)
        val engine = Hc2SyncEngine(
            backend,
            store,
            transport,
            ownedRecordFilter = { ids -> exportStore.ownedRecordIds(ids) },
        )
        val includeAggregates = "StepsRecord" in types

        if (remoteRequestId != null && datedRemote) {
            // Full reads use smaller windows and every record type is checkpointed
            // as it completes, so a worker cancelled inside a dense window resumes
            // at the next unfinished type instead of restarting window 1.
            val windowDays = RemoteRangeOrchestrator.windowDaysFor(startDate, endDate, fullRead)
            val orchestrator = RemoteRangeOrchestrator(progressStore, windowDays)
            val items = types + if (includeAggregates) listOf(AGGREGATE_TYPE) else emptyList()
            val outcome = orchestrator.run(remoteRequestId, startDate, endDate, resumed, items) { dayWindow, item ->
                val chunkDates = generateSequence(dayWindow.start) { it.plusDays(1) }
                    .takeWhile { it <= dayWindow.end }
                    .toList()
                val window = Window(
                    dayWindow.start.atStartOfDay(zone).toInstant(),
                    dayWindow.end.plusDays(1).atStartOfDay(zone).toInstant(),
                )
                val days = if (item == "StepsRecord" || item == AGGREGATE_TYPE) {
                    chunkDates.map {
                        Window(it.atStartOfDay(zone).toInstant(), it.plusDays(1).atStartOfDay(zone).toInstant())
                    }
                } else {
                    emptyList()
                }
                val callTypes = if (item == AGGREGATE_TYPE) emptyList() else listOf(item)
                engine.sync(window, callTypes, days, fullRead)
            }
            var reports = outcome.reports
            if (reports.isEmpty() && outcome.complete && outcome.windows.isNotEmpty()) {
                // All windows finished on an earlier attempt; replay durable
                // coverage/receipts so the ack can still prove the full range.
                val at = Instant.now()
                reports = listOf(
                    SyncReport(
                        startedAt = at,
                        completedAt = at,
                        units = emptyList(),
                        counts = sortedMapOf("complete" to outcome.windows.size),
                        authRejected = false,
                        blockingReason = null,
                        receipts = outcome.receipts,
                    )
                )
            }
            return RunResult(
                reports = reports,
                needsRetry = outcome.needsRetry,
                authRejected = outcome.authRejected,
                range = RemoteRangeOutcome(
                    requestedStartDate = outcome.requestedStartDate,
                    requestedEndDate = outcome.requestedEndDate,
                    readStartDate = outcome.readStartDate,
                    readEndDate = outcome.readEndDate,
                    windows = outcome.windows,
                    complete = outcome.complete,
                    receipts = outcome.receipts,
                    checkpoint = outcome.lastActive,
                ),
            )
        }

        // Legacy configured-lookback/manual loop (continues through all windows).
        val dates = generateSequence(startDate) { it.plusDays(1) }.takeWhile { it <= endDate }.toList()
        val reports = mutableListOf<SyncReport>()
        var needsRetry = false
        for (chunk in dates.chunked(31)) {
            val window = Window(
                chunk.first().atStartOfDay(zone).toInstant(),
                chunk.last().plusDays(1).atStartOfDay(zone).toInstant(),
            )
            val days = if (includeAggregates) {
                chunk.map {
                    Window(it.atStartOfDay(zone).toInstant(), it.plusDays(1).atStartOfDay(zone).toInstant())
                }
            } else {
                emptyList()
            }
            val report = engine.sync(window, types, days, fullRead)
            reports.add(report)
            if (report.blockingReason == "upload_retry_pending" || report.blockingReason == "too_many_records") {
                needsRetry = true
            }
            if (report.authRejected) break
        }
        return RunResult(reports, needsRetry, reports.any { it.authRejected })
    }

    /**
     * Persist (and optionally send) a bounded terminal ack for a dated remote
     * request that is cancelled, times out or stops before completing. The ack
     * names the blocking reason and the last active window/type and carries the
     * completed windows/receipts persisted so far — never record contents.
     */
    suspend fun terminalAck(
        requestId: String,
        claimToken: String,
        reason: String,
        datedRemote: Boolean,
        start: LocalDate,
        end: LocalDate,
        flush: Boolean,
    ) {
        val progress = try {
            progressStore.load()
        } catch (_: Throwable) {
            RemoteProgress(null)
        }
        val sameRequest = progress.requestId == requestId
        val windows = if (sameRequest) progress.windows else emptyList()
        val receipts = if (sameRequest) progress.receipts else emptyList()
        val checkpoint = if (sameRequest) progress.lastActive() else null
        val at = Instant.now()
        val report = SyncReport(
            startedAt = at,
            completedAt = at,
            units = emptyList(),
            counts = sortedMapOf("units" to 0, "failed" to 0),
            authRejected = false,
            blockingReason = reason,
            receipts = emptyList(),
        )
        val range = if (datedRemote) {
            RemoteRangeOutcome(
                requestedStartDate = start.toString(),
                requestedEndDate = end.toString(),
                readStartDate = windows.minOfOrNull { it.startDate },
                readEndDate = windows.maxOfOrNull { it.endDate },
                windows = windows,
                complete = false,
                receipts = receipts,
                checkpoint = checkpoint,
            )
        } else {
            null
        }
        if (flush) {
            reportRemote(requestId, claimToken, report, range)
        } else {
            persistRemoteAck(requestId, claimToken, report, range)
        }
    }

    /**
     * Persist a durable remote-sync result ack without sending it. Used by
     * [reportRemote] before its flush and by the worker when a run is cancelled
     * or dies with an Error so the claimed request is never left unacked.
     */
    suspend fun persistRemoteAck(
        requestId: String,
        claimToken: String,
        merged: SyncReport,
        range: RemoteRangeOutcome? = null,
    ) {
        val ack = buildRemoteAck(prefs.getDeviceId(), claimToken, merged, range)
        dao.putAck(
            Hc2PendingAck(
                requestId = requestId,
                claimToken = claimToken,
                bodyJson = ack.bodyJson,
                createdAt = System.currentTimeMillis(),
            )
        )
    }

    /** Report the claimed remote request outcome; persists the ACK before sending. */
    suspend fun reportRemote(
        requestId: String,
        claimToken: String,
        merged: SyncReport,
        range: RemoteRangeOutcome? = null,
    ) {
        persistRemoteAck(requestId, claimToken, merged, range)
        // Resume progress is cleared by flushPendingAcks only when this ack is
        // actually accepted; Retry or a 409 claim_conflict keeps it for re-claim.
        flushPendingAcks()
    }

    /** Deliver persisted acks; returns the per-request Kernel result. */
    suspend fun flushPendingAcks(): Map<String, RemoteAck> {
        val results = mutableMapOf<String, RemoteAck>()
        val send: suspend (String, String) -> RemoteAck =
            ackSender ?: { requestId, bodyJson -> api.reportResult(requestId, bodyJson) }
        for (ack in dao.allAcks()) {
            val result = send(ack.requestId, ack.bodyJson)
            results[ack.requestId] = result
            when (result) {
                RemoteAck.Accepted -> {
                    dao.deleteAck(ack.requestId)
                    val open = progressStore.load()
                    if (open.requestId == null || open.requestId == ack.requestId) {
                        progressStore.clear()
                    }
                }
                is RemoteAck.Conflict, is RemoteAck.Permanent -> dao.deleteAck(ack.requestId)
                is RemoteAck.Unauthorized -> dao.deleteAck(ack.requestId)
                RemoteAck.Retry -> dao.putAck(ack.copy(attempts = ack.attempts + 1))
            }
        }
        return results
    }
}
