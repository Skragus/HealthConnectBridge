package com.example.watchdogbridge.data.hc2

import com.example.watchdogbridge.data.local.Hc2PendingUnit
import com.example.watchdogbridge.data.local.Hc2SpoolPage
import com.example.watchdogbridge.data.local.Hc2WindowState
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID
import kotlin.math.ceil

/**
 * hc/2 sync engine: per-type windows, durable request ids + spooled bodies,
 * unchanged confirm digests, paged large scans, per-type Changes deletes,
 * separate all-origin step aggregate, and a compact redacted report.
 *
 * Every request body is persisted before the first send and replayed verbatim.
 * Window digests survive failures; a 409 reread_required clears the baseline
 * and performs one bounded full reread with a fresh request id. Permanent
 * authorization rejection stops the run without any legacy fallback.
 */
class Hc2SyncEngine(
    private val backend: Hc2Backend,
    private val store: Hc2Store,
    private val transport: Hc2Transport,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val now: () -> Instant = { Instant.now() },
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val maxAttempts: Int = 2,
    /** Looks up Health Connect record ids the bridge itself wrote (own deletions are never hc/2 deletes). */
    private val ownedRecordFilter: (suspend (List<String>) -> Set<String>)? = null,
) {
    companion object {
        const val MAX_UNIT_RECORDS = 1000
        const val MAX_PAGES = 256
        const val DELETE_WINDOW_MILLIS = 1000L
        val STOP_STATES = setOf("permission_denied", "disabled", "history_limited", "unavailable")
        val PERMANENT_STOP = setOf("permission_denied", "history_limited")
        /** Per-type Changes feeds for the domains that need reliable deletions/late edits. */
        val CHANGES_TYPES = setOf(
            "StepsRecord",
            "SleepSessionRecord",
            "WeightRecord",
            "NutritionRecord",
        )

        fun readPermission(type: String): String? = when (type) {
            "StepsRecord" -> "android.permission.health.READ_STEPS"
            "SleepSessionRecord" -> "android.permission.health.READ_SLEEP"
            "HeartRateRecord" -> "android.permission.health.READ_HEART_RATE"
            "RestingHeartRateRecord" -> "android.permission.health.READ_RESTING_HEART_RATE"
            "ExerciseSessionRecord" -> "android.permission.health.READ_EXERCISE"
            "WeightRecord" -> "android.permission.health.READ_WEIGHT"
            "BodyFatRecord" -> "android.permission.health.READ_BODY_FAT"
            "NutritionRecord" -> "android.permission.health.READ_NUTRITION"
            "ActiveCaloriesBurnedRecord" -> "android.permission.health.READ_ACTIVE_CALORIES_BURNED"
            "TotalCaloriesBurnedRecord" -> "android.permission.health.READ_TOTAL_CALORIES_BURNED"
            "DistanceRecord" -> "android.permission.health.READ_DISTANCE"
            "HydrationRecord" -> "android.permission.health.READ_HYDRATION"
            "BloodPressureRecord" -> "android.permission.health.READ_BLOOD_PRESSURE"
            "Vo2MaxRecord" -> "android.permission.health.READ_VO2_MAX"
            "BasalMetabolicRateRecord" -> "android.permission.health.READ_BASAL_METABOLIC_RATE"
            "BodyWaterMassRecord" -> "android.permission.health.READ_BODY_WATER_MASS"
            "BoneMassRecord" -> "android.permission.health.READ_BONE_MASS"
            "LeanBodyMassRecord" -> "android.permission.health.READ_LEAN_BODY_MASS"
            "FloorsClimbedRecord" -> "android.permission.health.READ_FLOORS_CLIMBED"
            "ElevationGainedRecord" -> "android.permission.health.READ_ELEVATION_GAINED"
            "OxygenSaturationRecord" -> "android.permission.health.READ_OXYGEN_SATURATION"
            "RespiratoryRateRecord" -> "android.permission.health.READ_RESPIRATORY_RATE"
            "HeartRateVariabilityRmssdRecord" -> "android.permission.health.READ_HEART_RATE_VARIABILITY"
            "BodyTemperatureRecord" -> "android.permission.health.READ_BODY_TEMPERATURE"
            "HeightRecord" -> "android.permission.health.READ_HEIGHT"
            "BloodGlucoseRecord" -> "android.permission.health.READ_BLOOD_GLUCOSE"
            else -> null
        }
    }

    private enum class Outcome { DONE, STOP_TYPE, STOPPED, REREAD }

    private inner class Run(val startedAt: Instant) {
        val units = mutableListOf<UnitSummary>()
        val receipts = mutableListOf<String>()
        val stateCounts = sortedMapOf<String, Int>()
        var recordsStored = 0
        var recordsUnchanged = 0
        var authRejected = false
        var blocking: String? = null

        fun record(unit: UnitSummary) {
            units.add(unit)
            stateCounts[unit.state] = (stateCounts[unit.state] ?: 0) + 1
            unit.receipt?.takeIf { it.isNotBlank() }?.let { receipts.add(it) }
        }

        fun counts(): Map<String, Int> = sortedMapOf<String, Int>().apply {
            stateCounts.forEach { (key, value) -> put(key, value) }
            put("units", units.size)
            put("records_stored", recordsStored)
            put("records_unchanged", recordsUnchanged)
        }

        /** C12-shaped blocking reason from the failing units recorded so far. */
        fun failedTypesReason(): String? {
            val failing = units.filter { it.state in SyncReport.FAILURE_STATES }
                .groupingBy { it.type }.eachCount()
                .toSortedMap()
            if (failing.isEmpty()) return null
            return "failed_types=" + failing.entries.joinToString(",") { "${it.key}:${it.value}" }
        }
    }

    private fun windowKey(type: String, window: Window): String =
        "$type|${window.startIso}|${window.endIso}"

    private fun epochMillis(): Long = now().toEpochMilli()

    suspend fun sync(
        window: Window,
        types: List<String>,
        aggregateDays: List<Window>,
        fullRead: Boolean = false,
    ): SyncReport {
        require(!window.end.isBefore(window.start)) { "invalid sync window" }
        val startedAt = now()
        val run = Run(startedAt)
        val replayedTypes = mutableSetOf<String>()
        val needsReread = mutableSetOf<String>()
        // No read spool from an interrupted run may be reused; pending units are the durable source.
        store.clearSpool()
        val pendingMetas = store.allPendingMeta().filter { meta ->
            meta.type in types || (meta.type == AGGREGATE_TYPE && aggregateDays.isNotEmpty())
        }
        val pageGroups = pendingMetas.filter { it.kind == "page" }.groupBy { it.scan ?: "" }
        val completeScans = mutableSetOf<String>()
        for ((scan, group) in pageGroups) {
            val totals = group.mapNotNull { it.pageTotal }.distinct()
            val numbers = group.mapNotNull { it.pageNo }
            val total = totals.singleOrNull()
            val complete = scan.isNotBlank() &&
                group.all { it.kind == "page" && it.pageNo != null && it.pageTotal != null } &&
                total != null && total in 1..MAX_PAGES &&
                group.size == total && numbers.size == total &&
                numbers.toSet() == (1..total).toSet()
            if (complete) {
                completeScans.add(scan)
                continue
            }
            // An incomplete persisted page scan (interrupted persist or crash) is never
            // replayed as a complete window: drop its units, invalidate its baseline and
            // force a fresh bounded read of the window instead of counting it complete.
            if (scan.isNotBlank()) {
                store.deletePendingForScan(scan)
            } else {
                group.forEach { store.deletePending(it.requestId) }
            }
            val windowKey = group.first().windowKey
            val previous = store.window(windowKey)
            if (previous != null) {
                store.putWindow(
                    previous.copy(
                        lastGoodDigest = null,
                        lastGoodAt = null,
                        lastState = "incomplete_scan",
                        lastAttemptAt = epochMillis(),
                        failureCount = previous.failureCount + 1,
                    )
                )
            }
            needsReread.add(group.first().type)
        }
        val emittedScans = mutableSetOf<String>()
        val replayMetas = mutableListOf<PendingUnitMeta>()
        for (meta in pendingMetas) {
            if (meta.kind == "page") {
                val scan = meta.scan ?: continue
                if (scan !in completeScans) continue
                if (emittedScans.add(scan)) {
                    replayMetas.addAll(pageGroups.getValue(scan).sortedBy { it.pageNo ?: Int.MAX_VALUE })
                }
            } else {
                replayMetas.add(meta)
            }
        }
        for (meta in replayMetas) {
            if (run.authRejected) break
            if (fullRead && meta.kind == "confirm") {
                // A full read resends records; an unaccepted digest confirm is dropped.
                store.deletePending(meta.requestId)
                continue
            }
            // Load one persisted body at a time so a large paged scan never
            // materialises every page body in heap during replay.
            val pending = store.pending(meta.requestId) ?: continue
            replayedTypes.add(pending.type)
            val outcome = try {
                deliver(pending, run)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                run.record(UnitSummary(pending.type, "failed", pending.recordCount, null, false))
                if (run.blocking == null) {
                    run.blocking = run.failedTypesReason() ?: "failed_types=${pending.type}:1"
                }
                Outcome.STOP_TYPE
            }
            when (outcome) {
                Outcome.REREAD -> if (pending.kind == "confirm") needsReread.add(pending.type)
                Outcome.STOPPED -> break
                else -> Unit
            }
        }
        for (type in types) {
            if (run.authRejected) break
            if (type in replayedTypes && type !in needsReread) continue
            try {
                syncRecordType(type, window, run, forceFresh = fullRead || type in needsReread)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // One unreadable type (including an Error such as OutOfMemoryError)
                // is reported failed; the remaining requested types still finish.
                reportTypeFailure(type, window, run, error)
            }
        }
        if (aggregateDays.isNotEmpty() && AGGREGATE_TYPE !in types) {
            val skip = AGGREGATE_TYPE in replayedTypes && AGGREGATE_TYPE !in needsReread
            if (!skip) {
                try {
                    syncAggregates(aggregateDays, run, forceFresh = fullRead)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    reportTypeFailure(
                        AGGREGATE_TYPE,
                        Window(aggregateDays.first().start, aggregateDays.last().end),
                        run,
                        error,
                    )
                }
            }
        }
        val completedAt = now()
        return SyncReport(
            startedAt = startedAt,
            completedAt = completedAt,
            units = run.units.toList(),
            counts = run.counts(),
            authRejected = run.authRejected,
            blockingReason = run.blocking,
            receipts = run.receipts.distinct(),
        )
    }

    private suspend fun deliver(unit: Hc2PendingUnit, run: Run): Outcome {
        var attempts = unit.attempts
        var result: SendResult
        while (true) {
            attempts++
            result = transport.sendUnit(unit.bodyJson)
            if (result is SendResult.Retryable && attempts < maxAttempts) {
                store.putPending(unit.copy(attempts = attempts, lastError = result.detail.take(80)))
                sleep(250L * attempts)
                continue
            }
            break
        }
        return when (result) {
            is SendResult.Accepted -> {
                store.deletePending(unit.requestId)
                accepted(unit, result, run)
                Outcome.DONE
            }
            is SendResult.Retryable -> {
                store.putPending(unit.copy(attempts = attempts, lastError = result.detail.take(80)))
                run.blocking = "upload_retry_pending"
                Outcome.STOP_TYPE
            }
            is SendResult.AuthFailure -> {
                store.putPending(unit.copy(attempts = attempts, lastError = "${result.status}"))
                run.authRejected = true
                run.blocking = "authorization_rejected"
                Outcome.STOPPED
            }
            is SendResult.Conflict -> {
                store.deletePending(unit.requestId)
                if (result.detail == "reread_required" && unit.kind == "confirm") {
                    val previous = store.window(unit.windowKey)
                    if (previous != null) {
                        store.putWindow(previous.copy(lastGoodDigest = null, lastGoodAt = null))
                    }
                    Outcome.REREAD
                } else {
                    val previous = store.window(unit.windowKey)
                    if (previous != null) {
                        store.putWindow(
                            previous.copy(
                                lastState = if (result.detail == "page_conflict") "page_conflict" else "conflict",
                                lastAttemptAt = epochMillis(),
                                failureCount = previous.failureCount + 1,
                                lastGoodDigest = previous.lastGoodDigest,
                            )
                        )
                    }
                    run.blocking = if (result.detail == "page_conflict") "page_conflict" else "request_conflict_identity"
                    Outcome.STOP_TYPE
                }
            }
            is SendResult.Permanent -> {
                store.deletePending(unit.requestId)
                run.record(UnitSummary(unit.type, "failed", unit.recordCount, null, false))
                val previous = store.window(unit.windowKey)
                if (previous != null) {
                    store.putWindow(
                        previous.copy(
                            lastState = "failed",
                            lastAttemptAt = epochMillis(),
                            failureCount = previous.failureCount + 1,
                        )
                    )
                }
                run.blocking = "rejected_${result.detail.take(40)}"
                Outcome.STOP_TYPE
            }
        }
    }

    private suspend fun accepted(unit: Hc2PendingUnit, result: SendResult.Accepted, run: Run) {
        run.recordsStored += result.counts["stored"] ?: 0
        run.recordsUnchanged += result.counts["unchanged"] ?: 0
        val previous = store.window(unit.windowKey)
        val at = epochMillis()
        when {
            unit.kind == "confirm" -> {
                run.record(UnitSummary(unit.type, "unchanged", unit.recordCount, result.receipt, true))
                store.putWindow(
                    Hc2WindowState(
                        key = unit.windowKey,
                        type = unit.type,
                        startIso = previous?.startIso ?: "",
                        endIso = previous?.endIso ?: "",
                        lastGoodDigest = previous?.lastGoodDigest ?: result.digest,
                        lastGoodAt = at,
                        lastState = "complete",
                        lastAttemptAt = at,
                        failureCount = 0,
                        nextAttemptAt = 0,
                    )
                )
            }
            unit.kind.startsWith("stop:") -> {
                val state = unit.kind.substringAfter(':')
                run.record(UnitSummary(unit.type, state, 0, result.receipt, false))
                updateWindow(unit, previous, state, at, keepDigest = true)
            }
            unit.kind == "failed" -> {
                run.record(UnitSummary(unit.type, "failed", 0, result.receipt, false))
                updateWindow(unit, previous, "failed", at, keepDigest = true, failure = true)
            }
            unit.kind == "partial" -> {
                run.record(UnitSummary(unit.type, "partial", unit.recordCount, result.receipt, false))
                updateWindow(unit, previous, "partial", at, keepDigest = true)
            }
            unit.kind == "delete" -> {
                run.record(UnitSummary(unit.type, "complete", unit.recordCount, result.receipt, false))
                // The last delete batch carries the next Changes cursor; advance
                // it only after durable acceptance of that batch.
                unit.scan?.let { store.putToken(unit.type, it, at) }
            }
            else -> { // window, page, aggregate
                run.record(UnitSummary(unit.type, "complete", unit.recordCount, result.receipt, false))
                val digest = result.digest ?: if (unit.kind == "window" && result.state == "complete") previous?.lastGoodDigest else previous?.lastGoodDigest
                updateWindow(unit, previous, "complete", at, keepDigest = false, digest = digest)
            }
        }
    }

    private suspend fun updateWindow(
        unit: Hc2PendingUnit,
        previous: Hc2WindowState?,
        state: String,
        at: Long,
        keepDigest: Boolean,
        digest: String? = null,
        failure: Boolean = false,
    ) {
        val parts = unit.windowKey.split('|')
        store.putWindow(
            Hc2WindowState(
                key = unit.windowKey,
                type = unit.type,
                startIso = previous?.startIso ?: parts.getOrElse(1) { "" },
                endIso = previous?.endIso ?: parts.getOrElse(2) { "" },
                lastGoodDigest = if (keepDigest) previous?.lastGoodDigest else (digest ?: previous?.lastGoodDigest),
                lastGoodAt = if (keepDigest) previous?.lastGoodAt else at,
                lastState = state,
                lastAttemptAt = at,
                failureCount = if (failure) (previous?.failureCount ?: 0) + 1 else 0,
                nextAttemptAt = 0,
            )
        )
    }

    private suspend fun syncRecordType(
        type: String,
        window: Window,
        run: Run,
        forceFresh: Boolean,
    ) {
        val key = windowKey(type, window)
        val granted = backend.grantedPermissions()
        val permission = readPermission(type)
        if (permission == null || permission !in granted) {
            store.deleteToken(type)
            handleStopState(type, window, key, "permission_denied", run)
            return
        }
        val previous = store.window(key)
        val capturedAt = now()
        // Acquire the Changes token before the bounded read (bootstrap safety).
        var token: String? = null
        if (type in CHANGES_TYPES) {
            token = store.token(type)
            if (token == null) {
                val fresh = backend.changesToken(type)
                if (fresh != null) {
                    store.putToken(type, fresh, epochMillis())
                    token = fresh
                }
            }
        } else {
            store.deleteToken(type)
        }
        val sink = StreamSink(type)
        val read = try {
            backend.readRecordsBounded(type, window.start, window.end) { page -> sink.accept(page) }
        } catch (cancelled: CancellationException) {
            sink.cleanup()
            throw cancelled
        } catch (error: Throwable) {
            sink.cleanup()
            throw error
        }
        when (read) {
            is TypeRead.NoData -> {
                if (read.state == "failed") {
                    // A multi-page stream that failed after one small page still
                    // reports a partial read over the actual subrange, never zero.
                    val recovered = sink.takeSmallRecords()
                    if (recovered != null) {
                        val bounds = recordBounds(recovered, window.start, window.end)
                        sendPartial(type, window, key, recovered, bounds.first, bounds.second, capturedAt, run)
                        return
                    }
                }
                sink.cleanup()
                when (read.state) {
                    in STOP_STATES -> {
                        if (read.state in PERMANENT_STOP) store.deleteToken(type)
                        handleStopState(type, window, key, read.state, run)
                    }
                    else -> {
                        val id = newId()
                        val unit = Hc2PendingUnit(
                            requestId = id,
                            type = type,
                            kind = "failed",
                            windowKey = key,
                            bodyJson = Hc2Json.failedUnit(
                                type, id, backend.epoch, backend.deviceId, capturedAt, window
                            ),
                            recordCount = 0,
                            createdAt = epochMillis(),
                        )
                        sendNew(unit, run)
                    }
                }
                return
            }
            is TypeRead.Partial -> {
                sink.cleanup()
                sendPartial(
                    type, window, key, read.records, read.actualStart, read.actualEnd, capturedAt, run
                )
                return
            }
            is TypeRead.Streamed -> {
                if (!sendStreamed(type, window, key, sink, read, capturedAt, run)) return
            }
            is TypeRead.Complete -> {
                sink.cleanup()
                val records = read.records
                if (records.size > MAX_UNIT_RECORDS) {
                    if (!sendPaged(type, window, key, records, capturedAt, run)) return
                } else {
                    val digest = CanonicalJson.windowDigest(records)
                    val baseline = previous?.lastGoodDigest
                    val outcome = if (baseline != null && baseline == digest && !forceFresh) {
                        val id = newId()
                        val unit = Hc2PendingUnit(
                            requestId = id,
                            type = type,
                            kind = "confirm",
                            windowKey = key,
                            bodyJson = Hc2Json.confirmUnit(
                                type, id, backend.epoch, backend.deviceId, capturedAt, window, digest
                            ),
                            recordCount = records.size,
                            createdAt = epochMillis(),
                        )
                        val confirmOutcome = sendNew(unit, run)
                        if (confirmOutcome == Outcome.REREAD) {
                            sendFull(type, window, key, records, capturedAt, run)
                        } else {
                            confirmOutcome
                        }
                    } else {
                        sendFull(type, window, key, records, capturedAt, run)
                    }
                    // Fail closed: a rejected or retry-pending window/confirm never
                    // drains Changes or advances the per-type cursor past its data.
                    if (outcome != Outcome.DONE) return
                }
            }
        }
        // Advance the per-type cursor only after durable window acceptance.
        if (run.authRejected || run.blocking == "request_conflict_identity" || run.blocking == "page_conflict") return
        // Fail closed: any pending unit of this type (window, page, partial, confirm,
        // delete, failed, stop:*) is unaccepted work; never drain past it.
        if (store.hasPendingForType(type)) return
        if (type in CHANGES_TYPES) drainDeletes(type, window, token, run)
    }

    private suspend fun sendFull(
        type: String,
        window: Window,
        key: String,
        records: List<com.google.gson.JsonElement>,
        capturedAt: Instant,
        run: Run,
    ): Outcome {
        val id = newId()
        val unit = Hc2PendingUnit(
            requestId = id,
            type = type,
            kind = "window",
            windowKey = key,
            bodyJson = Hc2Json.recordsUnit(
                type, id, backend.epoch, backend.deviceId, capturedAt, window,
                "complete", records
            ),
            recordCount = records.size,
            createdAt = epochMillis(),
        )
        return sendNew(unit, run)
    }

    /** Bounded transient spool sink: one provider page at a time, persisted before the next read. */
    private inner class StreamSink(private val type: String) {
        var scan: String? = null
            private set
        var pageCount = 0
            private set
        var recordCount = 0
            private set

        suspend fun accept(page: List<JsonElement>) {
            val currentScan = scan ?: newId().also { scan = it }
            pageCount++
            recordCount += page.size
            val sorted = page.sortedBy { Hc2Json.recordId(it) }
            val array = JsonArray()
            sorted.forEach { array.add(it) }
            store.putSpoolPage(
                Hc2SpoolPage(
                    id = "$currentScan:$pageCount",
                    scan = currentScan,
                    pageNo = pageCount,
                    type = type,
                    recordsJson = CanonicalJson.canonical(array),
                    recordCount = sorted.size,
                    createdAt = epochMillis() + pageCount,
                )
            )
        }

        suspend fun cleanup() {
            scan?.let { store.deleteSpool(it) }
        }

        /** Materialise a bounded (<= MAX_UNIT_RECORDS) streamed read after a failure; null when too large. */
        suspend fun takeSmallRecords(): List<JsonElement>? {
            if (pageCount == 0 || recordCount > MAX_UNIT_RECORDS) return null
            val currentScan = scan ?: return null
            val records = mutableListOf<JsonElement>()
            for (number in 1..pageCount) {
                val page = store.spoolPage(currentScan, number) ?: return null
                val parsed = try {
                    JsonParser.parseString(page.recordsJson)
                } catch (_: Exception) {
                    return null
                }
                if (!parsed.isJsonArray) return null
                parsed.asJsonArray.forEach { records.add(it) }
            }
            cleanup()
            return records
        }
    }

    private suspend fun sendStreamed(
        type: String,
        window: Window,
        key: String,
        sink: StreamSink,
        read: TypeRead.Streamed,
        capturedAt: Instant,
        run: Run,
    ): Boolean {
        if (sink.pageCount == 0 || sink.pageCount != read.pageCount || sink.recordCount != read.recordCount) {
            sink.cleanup()
            throw IllegalStateException("streamed read spool mismatch")
        }
        val total = sink.pageCount
        if (total > MAX_PAGES) {
            sink.cleanup()
            run.blocking = "too_many_records"
            val id = newId()
            val unit = Hc2PendingUnit(
                requestId = id,
                type = type,
                kind = "failed",
                windowKey = key,
                bodyJson = Hc2Json.failedUnit(
                    type, id, backend.epoch, backend.deviceId, capturedAt, window
                ),
                recordCount = 0,
                createdAt = epochMillis(),
            )
            sendNew(unit, run)
            return false
        }
        val scan = sink.scan ?: throw IllegalStateException("missing spool scan")
        val ids = mutableListOf<String>()
        try {
            for (number in 1..total) {
                val spooled = store.spoolPage(scan, number)
                    ?: throw IllegalStateException("missing spool page $number")
                val parsed = JsonParser.parseString(spooled.recordsJson)
                val records = if (parsed.isJsonArray) parsed.asJsonArray.toList() else emptyList()
                val id = newId()
                val unit = Hc2PendingUnit(
                    requestId = id,
                    type = type,
                    kind = "page",
                    windowKey = key,
                    bodyJson = Hc2Json.pageUnit(
                        type, id, backend.epoch, backend.deviceId, capturedAt, window,
                        scan, number, total, records
                    ),
                    recordCount = records.size,
                    scan = scan,
                    pageNo = number,
                    pageTotal = total,
                    createdAt = epochMillis() + number - 1,
                )
                // Persist each page body before materialising the next spool page.
                store.putPending(unit)
                store.deleteSpoolPage(scan, number)
                ids.add(id)
            }
        } catch (cancelled: CancellationException) {
            // No partial page set may survive an interrupted persist: drop the units
            // already written for this scan so replay cannot mistake them for the window.
            withContext(NonCancellable) {
                try { store.deletePendingForScan(scan) } catch (_: Throwable) {}
                try { store.deleteSpool(scan) } catch (_: Throwable) {}
            }
            throw cancelled
        } catch (error: Throwable) {
            try { store.deletePendingForScan(scan) } catch (_: Throwable) {}
            try { store.deleteSpool(scan) } catch (_: Throwable) {}
            throw error
        }
        store.deleteSpool(scan)
        // Every page body is persisted in Room before the first send; send one at a time.
        for (id in ids) {
            val unit = store.pending(id) ?: continue
            when (deliver(unit, run)) {
                Outcome.DONE -> Unit
                else -> return false
            }
        }
        return true
    }

    private suspend fun sendPartial(
        type: String,
        window: Window,
        key: String,
        records: List<JsonElement>,
        actualStart: Instant,
        actualEnd: Instant,
        capturedAt: Instant,
        run: Run,
    ) {
        if (records.isEmpty() || records.size > MAX_UNIT_RECORDS) {
            val id = newId()
            val unit = Hc2PendingUnit(
                requestId = id,
                type = type,
                kind = "failed",
                windowKey = key,
                bodyJson = Hc2Json.failedUnit(
                    type, id, backend.epoch, backend.deviceId, capturedAt, window
                ),
                recordCount = 0,
                createdAt = epochMillis(),
            )
            sendNew(unit, run)
            return
        }
        val id = newId()
        val unit = Hc2PendingUnit(
            requestId = id,
            type = type,
            kind = "partial",
            windowKey = key,
            bodyJson = Hc2Json.recordsUnit(
                type, id, backend.epoch, backend.deviceId, capturedAt, window,
                "partial", records, actualStart, actualEnd
            ),
            recordCount = records.size,
            createdAt = epochMillis(),
        )
        sendNew(unit, run)
    }

    private fun recordBounds(
        records: List<JsonElement>,
        start: Instant,
        end: Instant,
    ): Pair<Instant, Instant> {
        var low: Instant? = null
        var high: Instant? = null
        for (element in records) {
            if (!element.isJsonObject) continue
            val obj = element.asJsonObject
            val startText = obj.get("startTime")?.takeIf { it.isJsonPrimitive }?.asString
                ?: obj.get("time")?.takeIf { it.isJsonPrimitive }?.asString
            val endText = obj.get("endTime")?.takeIf { it.isJsonPrimitive }?.asString ?: startText
            val recordStart = try { startText?.let(Instant::parse) } catch (_: Exception) { null }
            val recordEnd = try { endText?.let(Instant::parse) } catch (_: Exception) { null }
            if (recordStart != null && (low == null || recordStart < low)) low = recordStart
            if (recordEnd != null && (high == null || recordEnd > high)) high = recordEnd
        }
        val lo = maxOf(start, low ?: start)
        val hi = minOf(end, high ?: end)
        return if (lo < hi) lo to hi else start to end
    }

    /** Record one type as failed without touching its last-good digest or emitting zero/deletes. */
    private suspend fun reportTypeFailure(
        type: String,
        window: Window,
        run: Run,
        error: Throwable,
    ) {
        if (error is CancellationException) throw error
        val key = windowKey(type, window)
        try {
            val id = newId()
            val unit = Hc2PendingUnit(
                requestId = id,
                type = type,
                kind = "failed",
                windowKey = key,
                bodyJson = Hc2Json.failedUnit(
                    type, id, backend.epoch, backend.deviceId, now(), window
                ),
                recordCount = 0,
                createdAt = epochMillis(),
            )
            val outcome = sendNew(unit, run)
            if (outcome != Outcome.DONE && run.blocking == null) {
                run.blocking = run.failedTypesReason() ?: "failed_types=$type:1"
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (secondary: Throwable) {
            if (secondary is CancellationException) throw secondary
            // Even a secondary failure (e.g. OOM while spooling the failure body)
            // must leave the type reported failed, never zeroed or deleted.
            run.record(UnitSummary(type, "failed", 0, null, false))
            try {
                val previous = store.window(key)
                if (previous != null) {
                    store.putWindow(
                        previous.copy(
                            lastState = "failed",
                            lastAttemptAt = epochMillis(),
                            failureCount = previous.failureCount + 1,
                        )
                    )
                }
            } catch (storageError: Throwable) {
                if (storageError is CancellationException) throw storageError
            }
            if (run.blocking == null) {
                run.blocking = run.failedTypesReason() ?: "failed_types=$type:1"
            }
        }
    }

    private suspend fun sendPaged(
        type: String,
        window: Window,
        key: String,
        records: List<com.google.gson.JsonElement>,
        capturedAt: Instant,
        run: Run,
    ): Boolean {
        val total = ceil(records.size.toDouble() / MAX_UNIT_RECORDS).toInt()
        if (total > MAX_PAGES) {
            run.blocking = "too_many_records"
            val id = newId()
            val unit = Hc2PendingUnit(
                requestId = id,
                type = type,
                kind = "failed",
                windowKey = key,
                bodyJson = Hc2Json.failedUnit(
                    type, id, backend.epoch, backend.deviceId, capturedAt, window
                ),
                recordCount = 0,
                createdAt = epochMillis(),
            )
            sendNew(unit, run)
            return false
        }
        val scan = newId()
        val pending = mutableListOf<Hc2PendingUnit>()
        for (index in 0 until total) {
            val chunk = records.subList(
                index * MAX_UNIT_RECORDS,
                minOf((index + 1) * MAX_UNIT_RECORDS, records.size),
            )
            val id = newId()
            pending.add(
                Hc2PendingUnit(
                    requestId = id,
                    type = type,
                    kind = "page",
                    windowKey = key,
                    bodyJson = Hc2Json.pageUnit(
                        type, id, backend.epoch, backend.deviceId, capturedAt, window,
                        scan, index + 1, total, chunk
                    ),
                    recordCount = chunk.size,
                    scan = scan,
                    pageNo = index + 1,
                    pageTotal = total,
                    createdAt = epochMillis() + index,
                )
            )
        }
        // Persist every page before sending the first one.
        pending.forEach { store.putPending(it) }
        for (unit in pending) {
            when (deliver(unit, run)) {
                Outcome.DONE -> Unit
                else -> return false
            }
        }
        return true
    }

    private suspend fun drainDeletes(type: String, window: Window, token: String?, run: Run) {
        if (token == null) return
        val drain = backend.drainChanges(type, token)
        if (drain.expired) {
            store.deleteToken(type)
            val fresh = backend.changesToken(type)
            if (fresh != null) store.putToken(type, fresh, epochMillis())
            run.blocking = "changes_token_expired"
            return
        }
        val rawDeletes = drain.deletedIds.distinct()
        val owned: Set<String> = if (rawDeletes.isEmpty() || ownedRecordFilter == null) {
            emptySet()
        } else {
            try {
                ownedRecordFilter.invoke(rawDeletes)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Fail closed: without the written-id lookup a phone deletion of our
                // own exported record could be uploaded as a real ContextKernel withdrawal.
                return
            }
        }
        val deletes = rawDeletes.filterNot { it in owned }
        if (deletes.isEmpty()) {
            store.putToken(type, drain.nextToken, epochMillis())
            return
        }
        val deleteWindow = Window(window.start, window.start.plusMillis(DELETE_WINDOW_MILLIS))
        val deleteKey = windowKey(type, deleteWindow)
        val chunks = deletes.chunked(MAX_UNIT_RECORDS)
        val units = chunks.mapIndexed { index, chunk ->
            val id = newId()
            Hc2PendingUnit(
                requestId = id,
                type = type,
                kind = "delete",
                windowKey = deleteKey,
                bodyJson = Hc2Json.deleteUnit(
                    type, id, backend.epoch, backend.deviceId, now(), deleteWindow, chunk
                ),
                recordCount = chunk.size,
                scan = if (index == chunks.lastIndex) drain.nextToken else null,
                createdAt = epochMillis() + index,
            )
        }
        // Spool every delete batch before sending so a crash replays them exactly.
        units.forEach { store.putPending(it) }
        for (unit in units) {
            if (deliver(unit, run) != Outcome.DONE) return
        }
    }

    private suspend fun syncAggregates(days: List<Window>, run: Run, forceFresh: Boolean = false) {
        val granted = backend.grantedPermissions()
        if ("android.permission.health.READ_STEPS" !in granted) {
            handleStopState(
                AGGREGATE_TYPE,
                Window(days.first().start, days.last().end),
                windowKey(AGGREGATE_TYPE, Window(days.first().start, days.last().end)),
                "permission_denied",
                run,
            )
            return
        }
        for (day in days) {
            if (run.authRejected) return
            try {
            val key = windowKey(AGGREGATE_TYPE, day)
            val previous = store.window(key)
            val capturedAt = now()
            when (val aggregate = backend.aggregateSteps(day.start, day.end)) {
                is AggregateRead.NoData -> {
                    if (aggregate.state == "permission_denied" || aggregate.state == "unavailable") {
                        handleStopState(
                            AGGREGATE_TYPE,
                            Window(days.first().start, days.last().end),
                            windowKey(AGGREGATE_TYPE, Window(days.first().start, days.last().end)),
                            aggregate.state,
                            run,
                        )
                        return
                    }
                    val id = newId()
                    val unit = Hc2PendingUnit(
                        requestId = id,
                        type = AGGREGATE_TYPE,
                        kind = "failed",
                        windowKey = key,
                        bodyJson = Hc2Json.failedUnit(
                            AGGREGATE_TYPE, id, backend.epoch, backend.deviceId, capturedAt, day
                        ),
                        recordCount = 0,
                        createdAt = epochMillis(),
                    )
                    sendNew(unit, run)
                }
                is AggregateRead.Value -> {
                    val record = Hc2Json.aggregateRecord(aggregate.count, day)
                    val records = listOf<com.google.gson.JsonElement>(record)
                    val digest = CanonicalJson.windowDigest(records)
                    if (previous?.lastGoodDigest == digest && !forceFresh) {
                        val id = newId()
                        val unit = Hc2PendingUnit(
                            requestId = id,
                            type = AGGREGATE_TYPE,
                            kind = "confirm",
                            windowKey = key,
                            bodyJson = Hc2Json.confirmUnit(
                                AGGREGATE_TYPE, id, backend.epoch, backend.deviceId, capturedAt, day, digest
                            ),
                            recordCount = 1,
                            createdAt = epochMillis(),
                        )
                        val outcome = sendNew(unit, run)
                        if (outcome == Outcome.REREAD) {
                            sendFull(AGGREGATE_TYPE, day, key, records, capturedAt, run)
                        }
                    } else {
                        sendFull(AGGREGATE_TYPE, day, key, records, capturedAt, run)
                    }
                }
            }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                reportTypeFailure(AGGREGATE_TYPE, day, run, error)
            }
        }
    }

    private suspend fun handleStopState(
        type: String,
        window: Window,
        key: String,
        state: String,
        run: Run,
    ) {
        val previous = store.window(key)
        if (previous?.lastState == state) {
            // Already durably reported; do not send targetless repeats.
            run.record(UnitSummary(type, state, 0, null, false))
            return
        }
        val id = newId()
        val unit = Hc2PendingUnit(
            requestId = id,
            type = type,
            kind = "stop:$state",
            windowKey = key,
            bodyJson = Hc2Json.stopUnit(
                type, id, backend.epoch, backend.deviceId, now(), window, state
            ),
            recordCount = 0,
            createdAt = epochMillis(),
        )
        sendNew(unit, run)
    }

    private suspend fun sendNew(unit: Hc2PendingUnit, run: Run): Outcome {
        store.putPending(unit)
        return deliver(unit, run)
    }
}
