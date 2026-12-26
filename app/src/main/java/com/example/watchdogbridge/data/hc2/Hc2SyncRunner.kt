package com.example.watchdogbridge.data.hc2

import android.content.Context
import com.example.healthconnectbridge.BuildConfig
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.data.local.Hc2PendingAck
import com.example.watchdogbridge.network.Hc2Api
import com.example.watchdogbridge.network.RemoteAck
import com.google.gson.JsonObject
import java.time.LocalDate
import java.time.ZoneId

/**
 * Runs the hc/2 pipeline for a bounded date range (split into <=31-day windows)
 * and reports durable results for remote sync requests on the Kernel channel.
 */
class Hc2SyncRunner(
    private val context: Context,
    private val prefs: PreferencesRepository,
    private val database: AppDatabase,
) {
    private val dao get() = database.hc2Dao()
    private val api get() = Hc2Api(
        baseUrl = BuildConfig.BASE_URL,
        apiKey = { prefs.getV2ApiKey() },
        device = { prefs.getDeviceId() },
    )

    data class RunResult(
        val reports: List<SyncReport>,
        val needsRetry: Boolean,
        val authRejected: Boolean,
    ) {
        fun merged(): SyncReport {
            if (reports.isEmpty()) {
                val now = java.time.Instant.now()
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

    suspend fun run(startDate: LocalDate, endDate: LocalDate, zone: ZoneId = ZoneId.systemDefault()): RunResult {
        val backend = HealthConnectHc2Backend(context, prefs)
        val store = RoomHc2Store(dao)
        val transport = object : Hc2Transport {
            override suspend fun sendUnit(canonicalBody: String): SendResult =
                api.sendUnit(canonicalBody)
        }
        val engine = Hc2SyncEngine(backend, store, transport)
        val dates = generateSequence(startDate) { it.plusDays(1) }.takeWhile { it <= endDate }.toList()
        val reports = mutableListOf<SyncReport>()
        var needsRetry = false
        for (chunk in dates.chunked(31)) {
            val window = Window(
                chunk.first().atStartOfDay(zone).toInstant(),
                chunk.last().plusDays(1).atStartOfDay(zone).toInstant(),
            )
            val days = chunk.map {
                Window(it.atStartOfDay(zone).toInstant(), it.plusDays(1).atStartOfDay(zone).toInstant())
            }
            val report = engine.sync(window, HC2_RECORD_TYPES, days)
            reports.add(report)
            if (report.blockingReason == "upload_retry_pending" || report.blockingReason == "too_many_records") {
                needsRetry = true
            }
            if (report.authRejected) break
        }
        return RunResult(reports, needsRetry, reports.any { it.authRejected })
    }

    /** Report the claimed remote request outcome; persists the ACK before sending. */
    suspend fun reportRemote(requestId: String, claimToken: String, merged: SyncReport) {
        val status = merged.overallStatus()
        val unchanged = merged.unchangedOnly() ||
            ((merged.counts["unchanged"] ?: 0) > 0 && (merged.counts["complete"] ?: 0) == 0)
        val blocking = if (status == "succeeded") {
            null
        } else {
            merged.blockingReason ?: when {
                merged.authRejected -> "authorization_rejected"
                (merged.counts["failed"] ?: 0) > 0 -> "units_failed"
                else -> "sync_incomplete"
            }
        }
        val outcome = Hc2Json.outcome(merged, unchanged, blocking)
        val body = JsonObject().apply {
            addProperty("device", prefs.getDeviceId())
            addProperty("claim_token", claimToken)
            addProperty("status", status)
            add("outcome", outcome)
        }
        val canonical = CanonicalJson.canonical(body)
        dao.putAck(
            Hc2PendingAck(
                requestId = requestId,
                claimToken = claimToken,
                bodyJson = canonical,
                createdAt = System.currentTimeMillis(),
            )
        )
        flushPendingAcks()
    }

    suspend fun flushPendingAcks() {
        for (ack in dao.allAcks()) {
            when (val result = api.reportResult(ack.requestId, ack.bodyJson)) {
                RemoteAck.Accepted, is RemoteAck.Conflict, is RemoteAck.Permanent -> dao.deleteAck(ack.requestId)
                is RemoteAck.Unauthorized -> dao.deleteAck(ack.requestId)
                RemoteAck.Retry -> dao.putAck(ack.copy(attempts = ack.attempts + 1))
            }
        }
    }
}
