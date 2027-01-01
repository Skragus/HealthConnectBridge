package com.example.watchdogbridge.data.hc2

import com.example.watchdogbridge.data.PreferencesRepository
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.LocalDate

/** Inclusive calendar-day window used for dated remote sync requests. */
data class DayWindow(val start: LocalDate, val end: LocalDate) {
    val startDate: String get() = start.toString()
    val endDate: String get() = end.toString()
}

/** Split an inclusive date range into ascending windows of at most [maxDays] days. */
fun planDayWindows(start: LocalDate, end: LocalDate, maxDays: Int = 31): List<DayWindow> {
    require(!end.isBefore(start)) { "invalid date range" }
    require(maxDays >= 1) { "maxDays must be positive" }
    val out = mutableListOf<DayWindow>()
    var cursor = start
    while (!cursor.isAfter(end)) {
        val last = minOf(cursor.plusDays((maxDays - 1).toLong()), end)
        out.add(DayWindow(cursor, last))
        cursor = last.plusDays(1)
    }
    return out
}

/** One acknowledged date window of a dated remote request. */
data class AckWindow(val startDate: String, val endDate: String, val count: Int)

/** Persisted resume progress for the open dated remote request. */
data class RemoteProgress(
    val requestId: String?,
    val windows: List<AckWindow> = emptyList(),
    val receipts: List<String> = emptyList(),
) {
    fun toJson(): String {
        val windowsJson = JsonArray()
        windows.forEach { w ->
            windowsJson.add(JsonObject().apply {
                addProperty("start_date", w.startDate)
                addProperty("end_date", w.endDate)
                addProperty("count", w.count)
            })
        }
        val receiptsJson = JsonArray()
        receipts.distinct().take(Hc2Json.MAX_RECEIPTS).forEach { receiptsJson.add(it) }
        val obj = JsonObject()
        obj.addProperty("request_id", requestId)
        obj.add("windows", windowsJson)
        obj.add("receipts", receiptsJson)
        return CanonicalJson.canonical(obj)
    }

    companion object {
        fun parse(raw: String?): RemoteProgress {
            if (raw.isNullOrBlank()) return RemoteProgress(null)
            return try {
                val obj = JsonParser.parseString(raw).asJsonObject
                val requestId = obj.get("request_id")?.takeIf { it.isJsonPrimitive }?.asString
                val windows = obj.getAsJsonArray("windows")?.mapNotNull { el ->
                    if (!el.isJsonObject) return@mapNotNull null
                    val w = el.asJsonObject
                    val start = w.get("start_date")?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
                    val end = w.get("end_date")?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
                    val count = w.get("count")?.takeIf { it.isJsonPrimitive }?.asInt ?: return@mapNotNull null
                    AckWindow(start, end, count)
                } ?: emptyList()
                val receipts = (obj.getAsJsonArray("receipts")?.mapNotNull { el ->
                    el.takeIf { it.isJsonPrimitive }?.asString
                } ?: emptyList()).take(Hc2Json.MAX_RECEIPTS)
                RemoteProgress(requestId, windows, receipts)
            } catch (_: Exception) {
                RemoteProgress(null)
            }
        }
    }
}

/** Durable progress store; only one dated remote request is open at a time. */
interface RemoteProgressStore {
    fun load(): RemoteProgress
    fun save(progress: RemoteProgress)
    fun clear()
}

/** Shared-preferences backed progress store (additive key; no Room migration). */
class PrefsRemoteProgressStore(private val prefs: PreferencesRepository) : RemoteProgressStore {
    override fun load(): RemoteProgress = RemoteProgress.parse(prefs.getRemoteProgress())
    override fun save(progress: RemoteProgress) = prefs.setRemoteProgress(progress.toJson())
    override fun clear() = prefs.clearRemoteProgress()
}

/** Index of the first planned window not yet recorded as completed. */
fun firstUnfinishedWindowIndex(planned: List<DayWindow>, completed: List<AckWindow>): Int {
    val done = completed.map { it.startDate to it.endDate }.toSet()
    val index = planned.indexOfFirst { (it.startDate to it.endDate) !in done }
    return if (index < 0) planned.size else index
}

/** Restrict requested record types to the bridge's declared hc/2 record types. */
fun resolveRequestedTypes(requested: List<String>?): List<String> =
    if (requested == null) HC2_RECORD_TYPES
    else HC2_RECORD_TYPES.filter { it in requested.toSet() }

/**
 * Runs a dated range window by window, persisting each completed window so a
 * re-claimed request continues from the first unfinished window instead of
 * restarting the range.
 */
class RemoteRangeOrchestrator(
    private val progressStore: RemoteProgressStore,
    private val maxWindowDays: Int = 31,
) {
    data class Outcome(
        val reports: List<SyncReport>,
        val windows: List<AckWindow>,
        val receipts: List<String>,
        val requestedStartDate: String,
        val requestedEndDate: String,
        val readStartDate: String?,
        val readEndDate: String?,
        val complete: Boolean,
        val needsRetry: Boolean,
        val authRejected: Boolean,
    )

    suspend fun run(
        requestId: String,
        startDate: LocalDate,
        endDate: LocalDate,
        resumed: Boolean,
        runWindow: suspend (DayWindow) -> SyncReport,
    ): Outcome {
        val planned = planDayWindows(startDate, endDate, maxWindowDays)
        val stored = progressStore.load()
        val sameRequest = stored.requestId == requestId
        val prior = if (sameRequest) {
            stored.windows.filter { w -> planned.any { it.startDate == w.startDate && it.endDate == w.endDate } }
        } else {
            emptyList()
        }
        if (!sameRequest) {
            progressStore.save(RemoteProgress(requestId, emptyList(), emptyList()))
        }
        val receipts = (if (sameRequest) stored.receipts else emptyList())
            .take(Hc2Json.MAX_RECEIPTS).toMutableList()
        val completed = prior.toMutableList()
        val firstUnfinished = firstUnfinishedWindowIndex(planned, completed)
        val doneKeys = completed.map { it.startDate to it.endDate }.toMutableSet()
        val reports = mutableListOf<SyncReport>()
        var needsRetry = false
        var authRejected = false
        // A resumed claim (or a repeated claim of the same request after an
        // interrupted worker) starts at the first unfinished window.
        val startIndex = if (resumed || sameRequest) firstUnfinished else 0
        for (index in startIndex until planned.size) {
            val dayWindow = planned[index]
            val key = dayWindow.startDate to dayWindow.endDate
            if (key in doneKeys) continue
            val report = runWindow(dayWindow)
            reports.add(report)
            if (report.authRejected) {
                authRejected = true
                break
            }
            val unfinished = report.blockingReason != null ||
                (report.counts["failed"] ?: 0) > 0 ||
                (report.counts["partial"] ?: 0) > 0 ||
                report.units.any { it.state in SyncReport.FAILURE_STATES }
            if (report.blockingReason == "upload_retry_pending" || report.blockingReason == "too_many_records") {
                needsRetry = true
            }
            if (unfinished) {
                // Keep reading later windows like the configured loop; this
                // window stays unfinished and resumes first on the next claim.
                continue
            }
            val count = report.units.filter { it.type != AGGREGATE_TYPE }.sumOf { it.count }
            completed.add(AckWindow(dayWindow.startDate, dayWindow.endDate, count))
            report.receipts.forEach { receipt ->
                if (receipts.size < Hc2Json.MAX_RECEIPTS && receipt !in receipts) receipts.add(receipt)
            }
            doneKeys.add(key)
            progressStore.save(RemoteProgress(requestId, completed.toList(), receipts.toList()))
        }
        val complete = planned.isNotEmpty() && planned.all {
            (it.startDate to it.endDate) in doneKeys
        }
        val ordered = completed.sortedBy { it.startDate }
        return Outcome(
            reports = reports,
            windows = ordered,
            receipts = receipts.toList(),
            requestedStartDate = startDate.toString(),
            requestedEndDate = endDate.toString(),
            readStartDate = ordered.minOfOrNull { it.startDate },
            readEndDate = ordered.maxOfOrNull { it.endDate },
            complete = complete,
            needsRetry = needsRetry,
            authRejected = authRejected,
        )
    }
}
