package com.example.watchdogbridge.data.hc2

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.JsonSerializationContext
import com.google.gson.JsonSerializer
import java.lang.reflect.Type
import java.time.Instant

/** hc/2 request builders. Every body is canonical JSON persisted before sending. */
object Hc2Json {
    /** Maximum Kernel receipt ids carried by an ack or persisted resume progress. */
    const val MAX_RECEIPTS = 256

    /**
     * Maximum completed windows carried by an ack or persisted resume progress.
     * Kernel accepts up to 256; 200 keeps the canonical ack body inside the
     * 16384-byte result limit alongside receipts and units.
     */
    const val MAX_WINDOWS = 200

    /** Maximum per-unit entries in one ack outcome. */
    const val MAX_ACK_UNITS = 64

    /** Kernel result body limit is 16384 bytes; leave headroom for the envelope. */
    const val MAX_ACK_BODY_BYTES = 16000

    /** Bound for the persisted resume-progress JSON (shared preferences, no record contents). */
    const val MAX_PROGRESS_BYTES = 32768

    /** Kernel blocking_reason limit (non-empty, stripped, at most 200 chars). */
    const val MAX_BLOCKING_REASON = 200

    /** Bounded last-active label carried in blocking_reason (e.g. `Type@start..end`). */
    const val MAX_CHECKPOINT_LABEL = 120

    /** Maximum in-progress window checkpoints persisted in resume progress. */
    const val MAX_CHECKPOINTS = 16

    /** Kernel requested-types limit; bounds completed types per checkpoint. */
    const val MAX_CHECKPOINT_TYPES = 64

    /** Kernel unit type limit; bounds any persisted type name. */
    const val MAX_TYPE_LENGTH = 80

    /** Kernel window count limit (0 <= count < 10^9). */
    const val MAX_WINDOW_COUNT = 999_999_999

    val gson: Gson = GsonBuilder()
        .registerTypeAdapter(Instant::class.java, object : JsonSerializer<Instant> {
            override fun serialize(
                src: Instant?,
                typeOfSrc: Type?,
                context: JsonSerializationContext?,
            ): JsonElement = JsonPrimitive(src?.toString())
        })
        .create()

    fun recordTree(record: Any): JsonElement = gson.toJsonTree(record)

    /** Deterministic per-record sort key (metadata.id); empty string when absent. */
    fun recordId(element: JsonElement): String {
        if (!element.isJsonObject) return ""
        val metadata = element.asJsonObject.get("metadata")
        if (metadata == null || !metadata.isJsonObject) return ""
        val id = metadata.asJsonObject.get("id") ?: return ""
        return if (id.isJsonPrimitive) id.asString else ""
    }

    private fun base(
        type: String,
        requestId: String,
        epoch: String,
        device: String,
        capturedAt: Instant,
        window: Window,
        state: String,
    ): JsonObject = JsonObject().apply {
        addProperty("contract", HC2_CONTRACT)
        addProperty("request_id", requestId)
        addProperty("device", device)
        addProperty("epoch", epoch)
        addProperty("type", type)
        addProperty("captured_at", iso(capturedAt))
        addProperty("start", window.startIso)
        addProperty("end", window.endIso)
        addProperty("state", state)
    }

    private fun JsonObject.bounds(actualStart: Instant, actualEnd: Instant) {
        addProperty("actual_start", iso(actualStart))
        addProperty("actual_end", iso(actualEnd))
    }

    private fun JsonObject.records(records: List<JsonElement>) {
        val array = JsonArray()
        records.forEach { array.add(it) }
        add("records", array)
    }

    private fun emit(body: JsonObject): String = CanonicalJson.canonical(body)

    fun recordsUnit(
        type: String,
        requestId: String,
        epoch: String,
        device: String,
        capturedAt: Instant,
        window: Window,
        state: String,
        records: List<JsonElement>,
        actualStart: Instant = window.start,
        actualEnd: Instant = window.end,
    ): String = base(type, requestId, epoch, device, capturedAt, window, state).apply {
        bounds(actualStart, actualEnd)
        records(records)
    }.let(::emit)

    fun confirmUnit(
        type: String,
        requestId: String,
        epoch: String,
        device: String,
        capturedAt: Instant,
        window: Window,
        digest: String,
    ): String = base(type, requestId, epoch, device, capturedAt, window, "complete").apply {
        bounds(window.start, window.end)
        addProperty("confirm", digest)
    }.let(::emit)

    fun pageUnit(
        type: String,
        requestId: String,
        epoch: String,
        device: String,
        capturedAt: Instant,
        window: Window,
        scan: String,
        number: Int,
        total: Int,
        records: List<JsonElement>,
    ): String = base(type, requestId, epoch, device, capturedAt, window, "page").apply {
        bounds(window.start, window.end)
        add("page", JsonObject().apply {
            addProperty("scan", scan)
            addProperty("number", number)
            addProperty("total", total)
        })
        records(records)
    }.let(::emit)

    fun stopUnit(
        type: String,
        requestId: String,
        epoch: String,
        device: String,
        capturedAt: Instant,
        window: Window,
        state: String,
    ): String = emit(base(type, requestId, epoch, device, capturedAt, window, state))

    fun failedUnit(
        type: String,
        requestId: String,
        epoch: String,
        device: String,
        capturedAt: Instant,
        window: Window,
    ): String = emit(base(type, requestId, epoch, device, capturedAt, window, "failed"))

    fun deleteUnit(
        type: String,
        requestId: String,
        epoch: String,
        device: String,
        capturedAt: Instant,
        window: Window,
        ids: List<String>,
    ): String = base(type, requestId, epoch, device, capturedAt, window, "complete").apply {
        bounds(window.start, window.end)
        val array = JsonArray()
        ids.forEach { id -> array.add(JsonObject().apply { addProperty("delete", id) }) }
        add("records", array)
    }.let(::emit)

    fun aggregateRecord(count: Long, window: Window): JsonObject = JsonObject().apply {
        addProperty("origins", "all")
        addProperty("count", count)
        addProperty("startTime", window.startIso)
        addProperty("endTime", window.endIso)
    }

    /**
     * Redacted remote-sync outcome for the Kernel control channel (counts/states only).
     * Dated requests add the read date range and per-window `{start_date, end_date, count}`
     * list; configured-lookback requests keep the original shape.
     */
    fun outcome(
        report: SyncReport,
        unchanged: Boolean,
        blockingReason: String?,
        maxUnits: Int = MAX_ACK_UNITS,
        readStartDate: String? = null,
        readEndDate: String? = null,
        windows: List<AckWindow>? = null,
        receiptsOverride: List<String>? = null,
    ): JsonObject {
        val units = JsonArray()
        report.units.take(maxUnits).forEach { unit ->
            val item = JsonObject().apply {
                addProperty("type", unit.type)
                addProperty("state", unit.state)
                addProperty("count", unit.count)
                addProperty("unchanged", unit.unchanged)
                unit.receipt?.let { addProperty("receipt", it) }
            }
            units.add(item)
        }
        val counts = JsonObject()
        report.counts.forEach { (key, value) -> counts.addProperty(key, value) }
        val receipts = JsonArray()
        (receiptsOverride ?: report.receipts).distinct().take(MAX_RECEIPTS).forEach { receipts.add(it) }
        return JsonObject().apply {
            addProperty("read_started_at", iso(report.startedAt))
            addProperty("read_completed_at", iso(report.completedAt))
            addProperty("unchanged", unchanged)
            add("counts", counts)
            add("units", units)
            add("receipts", receipts)
            if (readStartDate != null && readEndDate != null) {
                addProperty("read_start_date", readStartDate)
                addProperty("read_end_date", readEndDate)
            }
            if (windows != null && windows.isNotEmpty()) {
                val array = JsonArray()
                windows.forEach { window ->
                    array.add(JsonObject().apply {
                        addProperty("start_date", window.startDate)
                        addProperty("end_date", window.endDate)
                        addProperty("count", window.count)
                    })
                }
                add("windows", array)
            }
            if (blockingReason != null) addProperty("blocking_reason", blockingReason)
        }
    }
}
