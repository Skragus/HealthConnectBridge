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
            if (reports.size == 1) return reports.first()
            val units = reports.flatMap { it.units }
            val counts = sortedMapOf<String, Int>()
            for (report in reports) {
                for ((key, value) in report.counts) {
                    if (key == "units") continue
                    counts[key] = (counts[key] ?: 0) + value
                }
            }
            counts["units"] = units.size
            val blocking = reports.firstNotNullOfOrNull { it.blockingReason }
            return SyncReport(
                startedAt = reports.minOf { it.startedAt },
                completedAt = reports.maxOf { it.completedAt },
                units = units,
                counts = counts,
                authRejected = reports.any { it.authRejected },
                blockingReason = blocking,
                receipts = reports.flatMap { it.receipts }.distinct(),
            )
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
         * Build the exact remote result ack payload. A configured-lookback request
         * ([range] null) keeps the legacy overallStatus() outcome with no dated
         * fields; only an actually dated request carries read range and windows.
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
                    merged.blockingReason ?: failedTypes ?: when {
                        merged.authRejected -> "authorization_rejected"
                        (merged.counts["failed"] ?: 0) + (merged.counts["partial"] ?: 0) > 0 -> "units_failed"
                        else -> "sync_incomplete"
                    }
                }
            } else {
                val allReceipts = (range.receipts + merged.receipts).distinct()
                blocking = when {
                    merged.authRejected -> "authorization_rejected"
                    merged.blockingReason != null -> merged.blockingReason
                    failedTypes != null -> failedTypes
                    !range.complete -> "sync_incomplete"
                    allReceipts.isEmpty() -> "no_receipts"
                    else -> null
                }
                status = when {
                    blocking == null -> "succeeded"
                    allReceipts.isNotEmpty() -> "partial"
                    else -> "failed"
                }
            }
            val unchanged = merged.unchangedOnly() ||
                ((merged.counts["unchanged"] ?: 0) > 0 && (merged.counts["complete"] ?: 0) == 0)
            val outcomeReceipts = if (range == null) null else (range.receipts + merged.receipts).distinct()
            val outcome = Hc2Json.outcome(
                report = merged,
                unchanged = unchanged,
                blockingReason = blocking,
                readStartDate = range?.readStartDate,
                readEndDate = range?.readEndDate,
                windows = range?.windows,
                receiptsOverride = outcomeReceipts,
            )
            val body = JsonObject().apply {
                addProperty("device", device)
                addProperty("claim_token", claimToken)
                addProperty("status", status)
                add("outcome", outcome)
            }
            return RemoteAckPayload(status, blocking, CanonicalJson.canonical(body))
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
            val orchestrator = RemoteRangeOrchestrator(progressStore)
            val outcome = orchestrator.run(remoteRequestId, startDate, endDate, resumed) { dayWindow ->
                val chunkDates = generateSequence(dayWindow.start) { it.plusDays(1) }
                    .takeWhile { it <= dayWindow.end }
                    .toList()
                val window = Window(
                    dayWindow.start.atStartOfDay(zone).toInstant(),
                    dayWindow.end.plusDays(1).atStartOfDay(zone).toInstant(),
                )
                val days = if (includeAggregates) {
                    chunkDates.map {
                        Window(it.atStartOfDay(zone).toInstant(), it.plusDays(1).atStartOfDay(zone).toInstant())
                    }
                } else {
                    emptyList()
                }
                engine.sync(window, types, days, fullRead)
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
