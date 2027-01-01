package com.example.watchdogbridge.data.activity

import com.example.watchdogbridge.data.hc2.CanonicalJson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.time.Instant
import java.util.UUID

/**
 * Pure device.activity/1 wire contract (ContextKernel docs/device-activity.md).
 *
 * Only event types, UTC timestamps, Android package/component identifiers and
 * numeric aggregate totals can be represented here. There is no title, text,
 * URL, note, notification or content field in any model or serializer, and
 * free text is rejected by the identifier regexes before a batch is built.
 */
object ActivityContract {
    const val FORMAT = "device.activity/1"
    const val PLATFORM = "android"
    const val COLLECTOR = "bridge"

    const val MAX_EVENTS = 2000
    const val MAX_COVERAGE = 128
    const val MAX_TOTALS = 2000
    const val MAX_BODY_BYTES = 1024 * 1024
    const val MAX_EVENT_BYTES = 2048
    const val MAX_TOTAL_BYTES = 1024
    const val MAX_COVERAGE_COUNT = 1_000_000
    const val MAX_LAUNCHES = 1_000_000
    const val MAX_TWIN = 1000
    const val MAX_TOTAL_MS = 31_622_400_000L

    /** Fixed UTC-aligned collection window and overlap for late events. */
    const val WINDOW_MS = 6L * 60L * 60L * 1000L
    const val OVERLAP_MS = 48L * 60L * 60L * 1000L
    /** First-run backfill and per-window server bound (31 days). */
    const val MAX_LOOKBACK_MS = 31L * 24L * 60L * 60L * 1000L
    const val MAX_WINDOW_SPAN_MS = 31L * 24L * 60L * 60L * 1000L
    /** At most 126 windows per run keeps a run under the 128-coverage batch limit. */
    const val MAX_WINDOWS_PER_RUN = 126

    const val DAY_MS = 24L * 60L * 60L * 1000L

    val APP_REGEX = Regex("^[A-Za-z][A-Za-z0-9_.-]{0,127}$")
    val COMPONENT_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9_.$/-]{0,127}$")
    val VERSION_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9_.:@+-]{0,39}$")

    val APP_EVENT_TYPES = setOf("app.resumed", "app.paused", "app.stopped")
    val PHONE_EVENT_TYPES = setOf(
        "app.resumed", "app.paused", "app.stopped",
        "screen.on", "screen.off",
        "lock.shown", "lock.hidden",
        "device.started", "device.stopped",
    )
    val COVERAGE_STATES = setOf("complete", "partial", "unavailable", "denied", "expired")
    /** States that mean "not readable": the server requires count 0 and it is never zero-usage evidence. */
    val READ_ONLY_STATES = setOf("unavailable", "denied", "expired")
    val TOTAL_PERIODS = listOf("daily", "weekly", "monthly", "yearly")
    val PERIOD_MAX_SPAN_MS: Map<String, Long> = mapOf(
        "daily" to 2L * DAY_MS,
        "weekly" to 8L * DAY_MS,
        "monthly" to 32L * DAY_MS,
        "yearly" to 367L * DAY_MS,
    )

    /** Deterministic UTC RFC3339 `...Z` timestamp (Instant.toString is stable and strips zero fractions). */
    fun ts(ms: Long): String = Instant.ofEpochMilli(ms).toString()

    /** Floor an epoch-millisecond instant to the start of its UTC-aligned six-hour window. */
    fun floorSixHour(ms: Long): Long = Math.floorDiv(ms, WINDOW_MS) * WINDOW_MS

    fun normalizeApp(raw: String?): String? = raw?.trim()?.takeIf { APP_REGEX.matches(it) }

    fun normalizeComponent(raw: String?): String? = raw?.trim()?.takeIf { COMPONENT_REGEX.matches(it) }

    fun normalizeVersion(raw: String?): String =
        raw?.trim()?.takeIf { VERSION_REGEX.matches(it) } ?: "0.0.0"

    fun normalizeDeviceId(raw: String?): String? = try {
        raw?.trim()?.let { UUID.fromString(it).toString().lowercase() }
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** A single native activity event. Only these five fields exist; twins are assigned by the builder. */
data class ActivityEvent(
    val type: String,
    val atMs: Long,
    val app: String? = null,
    val component: String? = null,
    val twin: Int = 0,
) {
    companion object {
        /**
         * Maps a raw provider event to the wire model. Unknown types, app events without a
         * valid package and invalid components are dropped/omitted — never sent as free text.
         */
        fun of(type: String?, atMs: Long, rawApp: String?, rawComponent: String?): ActivityEvent? {
            val wireType = type?.takeIf { it in ActivityContract.PHONE_EVENT_TYPES } ?: return null
            if (atMs <= 0) return null
            return if (wireType in ActivityContract.APP_EVENT_TYPES) {
                val app = ActivityContract.normalizeApp(rawApp) ?: return null
                ActivityEvent(wireType, atMs, app, ActivityContract.normalizeComponent(rawComponent))
            } else {
                ActivityEvent(wireType, atMs, null, null)
            }
        }
    }
}

/** One read window and how completely it was readable. */
data class ActivityCoverage(
    val startMs: Long,
    val endMs: Long,
    val state: String,
    val count: Int,
) {
    fun isValid(): Boolean {
        if (state !in ActivityContract.COVERAGE_STATES) return false
        if (endMs <= startMs) return false
        if (endMs - startMs > ActivityContract.MAX_WINDOW_SPAN_MS) return false
        if (state in ActivityContract.READ_ONLY_STATES) return count == 0
        return count in 0..ActivityContract.MAX_COVERAGE_COUNT
    }

    fun identity(): String = "$startMs:$endMs:$state"
}

/** Android's own completed-period aggregate total for one app (never an event). */
data class ActivityTotal(
    val app: String,
    val period: String,
    val startMs: Long,
    val endMs: Long,
    val ms: Long,
    val launches: Int? = null,
) {
    fun isValid(nowMs: Long): Boolean {
        if (ActivityContract.normalizeApp(app) != app) return false
        val bound = ActivityContract.PERIOD_MAX_SPAN_MS[period] ?: return false
        if (endMs <= startMs) return false
        if (endMs - startMs > bound) return false
        if (endMs > nowMs) return false // only completed buckets are ever sent
        if (ms < 0 || ms > ActivityContract.MAX_TOTAL_MS) return false
        if (ms > endMs - startMs) return false
        if (launches != null && launches !in 0..ActivityContract.MAX_LAUNCHES) return false
        return true
    }

    fun identity(): String = "$app:$period:$startMs:$endMs"
}

/** One device.activity/1 batch body; serialized canonically (sorted keys, no whitespace). */
data class ActivityBatch(
    val batchId: String,
    val sentAtMs: Long,
    val deviceId: String,
    val version: String,
    val coverage: List<ActivityCoverage>,
    val events: List<ActivityEvent>,
    val totals: List<ActivityTotal>,
) {
    fun toJsonObject(): JsonObject = JsonObject().apply {
        addProperty("format", ActivityContract.FORMAT)
        addProperty("batch_id", batchId)
        addProperty("sent_at", ActivityContract.ts(sentAtMs))
        add("device", JsonObject().apply {
            addProperty("id", deviceId)
            addProperty("platform", ActivityContract.PLATFORM)
            addProperty("collector", ActivityContract.COLLECTOR)
            addProperty("version", version)
        })
        add("coverage", JsonArray().apply {
            coverage.forEach { entry ->
                add(JsonObject().apply {
                    addProperty("start", ActivityContract.ts(entry.startMs))
                    addProperty("end", ActivityContract.ts(entry.endMs))
                    addProperty("state", entry.state)
                    addProperty("count", entry.count)
                })
            }
        })
        add("events", JsonArray().apply {
            events.forEach { entry ->
                add(JsonObject().apply {
                    addProperty("type", entry.type)
                    addProperty("at", ActivityContract.ts(entry.atMs))
                    entry.app?.let { addProperty("app", it) }
                    entry.component?.let { addProperty("component", it) }
                    if (entry.twin > 0) addProperty("twin", entry.twin)
                })
            }
        })
        add("totals", JsonArray().apply {
            totals.forEach { entry ->
                add(JsonObject().apply {
                    addProperty("app", entry.app)
                    addProperty("period", entry.period)
                    addProperty("start", ActivityContract.ts(entry.startMs))
                    addProperty("end", ActivityContract.ts(entry.endMs))
                    addProperty("ms", entry.ms)
                    entry.launches?.let { addProperty("launches", it) }
                })
            }
        })
    }

    /** Canonical deterministic JSON text; this exact string is persisted before the first send. */
    fun canonicalJson(): String = CanonicalJson.canonical(toJsonObject())
}

/**
 * Deterministic, bounded batch builder: validates and normalizes every entry,
 * assigns `twin` 0..n for identical events, drops invalid values and splits
 * into batches under the server's event/coverage/total/body/entry-size limits.
 */
object ActivityBatchBuilder {
    private const val ENVELOPE_MAX_BYTES = 512

    fun build(
        deviceId: String,
        version: String,
        nowMs: Long,
        coverage: List<ActivityCoverage>,
        events: List<ActivityEvent>,
        totals: List<ActivityTotal>,
        batchIdFactory: () -> String = { UUID.randomUUID().toString() },
    ): List<ActivityBatch> {
        val device = ActivityContract.normalizeDeviceId(deviceId) ?: return emptyList()
        val wireVersion = ActivityContract.normalizeVersion(version)
        val cleanCoverage = prepareCoverage(coverage)
        val cleanEvents = prepareEvents(events)
        val cleanTotals = prepareTotals(totals, nowMs)

        val batches = mutableListOf<ActivityBatch>()
        var cov = mutableListOf<ActivityCoverage>()
        var evs = mutableListOf<ActivityEvent>()
        var tts = mutableListOf<ActivityTotal>()
        var bytes = ENVELOPE_MAX_BYTES

        fun flush() {
            if (cov.isEmpty() && evs.isEmpty() && tts.isEmpty()) return
            batches.add(
                ActivityBatch(
                    batchId = batchIdFactory(),
                    sentAtMs = nowMs,
                    deviceId = device,
                    version = wireVersion,
                    coverage = cov,
                    events = evs,
                    totals = tts,
                )
            )
            cov = mutableListOf()
            evs = mutableListOf()
            tts = mutableListOf()
            bytes = ENVELOPE_MAX_BYTES
        }

        for (entry in cleanCoverage) {
            val cost = costOf(coverageJson(entry))
            if (cov.size >= ActivityContract.MAX_COVERAGE || bytes + cost > ActivityContract.MAX_BODY_BYTES) flush()
            cov.add(entry)
            bytes += cost
        }
        for (entry in cleanEvents) {
            val cost = costOf(eventJson(entry))
            if (evs.size >= ActivityContract.MAX_EVENTS || bytes + cost > ActivityContract.MAX_BODY_BYTES) flush()
            evs.add(entry)
            bytes += cost
        }
        for (entry in cleanTotals) {
            val cost = costOf(totalJson(entry))
            if (tts.size >= ActivityContract.MAX_TOTALS || bytes + cost > ActivityContract.MAX_BODY_BYTES) flush()
            tts.add(entry)
            bytes += cost
        }
        flush()
        return batches
    }

    private fun prepareCoverage(coverage: List<ActivityCoverage>): List<ActivityCoverage> =
        coverage.filter { it.isValid() }.distinctBy { it.identity() }

    private fun prepareEvents(events: List<ActivityEvent>): List<ActivityEvent> {
        val valid = events.withIndex().mapNotNull { (index, event) ->
            val normalized = ActivityEvent.of(event.type, event.atMs, event.app, event.component)
                ?: return@mapNotNull null
            IndexedEvent(index, normalized)
        }.filter { it.event.twin in 0..ActivityContract.MAX_TWIN }

        val sorted = valid.sortedWith(
            compareBy<IndexedEvent> { it.event.atMs }
                .thenBy { it.event.type }
                .thenBy { it.event.app ?: "" }
                .thenBy { it.event.component ?: "" }
                .thenBy { it.index }
        )
        val twinCounter = HashMap<String, Int>()
        val out = mutableListOf<ActivityEvent>()
        for (item in sorted) {
            val e = item.event
            val key = "${e.type}\u0000${e.atMs}\u0000${e.app ?: ""}\u0000${e.component ?: ""}"
            val twin = twinCounter.getOrDefault(key, 0)
            if (twin > ActivityContract.MAX_TWIN) continue
            twinCounter[key] = twin + 1
            val assigned = e.copy(twin = twin)
            if (costOf(eventJson(assigned)) > ActivityContract.MAX_EVENT_BYTES) continue
            out.add(assigned)
        }
        return out
    }

    private fun prepareTotals(totals: List<ActivityTotal>, nowMs: Long): List<ActivityTotal> =
        totals.mapNotNull { raw ->
            val app = ActivityContract.normalizeApp(raw.app) ?: return@mapNotNull null
            val normalized = raw.copy(app = app)
            if (!normalized.isValid(nowMs)) return@mapNotNull null
            normalized
        }.distinctBy { it.identity() }
            .filter { it.ms > 0 || (it.launches ?: 0) > 0 }
            .filter { costOf(totalJson(it)) <= ActivityContract.MAX_TOTAL_BYTES }
            .sortedWith(
                compareBy<ActivityTotal> { it.app }
                    .thenBy { ActivityContract.TOTAL_PERIODS.indexOf(it.period) }
                    .thenBy { it.startMs }
                    .thenBy { it.endMs }
            )

    private data class IndexedEvent(val index: Int, val event: ActivityEvent)

    private fun coverageJson(entry: ActivityCoverage): JsonObject = JsonObject().apply {
        addProperty("start", ActivityContract.ts(entry.startMs))
        addProperty("end", ActivityContract.ts(entry.endMs))
        addProperty("state", entry.state)
        addProperty("count", entry.count)
    }

    private fun eventJson(entry: ActivityEvent): JsonObject = JsonObject().apply {
        addProperty("type", entry.type)
        addProperty("at", ActivityContract.ts(entry.atMs))
        entry.app?.let { addProperty("app", it) }
        entry.component?.let { addProperty("component", it) }
        if (entry.twin > 0) addProperty("twin", entry.twin)
    }

    private fun totalJson(entry: ActivityTotal): JsonObject = JsonObject().apply {
        addProperty("app", entry.app)
        addProperty("period", entry.period)
        addProperty("start", ActivityContract.ts(entry.startMs))
        addProperty("end", ActivityContract.ts(entry.endMs))
        addProperty("ms", entry.ms)
        entry.launches?.let { addProperty("launches", it) }
    }

    /** One comma plus the canonical bytes of the entry: a safe additive body-size account. */
    private fun costOf(entry: JsonObject): Int =
        CanonicalJson.canonical(entry).toByteArray(Charsets.UTF_8).size + 1
}
