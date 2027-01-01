package com.example.watchdogbridge.data.hc2

import com.example.watchdogbridge.data.PreferencesRepository
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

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

/**
 * Bounded in-progress checkpoint for one date window: the record types already
 * completed for that window, the records acknowledged so far and the last type
 * the worker was active on. It carries dates, type names, counts and a
 * timestamp only — never Health Connect record contents.
 */
data class WindowCheckpoint(
    val startDate: String,
    val endDate: String,
    val completedTypes: List<String> = emptyList(),
    val lastType: String? = null,
    val lastActiveAt: String? = null,
    val count: Int = 0,
) {
    /** Bounded `Type@start..end` label naming the last active type and window. */
    fun label(): String {
        val window = if (startDate.isNotEmpty() && endDate.isNotEmpty()) "$startDate..$endDate" else ""
        val type = lastType?.takeIf { it.isNotBlank() }
        val raw = when {
            type != null && window.isNotEmpty() -> "$type@$window"
            type != null -> type
            window.isNotEmpty() -> "window@$window"
            else -> ""
        }
        return raw.take(Hc2Json.MAX_CHECKPOINT_LABEL)
    }
}

private fun validDay(raw: String?): String? {
    val text = raw?.trim() ?: return null
    if (text.length != 10) return null
    return try {
        LocalDate.parse(text).toString()
    } catch (_: Exception) {
        null
    }
}

private fun validInstant(raw: String?): String? {
    val text = raw?.trim()?.take(40) ?: return null
    return try {
        Instant.parse(text).toString()
    } catch (_: Exception) {
        null
    }
}

/** Order checkpoints by the parsed instant, never by timestamp text. */
private fun instantKey(raw: String?): Instant = try {
    raw?.let { Instant.parse(it) }
} catch (_: Exception) {
    null
} ?: Instant.EPOCH

private fun boundType(raw: String?): String? {
    val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return text.take(Hc2Json.MAX_TYPE_LENGTH)
}

/** Bound checkpoints in ascending window order: valid dates, bounded types, at most MAX_CHECKPOINTS. */
fun boundCheckpoints(checkpoints: List<WindowCheckpoint>): List<WindowCheckpoint> {
    val cleaned = checkpoints.mapNotNull { checkpoint ->
        val start = validDay(checkpoint.startDate) ?: return@mapNotNull null
        val end = validDay(checkpoint.endDate) ?: return@mapNotNull null
        if (end < start) return@mapNotNull null
        WindowCheckpoint(
            startDate = start,
            endDate = end,
            completedTypes = checkpoint.completedTypes
                .mapNotNull(::boundType)
                .distinct()
                .take(Hc2Json.MAX_CHECKPOINT_TYPES),
            lastType = boundType(checkpoint.lastType),
            lastActiveAt = validInstant(checkpoint.lastActiveAt),
            count = checkpoint.count.coerceIn(0, Hc2Json.MAX_WINDOW_COUNT),
        )
    }.sortedWith(compareBy({ it.startDate }, { it.endDate }))
    if (cleaned.size <= Hc2Json.MAX_CHECKPOINTS) return cleaned
    // Keep the earliest checkpoints (resume order) plus the most recently active one.
    val active = cleaned.maxByOrNull { instantKey(it.lastActiveAt) }
    val kept = cleaned.take(Hc2Json.MAX_CHECKPOINTS).toMutableList()
    if (active != null && active !in kept) {
        kept[kept.lastIndex] = active
        kept.sortWith(compareBy({ it.startDate }, { it.endDate }))
    }
    return kept
}

/**
 * Persisted resume progress for the open dated remote request: completed
 * windows, bounded receipts, the last-progress timestamp and bounded
 * in-progress window checkpoints. Never stores Health Connect record contents.
 */
data class RemoteProgress(
    val requestId: String?,
    val windows: List<AckWindow> = emptyList(),
    val receipts: List<String> = emptyList(),
    val updatedAt: String? = null,
    val checkpoints: List<WindowCheckpoint> = emptyList(),
) {
    fun checkpointFor(startDate: String, endDate: String): WindowCheckpoint? =
        checkpoints.firstOrNull { it.startDate == startDate && it.endDate == endDate }

    /** Most recently active checkpoint, naming the last active window/type. */
    fun lastActive(): WindowCheckpoint? =
        checkpoints.maxWithOrNull(
            compareBy<WindowCheckpoint> { instantKey(it.lastActiveAt) }.thenBy { it.startDate }.thenBy { it.endDate }
        )

    fun bounded(): RemoteProgress = RemoteProgress(
        requestId = requestId?.trim()?.take(Hc2Json.MAX_TYPE_LENGTH),
        windows = windows.take(Hc2Json.MAX_WINDOWS),
        receipts = receipts.distinct().take(Hc2Json.MAX_RECEIPTS),
        updatedAt = validInstant(updatedAt),
        checkpoints = boundCheckpoints(checkpoints),
    )

    fun toJson(): String {
        val bounded = bounded()
        var receipts = bounded.receipts
        var checkpoints = bounded.checkpoints
        var raw = encode(bounded.windows, receipts, bounded.updatedAt, checkpoints)
        var guard = 0
        while (raw.length > Hc2Json.MAX_PROGRESS_BYTES && guard++ < 32) {
            when {
                receipts.size > 1 -> receipts = receipts.take(maxOf(1, receipts.size / 2))
                checkpoints.size > 1 -> checkpoints = checkpoints.take(checkpoints.size / 2)
                checkpoints.size == 1 -> checkpoints = emptyList()
                else -> break
            }
            raw = encode(bounded.windows, receipts, bounded.updatedAt, checkpoints)
        }
        return raw
    }

    private fun encode(
        windows: List<AckWindow>,
        receipts: List<String>,
        updatedAt: String?,
        checkpoints: List<WindowCheckpoint>,
    ): String {
        val windowsJson = JsonArray()
        windows.forEach { w ->
            windowsJson.add(JsonObject().apply {
                addProperty("start_date", w.startDate)
                addProperty("end_date", w.endDate)
                addProperty("count", w.count)
            })
        }
        val receiptsJson = JsonArray()
        receipts.forEach { receiptsJson.add(it) }
        val obj = JsonObject()
        obj.addProperty("request_id", requestId?.trim()?.take(Hc2Json.MAX_TYPE_LENGTH))
        obj.add("windows", windowsJson)
        obj.add("receipts", receiptsJson)
        updatedAt?.let { obj.addProperty("updated_at", it) }
        if (checkpoints.isNotEmpty()) {
            val checkpointsJson = JsonArray()
            checkpoints.forEach { checkpoint ->
                checkpointsJson.add(JsonObject().apply {
                    addProperty("start_date", checkpoint.startDate)
                    addProperty("end_date", checkpoint.endDate)
                    addProperty("count", checkpoint.count)
                    val types = JsonArray()
                    checkpoint.completedTypes.forEach { types.add(it) }
                    add("completed_types", types)
                    checkpoint.lastType?.let { addProperty("last_type", it) }
                    checkpoint.lastActiveAt?.let { addProperty("last_active_at", it) }
                })
            }
            obj.add("checkpoints", checkpointsJson)
        }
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
                val updatedAt = obj.get("updated_at")?.takeIf { it.isJsonPrimitive }?.asString
                val checkpoints = obj.getAsJsonArray("checkpoints")?.mapNotNull { el ->
                    if (!el.isJsonObject) return@mapNotNull null
                    val c = el.asJsonObject
                    val start = c.get("start_date")?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
                    val end = c.get("end_date")?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
                    val types = c.getAsJsonArray("completed_types")?.mapNotNull { t ->
                        t.takeIf { it.isJsonPrimitive }?.asString
                    } ?: emptyList()
                    val lastType = c.get("last_type")?.takeIf { it.isJsonPrimitive }?.asString
                    val lastActiveAt = c.get("last_active_at")?.takeIf { it.isJsonPrimitive }?.asString
                    val count = c.get("count")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
                    WindowCheckpoint(start, end, types, lastType, lastActiveAt, count)
                } ?: emptyList()
                RemoteProgress(requestId, windows, receipts, updatedAt, checkpoints).bounded()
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

/** Merge per-type reports of one window (or of a whole run) into one compact report. */
fun mergeSyncReports(reports: List<SyncReport>): SyncReport {
    require(reports.isNotEmpty()) { "reports must not be empty" }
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

/**
 * Runs a dated range window by window, persisting each completed window so a
 * re-claimed request continues from the first unfinished window instead of
 * restarting the range.
 *
 * In per-type mode ([run] with `items`) each record type (and the step
 * aggregate) is checkpointed as it completes, so a worker cancelled inside a
 * dense window resumes at the next unfinished type of that window instead of
 * restarting it. Progress carries a last-progress timestamp and bounded
 * checkpoints; it never stores Health Connect record contents.
 */
class RemoteRangeOrchestrator(
    private val progressStore: RemoteProgressStore,
    private val maxWindowDays: Int = DEFAULT_WINDOW_DAYS,
    private val now: () -> Instant = { Instant.now() },
) {
    companion object {
        const val DEFAULT_WINDOW_DAYS = 31

        /** Dense full reads use smaller windows so each one can finish inside the ~10-minute worker limit. */
        const val FULL_READ_WINDOW_DAYS = 7

        /** Planned windows never exceed the Kernel ack window limit (and keep the ack body bounded). */
        const val MAX_PLANNED_WINDOWS = Hc2Json.MAX_WINDOWS

        /** Window size for a range: smaller for full reads, never planning more windows than the ack accepts. */
        fun windowDaysFor(start: LocalDate, end: LocalDate, fullRead: Boolean): Int {
            val days = ChronoUnit.DAYS.between(start, end) + 1
            val base = if (fullRead) FULL_READ_WINDOW_DAYS else DEFAULT_WINDOW_DAYS
            val needed = ((days + MAX_PLANNED_WINDOWS - 1) / MAX_PLANNED_WINDOWS).toInt().coerceAtLeast(1)
            return maxOf(base, needed)
        }
    }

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
        val lastActive: WindowCheckpoint? = null,
    )

    /**
     * Whole-window mode: one call per planned window. A window is completed only
     * when its report has no blocking reason and no failing unit.
     */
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
            saveProgress(requestId, emptyList(), emptyList(), emptyList(), now().toString())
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
                report.units.any { it.state in SyncReport.FAILURE_STATES } ||
                report.units.none { it.state == "complete" || it.state == "unchanged" }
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
            saveProgress(requestId, completed.toList(), receipts.toList(), emptyList(), now().toString())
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

    /**
     * Per-type mode: [items] are the requested record types plus [AGGREGATE_TYPE]
     * when steps are requested. Each item is persisted as active before it runs
     * and checkpointed when it completes, so a cancelled worker resumes at the
     * next unfinished item of the first unfinished window.
     */
    suspend fun run(
        requestId: String,
        startDate: LocalDate,
        endDate: LocalDate,
        resumed: Boolean,
        items: List<String>,
        runType: suspend (DayWindow, String) -> SyncReport,
    ): Outcome {
        require(items.isNotEmpty()) { "items must not be empty" }
        val planned = planDayWindows(startDate, endDate, maxWindowDays)
        val stored = progressStore.load()
        val sameRequest = stored.requestId == requestId
        val priorWindows = if (sameRequest) {
            stored.windows.filter { w -> planned.any { it.startDate == w.startDate && it.endDate == w.endDate } }
        } else {
            emptyList()
        }
        val priorCheckpoints = if (sameRequest) stored.checkpoints else emptyList()
        if (!sameRequest) {
            saveProgress(requestId, emptyList(), emptyList(), emptyList(), now().toString())
        }
        val receipts = (if (sameRequest) stored.receipts else emptyList())
            .take(Hc2Json.MAX_RECEIPTS).toMutableList()
        val completed = priorWindows.toMutableList()
        val doneKeys = completed.map { it.startDate to it.endDate }.toMutableSet()
        val checkpoints = priorCheckpoints.associateBy { it.startDate to it.endDate }.toMutableMap()
        val firstUnfinished = firstUnfinishedWindowIndex(planned, completed)
        val reports = mutableListOf<SyncReport>()
        var needsRetry = false
        var authRejected = false
        val startIndex = if (resumed || sameRequest) firstUnfinished else 0
        for (index in startIndex until planned.size) {
            val dayWindow = planned[index]
            val key = dayWindow.startDate to dayWindow.endDate
            if (key in doneKeys) continue
            val prior = checkpoints[key]
            val completedTypes = (prior?.completedTypes ?: emptyList()).toMutableList()
            var completedCount = prior?.count ?: 0
            val windowReports = mutableListOf<SyncReport>()
            var windowAuthRejected = false
            // A crash between checkpointing the last type and completing the window
            // leaves every item checkpointed; finish the window without re-reading.
            if (items.all { it in completedTypes }) {
                completed.add(AckWindow(dayWindow.startDate, dayWindow.endDate, completedCount))
                doneKeys.add(key)
                checkpoints.remove(key)
                saveProgress(requestId, completed, receipts, checkpoints.values.toList(), now().toString())
                continue
            }
            for (item in items) {
                if (item in completedTypes) continue
                // Name the active type/window before the work starts so a cancellation
                // mid-item still reports the last active window/type.
                checkpoints[key] = WindowCheckpoint(
                    dayWindow.startDate, dayWindow.endDate, completedTypes.toList(), item, now().toString(), completedCount,
                )
                saveProgress(requestId, completed, receipts, checkpoints.values.toList(), now().toString())
                val report = runType(dayWindow, item)
                windowReports.add(report)
                if (report.blockingReason == "upload_retry_pending" || report.blockingReason == "too_many_records") {
                    needsRetry = true
                }
                if (report.authRejected) {
                    authRejected = true
                    windowAuthRejected = true
                } else {
                    for (done in completedItems(report, item)) {
                        if (done !in completedTypes) {
                            completedTypes.add(done)
                            if (done != AGGREGATE_TYPE) {
                                completedCount += report.units.filter { it.type == done }.sumOf { it.count }
                            }
                        }
                    }
                }
                report.receipts.forEach { receipt ->
                    if (receipts.size < Hc2Json.MAX_RECEIPTS && receipt !in receipts) receipts.add(receipt)
                }
                val at = now().toString()
                checkpoints[key] = WindowCheckpoint(
                    dayWindow.startDate, dayWindow.endDate, completedTypes.toList(), item, at, completedCount,
                )
                if (items.all { it in completedTypes }) {
                    completed.add(AckWindow(dayWindow.startDate, dayWindow.endDate, completedCount))
                    doneKeys.add(key)
                    checkpoints.remove(key)
                    saveProgress(requestId, completed, receipts, checkpoints.values.toList(), at)
                    break
                }
                saveProgress(requestId, completed, receipts, checkpoints.values.toList(), at)
                if (windowAuthRejected) break
            }
            if (windowReports.isNotEmpty()) reports.add(mergeSyncReports(windowReports))
            if (windowAuthRejected) break
        }
        val complete = planned.isNotEmpty() && planned.all {
            (it.startDate to it.endDate) in doneKeys
        }
        val ordered = completed.sortedBy { it.startDate }
        val firstUnfinishedKey = planned.firstOrNull { (it.startDate to it.endDate) !in doneKeys }
            ?.let { it.startDate to it.endDate }
        val lastActive = firstUnfinishedKey?.let { checkpoints[it] }
            ?: checkpoints.values.maxByOrNull { instantKey(it.lastActiveAt) }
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
            lastActive = lastActive,
        )
    }

    /**
     * Items of [report] that completed cleanly for [item] (never a failing, stop or
     * partial unit). A blocked report (retry-pending upload, page/request conflict,
     * rejected unit) may have recorded only the units accepted before the stop; the
     * pending unit has no summary, so nothing from a blocked report is checkpointed.
     */
    private fun completedItems(report: SyncReport, item: String): List<String> {
        if (report.authRejected) return emptyList()
        if (report.blockingReason != null) return emptyList()
        if ((report.counts["failed"] ?: 0) > 0 || (report.counts["partial"] ?: 0) > 0) return emptyList()
        val byType = report.units.groupBy { it.type }
        fun clean(type: String): Boolean {
            val units = byType[type] ?: return false
            return units.isNotEmpty() && units.all { it.state == "complete" || it.state == "unchanged" }
        }
        val done = mutableListOf<String>()
        if (clean(item)) done.add(item)
        if (item == "StepsRecord" && clean(AGGREGATE_TYPE)) done.add(AGGREGATE_TYPE)
        return done
    }

    private fun saveProgress(
        requestId: String,
        completed: List<AckWindow>,
        receipts: List<String>,
        checkpoints: List<WindowCheckpoint>,
        at: String,
    ) {
        progressStore.save(
            RemoteProgress(
                requestId = requestId,
                windows = completed.sortedBy { it.startDate }.take(Hc2Json.MAX_WINDOWS),
                receipts = receipts.take(Hc2Json.MAX_RECEIPTS),
                updatedAt = at,
                checkpoints = boundCheckpoints(checkpoints),
            )
        )
    }
}
