package com.example.watchdogbridge.data.activity

import android.content.Context
import com.example.healthconnectbridge.BuildConfig
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.hc2.CanonicalJson
import com.example.watchdogbridge.data.local.ActivityWindowStateRow
import com.example.watchdogbridge.data.local.AppDatabase
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.util.UUID

/** Redacted run summary for logs/UI: counts, states and timestamps only — never app names or event content. */
data class ActivityRunStatus(
    val status: String,
    val windowsRead: Int = 0,
    val events: Int = 0,
    val batchesSpooled: Int = 0,
    val batchesAcked: Int = 0,
    val batchesDropped: Int = 0,
    val pending: Int = 0,
    val stalled: Int = 0,
    val cursorMs: Long = 0,
    val cursorIso: String = "",
)

/** One fixed six-hour UTC-aligned window. */
data class ActivityWindow(val startMs: Long, val endMs: Long)

/**
 * Opt-in Android activity collector.
 *
 * Semantics (also documented in docs/ACTIVITY_COLLECTION.md):
 * - Off switch and missing credential are checked by the caller/worker first;
 *   the off state makes NO provider read, NO network call and NO DB write.
 * - Usage Access and unlocked state are checked before any UsageEvents read.
 *   Missing access produces `denied` coverage (count 0), a locked device or a
 *   failed provider read produces `unavailable` (count 0); neither is ever
 *   `complete`/0 and neither advances the cursor.
 * - Windows are fixed 6-hour UTC-aligned intervals. Each run re-reads from
 *   max(acknowledged cursor - 48h overlap, first-run 31-day lookback, 31-day
 *   floor) through the last completed window. A window with zero events but
 *   non-zero aggregate usage is `expired` (provider pruned the event log while
 *   totals remain); a truncated read is `partial`; `complete`/0 means the read
 *   succeeded and nothing happened.
 * - Excluded packages are dropped before counting, spooling or storage.
 * - Every batch body is persisted in Room before the first send and replayed
 *   verbatim with the same batch_id. The cursor advances past the run's windows
 *   only when every batch spooled by the run was acknowledged with HTTP 200
 *   batch_status stored/replay and no pending or stalled batch remains.
 */
class ActivityCollectRunner(
    private val store: ActivityStore,
    private val source: ActivitySource,
    private val transport: ActivityTransport,
    private val deviceId: String,
    private val collectorVersion: String,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val batchIdFactory: () -> String = { UUID.randomUUID().toString() },
    private val runIdFactory: () -> String = { UUID.randomUUID().toString() },
    private val maxAttempts: Int = 5,
) {
    companion object {
        /** After exhausting bounded retry attempts a stalled batch waits this long, then retries
         *  automatically with its attempts reset. The UI also offers an explicit retry action. */
        const val STALLED_RETRY_MS = 24L * 60L * 60L * 1000L

        fun defaultRunner(
            context: Context,
            prefs: PreferencesRepository,
            database: AppDatabase,
        ): ActivityCollectRunner = ActivityCollectRunner(
            store = RoomActivityStore(database),
            source = AndroidActivitySource(context),
            transport = HttpActivityTransport(BuildConfig.BASE_URL) { prefs.getActivityApiKey() },
            deviceId = prefs.getDeviceId(),
            collectorVersion = BuildConfig.VERSION_NAME,
        )

        /** Fixed UTC-aligned six-hour windows covering [rangeStart, endExclusive); never more than the run cap. */
        fun buildWindows(rangeStart: Long, endExclusive: Long): List<ActivityWindow> {
            val aligned = ceilSixHour(rangeStart)
            val out = mutableListOf<ActivityWindow>()
            var start = aligned
            while (start + ActivityContract.WINDOW_MS <= endExclusive &&
                out.size < ActivityContract.MAX_WINDOWS_PER_RUN
            ) {
                out.add(ActivityWindow(start, start + ActivityContract.WINDOW_MS))
                start += ActivityContract.WINDOW_MS
            }
            return out
        }

        private fun ceilSixHour(ms: Long): Long {
            val floor = ActivityContract.floorSixHour(ms)
            return if (floor == ms) ms else floor + ActivityContract.WINDOW_MS
        }
    }

    private data class Drain(
        val status: String,
        val ackedIds: Set<String>,
        val acked: Int,
        val dropped: Int,
        val remaining: Int,
    )

    suspend fun run(enabled: Boolean): ActivityRunStatus {
        // Off switch: the runner is not even allowed to read the store, provider or network.
        if (!enabled) return ActivityRunStatus(status = "disabled")

        val nowMs = now()
        var runtime = store.runtime()
        // Bounded recovery: a stalled batch whose cooldown elapsed returns to pending with
        // attempts reset, so rollout-state 503/404 never disables collection permanently.
        store.releaseStalled(nowMs)
        val exclusions = store.exclusions()

        // Stalled batches still inside their cooldown pause collection: spool kept, status visible.
        val stalledBefore = store.stalledCount()
        if (stalledBefore > 0) {
            runtime = runtime.copy(lastRunAt = nowMs, lastStatus = "stalled")
            store.saveRuntime(runtime)
            return statusOf("stalled", runtime, 0, 0, 0, 0, 0)
        }

        // 1. Drain previously spooled durable batches verbatim before reading anything new.
        if (store.pendingCount() > 0) {
            val drain = uploadPending(nowMs)
            if (drain.remaining > 0 || drain.status != "ok") {
                runtime = runtime.copy(lastRunAt = nowMs, lastStatus = drain.status)
                store.saveRuntime(runtime)
                return statusOf(drain.status, runtime, 0, 0, 0, drain.acked, drain.dropped)
            }
        }

        // 2. Pending window range: cursor - 48h overlap (or the bounded first-run lookback) ..
        //    last completed 6h window, capped at the per-run window bound.
        val lastCompleted = ActivityContract.floorSixHour(nowMs)
        val firstRun = !runtime.firstRunDone && runtime.cursorMs == 0L
        val desiredStart = if (firstRun) {
            lastCompleted - ActivityContract.MAX_LOOKBACK_MS
        } else {
            runtime.cursorMs - ActivityContract.OVERLAP_MS
        }
        val earliestAllowed = lastCompleted - ActivityContract.MAX_WINDOWS_PER_RUN * ActivityContract.WINDOW_MS
        val windows = buildWindows(maxOf(desiredStart, earliestAllowed), lastCompleted)
        // Windows under a durable suppression fence (terminal server erasure) are never
        // re-read or resent; the fence keeps `suppressed` terminal across runs.
        val fenced = store.suppressedWindows()
        val activeWindows = windows.filter { it.key() !in fenced }

        // 3. Access and unlock gates BEFORE any UsageEvents read.
        var readState: String
        val coverage = mutableListOf<ActivityCoverage>()
        val allEvents = mutableListOf<ActivityEvent>()
        var totals = emptyList<ActivityTotal>()
        if (windows.isNotEmpty() && activeWindows.isEmpty()) {
            // Every due window is fenced by a terminal suppression response: nothing to send.
            readState = "suppressed"
        } else if (source.usageAccess() != UsageAccess.GRANTED) {
            // Permission missing: never read UsageEvents and never advance the cursor.
            readState = "permission_denied"
            activeWindows.forEach { coverage.add(ActivityCoverage(it.startMs, it.endMs, "denied", 0)) }
        } else if (!source.isDeviceUnlocked()) {
            // Locked / not unlocked since boot: never read UsageEvents and never advance the cursor.
            readState = "device_locked"
            activeWindows.forEach { coverage.add(ActivityCoverage(it.startMs, it.endMs, "unavailable", 0)) }
        } else {
            val rawTotals: List<RawAppTotal>? = try {
                source.readTotals(activeWindows.firstOrNull()?.startMs ?: lastCompleted, nowMs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            if (rawTotals == null) {
                // Aggregate totals failed: expired-vs-unused cannot be distinguished, so no
                // window is declared complete/0 and the cursor does not advance.
                readState = "unavailable"
                activeWindows.forEach { coverage.add(ActivityCoverage(it.startMs, it.endMs, "unavailable", 0)) }
            } else {
                readState = "ok"
                totals = prepareTotals(rawTotals, exclusions, nowMs)
                for (window in activeWindows) {
                    val read = try {
                        source.readEvents(window.startMs, window.endMs)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: SecurityException) {
                        null
                    } catch (_: Throwable) {
                        null
                    }
                    if (read == null) {
                        // Provider read failed: unavailable, never complete/0, cursor does not advance.
                        coverage.add(ActivityCoverage(window.startMs, window.endMs, "unavailable", 0))
                        continue
                    }
                    val mapped = read.events.asSequence()
                        .filter { it.timestampMs >= window.startMs && it.timestampMs < window.endMs }
                        .mapNotNull { mapRawEvent(it, exclusions) }
                        .toList()
                    val state = when {
                        read.truncated -> "partial"
                        mapped.isEmpty() && hasAggregateUsage(window, totals) -> "expired"
                        else -> "complete"
                    }
                    coverage.add(ActivityCoverage(window.startMs, window.endMs, state, mapped.size))
                    allEvents.addAll(mapped)
                }
            }
        }

        // 4. Build bounded canonical batches and persist EVERY body before the first send.
        val batches = ActivityBatchBuilder.build(
            deviceId = deviceId,
            version = collectorVersion,
            nowMs = nowMs,
            coverage = coverage,
            events = allEvents,
            totals = totals,
            batchIdFactory = batchIdFactory,
        )
        // Cursor eligibility: every window must have been read successfully. `complete` and
        // `expired` (read succeeded, events already pruned) advance; `partial`, `unavailable`
        // and `denied` never do — those windows are re-read on a later run.
        val cursorEligible = readState == "ok" && coverage.isNotEmpty() &&
            coverage.all { it.state == "complete" || it.state == "expired" }
        val coveredEndMs = if (cursorEligible) lastCompleted else 0L
        val runId = runIdFactory()
        val inserts = batches.map { batch ->
            val body = batch.canonicalJson()
            ActivitySpoolInsert(
                batchId = batch.batchId,
                bodyJson = body,
                bodyDigest = CanonicalJson.sha256Hex(body),
                coveredEndMs = coveredEndMs,
            )
        }
        val spooledIds = store.spool(runId, nowMs, inserts)

        // Diagnostics only: counts/state per window, never app names.
        if (coverage.isNotEmpty()) {
            store.putWindowStates(
                coverage.map {
                    ActivityWindowStateRow(
                        windowKey = "${it.startMs}:${it.endMs}",
                        state = it.state,
                        eventCount = it.count,
                        updatedAt = nowMs,
                    )
                }
            )
        }

        // 5. Upload pending batches oldest-first; stop on the first retryable/auth failure.
        val drain = uploadPending(nowMs)
        val status = if (drain.status != "ok") drain.status else readState

        // 6. Cursor advances ONLY when every batch of this run was acknowledged (200 stored/replay)
        //    and no pending or stalled batch remains.
        var cursorMs = runtime.cursorMs
        var firstRunDone = runtime.firstRunDone
        val allAcknowledged = spooledIds.isNotEmpty() && spooledIds.all { it in drain.ackedIds }
        if (cursorEligible && allAcknowledged && drain.status == "ok" &&
            store.pendingCount() == 0 && store.stalledCount() == 0
        ) {
            cursorMs = lastCompleted
            firstRunDone = true
        }

        runtime = runtime.copy(
            cursorMs = cursorMs,
            firstRunDone = firstRunDone,
            lastRunAt = nowMs,
            lastStatus = status,
            lastWindows = activeWindows.size,
            lastEvents = allEvents.size,
            lastBatches = batches.size,
        )
        store.saveRuntime(runtime)
        return statusOf(
            status = status,
            runtime = runtime,
            windowsRead = activeWindows.size,
            events = allEvents.size,
            batchesSpooled = spooledIds.size,
            acked = drain.acked,
            dropped = drain.dropped,
        )
    }

    private suspend fun uploadPending(nowMs: Long): Drain {
        val acked = mutableSetOf<String>()
        var dropped = 0
        var status = "ok"
        var hadSuppressed = false
        var hadRejected = false
        while (true) {
            val batch = store.pendingBatches().firstOrNull() ?: break
            if (batch.attempts >= maxAttempts) {
                store.markAttempt(
                    batch, batch.lastError ?: "retry_exhausted", "stalled", nowMs + STALLED_RETRY_MS,
                )
                status = "stalled"
                break
            }
            when (val result = transport.post(batch.bodyJson)) {
                is ActivityPostResult.Ack -> {
                    // 200 batch_status stored|replay: per-entry stored/duplicate/extended/refused/conflict
                    // entries are accounted for by the server response; the batch is done.
                    store.deleteBatch(batch.batchId)
                    acked.add(batch.batchId)
                }
                is ActivityPostResult.Suppressed -> {
                    // Terminal for collectors: drop the spooled batch and fence its windows so
                    // they are never re-read or resent under a new batch_id.
                    val keys = coverageKeysOf(batch.bodyJson)
                    if (keys.isNotEmpty()) store.putSuppressedWindows(keys, nowMs)
                    store.deleteBatch(batch.batchId)
                    dropped++
                    hadSuppressed = true
                }
                is ActivityPostResult.BatchConflict -> {
                    // 409 batch_id_conflict / device_identity_conflict: permanent, drop, never advance cursor.
                    store.deleteBatch(batch.batchId)
                    dropped++
                    hadRejected = true
                    status = "rejected"
                }
                is ActivityPostResult.Permanent -> {
                    // 400/413/422: permanent bad batch, drop without advancing the cursor.
                    store.deleteBatch(batch.batchId)
                    dropped++
                    hadRejected = true
                    status = "rejected"
                }
                is ActivityPostResult.StorageConflict,
                is ActivityPostResult.Disabled,
                is ActivityPostResult.Retryable,
                -> {
                    val code = when (result) {
                        is ActivityPostResult.StorageConflict -> "storage_conflict"
                        is ActivityPostResult.Disabled -> result.code
                        is ActivityPostResult.Retryable -> result.code
                        else -> "retry"
                    }
                    val attempts = batch.attempts + 1
                    val exhausted = attempts >= maxAttempts
                    val state = if (exhausted) "stalled" else "pending"
                    val nextAttemptAt = if (exhausted) nowMs + STALLED_RETRY_MS else 0L
                    store.markAttempt(batch.copy(attempts = attempts), code, state, nextAttemptAt)
                    status = if (exhausted) "stalled" else "retry"
                    break
                }
                is ActivityPostResult.AuthFailure -> {
                    // 401/403: stop the run without a retry loop; keep the spool untouched for later.
                    store.markAttempt(batch, "auth_${result.status}_${result.code}", "pending")
                    status = "auth_failed"
                    break
                }
            }
        }
        val remaining = store.pendingCount()
        if (status == "ok" && hadSuppressed) status = "suppressed"
        if (status == "ok" && hadRejected) status = "rejected"
        return Drain(status, acked, acked.size, dropped, remaining)
    }

    private fun mapRawEvent(raw: RawUsageEvent, exclusions: Set<String>): ActivityEvent? {
        val type = UsageEventMapping.wireType(raw.eventType) ?: return null
        val event = ActivityEvent.of(type, raw.timestampMs, raw.packageName, raw.className) ?: return null
        // Exclusion happens on-device BEFORE counting/spooling/storage.
        if (event.app != null && event.app in exclusions) return null
        return event
    }

    private fun prepareTotals(raw: List<RawAppTotal>, exclusions: Set<String>, nowMs: Long): List<ActivityTotal> {
        val out = mutableListOf<ActivityTotal>()
        for (item in raw) {
            val app = ActivityContract.normalizeApp(item.app) ?: continue
            if (app in exclusions) continue
            val total = ActivityTotal(app, item.period, item.startMs, item.endMs, item.ms, item.launches)
            if (!total.isValid(nowMs)) continue
            if (total.ms <= 0 && (total.launches ?: 0) <= 0) continue
            out.add(total)
        }
        return out.distinctBy { it.identity() }
    }

    /**
     * Zero events but non-zero aggregate usage in ANY overlapping completed total bucket
     * (daily, weekly, monthly or yearly) means Android pruned the event log (expired).
     * Daily aggregates expire after ~7 days while weekly/monthly/yearly buckets remain, so
     * a 31-day backfill must consider every period, not daily only.
     */
    private fun hasAggregateUsage(window: ActivityWindow, totals: List<ActivityTotal>): Boolean =
        totals.any { total ->
            total.ms > 0 && total.startMs < window.endMs && total.endMs > window.startMs
        }

    private fun ActivityWindow.key(): String = "$startMs:$endMs"

    /** Coverage window keys ("startMs:endMs") of a suppressed batch body, for the durable fence. */
    private fun coverageKeysOf(bodyJson: String): List<String> = try {
        val obj = JsonParser.parseString(bodyJson).asJsonObject
        obj.getAsJsonArray("coverage")?.mapNotNull { element ->
            val entry = element.asJsonObject
            val start = entry.get("start")?.asString ?: return@mapNotNull null
            val end = entry.get("end")?.asString ?: return@mapNotNull null
            "${Instant.parse(start).toEpochMilli()}:${Instant.parse(end).toEpochMilli()}"
        } ?: emptyList()
    } catch (_: Exception) {
        emptyList()
    }

    private suspend fun statusOf(
        status: String,
        runtime: ActivityRuntime,
        windowsRead: Int,
        events: Int,
        batchesSpooled: Int,
        acked: Int,
        dropped: Int,
    ): ActivityRunStatus = ActivityRunStatus(
        status = status,
        windowsRead = windowsRead,
        events = events,
        batchesSpooled = batchesSpooled,
        batchesAcked = acked,
        batchesDropped = dropped,
        pending = runCatchingCount { store.pendingCount() },
        stalled = runCatchingCount { store.stalledCount() },
        cursorMs = runtime.cursorMs,
        cursorIso = if (runtime.cursorMs > 0) ActivityContract.ts(runtime.cursorMs) else "",
    )

    private suspend fun runCatchingCount(block: suspend () -> Int): Int = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        0
    }
}
