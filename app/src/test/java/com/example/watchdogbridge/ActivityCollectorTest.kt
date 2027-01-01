package com.example.watchdogbridge

import android.app.Application
import android.app.usage.UsageEvents
import androidx.test.core.app.ApplicationProvider
import com.example.watchdogbridge.data.activity.ActivityCollectRunner
import com.example.watchdogbridge.data.activity.ActivityContract
import com.example.watchdogbridge.data.activity.ActivityPostResult
import com.example.watchdogbridge.data.activity.ActivityRuntime
import com.example.watchdogbridge.data.activity.ActivitySource
import com.example.watchdogbridge.data.activity.ActivityStore
import com.example.watchdogbridge.data.activity.ActivityTransport
import com.example.watchdogbridge.data.activity.RawAppTotal
import com.example.watchdogbridge.data.activity.RawUsageEvent
import com.example.watchdogbridge.data.activity.RawUsageRead
import com.example.watchdogbridge.data.activity.RoomActivityStore
import com.example.watchdogbridge.data.activity.UsageAccess
import com.example.watchdogbridge.data.local.AppDatabase
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

private fun ackStored(): ActivityPostResult = ActivityPostResult.Ack("stored", emptyList())

/**
 * Engine-level proof for T-502 / CONTRACT C14: opt-in collection, coverage
 * states (never zero for unreadable periods), 48-hour overlap, durable spool,
 * acknowledgement-based cursor, bounded retries and terminal dispositions.
 * Synthetic package names, timestamps and an in-memory Room database only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ActivityCollectorTest {
    private val deviceId = "11111111-1111-4111-8111-111111111111"
    private val version = "4.0.9"
    private val nowMs = Instant.parse("2027-01-04T21:15:00Z").toEpochMilli()
    private val lastCompleted = ActivityContract.floorSixHour(nowMs) // 2027-01-04T18:00:00Z

    private class FakeSource : ActivitySource {
        var access = UsageAccess.GRANTED
        var unlocked = true
        var accessCalls = 0
        var unlockedCalls = 0
        var readEventsCalls = 0
        var readTotalsCalls = 0
        val readWindows = mutableListOf<Pair<Long, Long>>()
        var eventsByWindow: (Long, Long) -> RawUsageRead? = { _, _ -> RawUsageRead(emptyList()) }
        var totals: List<RawAppTotal> = emptyList()
        var totalsError: Throwable? = null
        /** Production failure shape: AndroidActivitySource returns null when the provider read fails. */
        var totalsReturnNull = false

        override fun usageAccess(): UsageAccess {
            accessCalls++
            return access
        }

        override fun isDeviceUnlocked(): Boolean {
            unlockedCalls++
            return unlocked
        }

        override fun readEvents(startMs: Long, endMs: Long): RawUsageRead? {
            readEventsCalls++
            readWindows.add(startMs to endMs)
            return eventsByWindow(startMs, endMs)
        }

        override fun readTotals(fromMs: Long, nowMs: Long): List<RawAppTotal>? {
            readTotalsCalls++
            totalsError?.let { throw it }
            if (totalsReturnNull) return null
            return totals
        }
    }

    private class FakeTransport : ActivityTransport {
        val bodies = mutableListOf<String>()
        var handler: (String) -> ActivityPostResult = { ackStored() }
        var onPost: (suspend (String) -> Unit)? = null

        override suspend fun post(bodyJson: String): ActivityPostResult {
            bodies.add(bodyJson)
            onPost?.invoke(bodyJson)
            return handler(bodyJson)
        }
    }

    private class Env(context: Application) : AutoCloseable {
        val database: AppDatabase = AppDatabase.testInstance(context)
        val store: ActivityStore = RoomActivityStore(database)
        val source = FakeSource()
        val transport = FakeTransport()
        val dao get() = database.activityDao()
        override fun close() = database.close()
    }

    private fun withEnv(block: suspend (Env) -> Unit) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val env = Env(context)
        try {
            block(env)
        } finally {
            env.close()
        }
    }

    private fun runner(
        env: Env,
        clock: () -> Long = { nowMs },
        maxAttempts: Int = 5,
    ): ActivityCollectRunner = ActivityCollectRunner(
        store = env.store,
        source = env.source,
        transport = env.transport,
        deviceId = deviceId,
        collectorVersion = version,
        now = clock,
        maxAttempts = maxAttempts,
    )

    private fun json(body: String): JsonObject = JsonParser.parseString(body).asJsonObject

    private data class Cov(val start: String, val end: String, val state: String, val count: Int)

    private fun coverage(body: String): List<Cov> =
        json(body).getAsJsonArray("coverage").map {
            val o = it.asJsonObject
            Cov(o.get("start").asString, o.get("end").asString, o.get("state").asString, o.get("count").asInt)
        }

    private fun eventApps(body: String): List<String> =
        json(body).getAsJsonArray("events").mapNotNull { it.asJsonObject.get("app")?.asString }

    private fun eventTypes(body: String): List<String> =
        json(body).getAsJsonArray("events").map { it.asJsonObject.get("type").asString }

    private fun totals(body: String): List<Triple<String, String, Long>> =
        json(body).getAsJsonArray("totals").map {
            val o = it.asJsonObject
            Triple(o.get("app").asString, o.get("period").asString, o.get("ms").asLong)
        }

    private fun batchId(body: String): String = json(body).get("batch_id").asString

    private fun eventOf(type: String, atMs: Long, pkg: String?, component: String? = null): RawUsageEvent =
        RawUsageEvent(UsageEvents.Event.ACTIVITY_RESUMED, atMs, pkg, component).let { raw ->
            when (type) {
                "app.resumed" -> raw
                "screen.on" -> RawUsageEvent(UsageEvents.Event.SCREEN_INTERACTIVE, atMs, pkg, component)
                "lock.shown" -> RawUsageEvent(UsageEvents.Event.KEYGUARD_SHOWN, atMs, pkg, component)
                else -> raw
            }
        }

    private fun daily(app: String, startMs: Long, ms: Long): RawAppTotal =
        RawAppTotal(app, "daily", startMs, startMs + ActivityContract.DAY_MS, ms, null)

    @Test
    fun offByDefaultMakesNoProviderReadNetworkOrDbWrite() = withEnv { env ->
        val status = runner(env).run(enabled = false)
        assertEquals("disabled", status.status)
        assertEquals(0, env.source.accessCalls)
        assertEquals(0, env.source.unlockedCalls)
        assertEquals(0, env.source.readEventsCalls)
        assertEquals(0, env.source.readTotalsCalls)
        assertEquals(0, env.transport.bodies.size)
        assertNull("off state must not write runtime state", env.dao.runtime())
        assertTrue("off state must not spool anything", env.dao.allBatches().isEmpty())
    }

    @Test
    fun permissionDeniedReportsDeniedZeroWindowsAndNeverAdvancesCursor() = withEnv { env ->
        env.source.access = UsageAccess.DENIED
        val status = runner(env).run(enabled = true)
        assertEquals("permission_denied", status.status)
        assertEquals("no UsageEvents read without Usage Access", 0, env.source.readEventsCalls)
        assertEquals(0, env.source.readTotalsCalls)
        assertEquals(1, env.transport.bodies.size)
        val cov = coverage(env.transport.bodies.single())
        assertEquals("first run covers the bounded 31-day lookback (124 six-hour windows)", 124, cov.size)
        assertTrue(cov.all { it.state == "denied" && it.count == 0 })
        assertFalse("denied windows are never complete", cov.any { it.state == "complete" })
        assertEquals(0L, env.store.runtime().cursorMs)
        assertFalse(env.store.runtime().firstRunDone)
        assertEquals("permission_denied", env.store.runtime().lastStatus)
    }

    @Test
    fun lockedDeviceReportsUnavailableZeroWindowsAndNeverAdvancesCursor() = withEnv { env ->
        env.source.unlocked = false
        val status = runner(env).run(enabled = true)
        assertEquals("device_locked", status.status)
        assertEquals(0, env.source.readEventsCalls)
        assertEquals(1, env.transport.bodies.size)
        val cov = coverage(env.transport.bodies.single())
        assertTrue(cov.all { it.state == "unavailable" && it.count == 0 })
        assertFalse(cov.any { it.state == "complete" })
        assertEquals(0L, env.store.runtime().cursorMs)
        assertFalse(env.store.runtime().firstRunDone)
    }

    @Test
    fun providerReadFailureIsUnavailableNotCompleteZeroAndBlocksCursorAdvance() = withEnv { env ->
        val failingWindow = lastCompleted - ActivityContract.WINDOW_MS
        env.source.eventsByWindow = { start, _ ->
            if (start == failingWindow) null else RawUsageRead(emptyList())
        }
        val status = runner(env).run(enabled = true)
        assertEquals("ok", status.status)
        val cov = coverage(env.transport.bodies.single())
        val failed = cov.filter { it.state == "unavailable" }
        assertEquals(1, failed.size)
        assertEquals(0, failed.single().count)
        assertFalse("a failed read is never complete/0", cov.any { it.state == "complete" && it.start == ActivityContract.ts(failingWindow) })
        assertEquals(123, cov.count { it.state == "complete" && it.count == 0 })
        assertEquals("cursor must not advance over an unavailable window", 0L, env.store.runtime().cursorMs)
        assertFalse(env.store.runtime().firstRunDone)
    }

    @Test
    fun zeroEventsWithNonZeroAggregateUsageIsExpiredAndCompleteZeroOnlyWhenUnused() = withEnv { env ->
        val dayStart = Instant.parse("2026-12-31T00:00:00Z").toEpochMilli()
        val usedWindow = dayStart // [Dec 31 00:00, 06:00) has the only preserved event
        env.source.eventsByWindow = { start, _ ->
            if (start == usedWindow) {
                RawUsageRead(
                    listOf(eventOf("app.resumed", usedWindow + 30 * 60_000, "com.example.used", "com.example.used/.Main"))
                )
            } else {
                RawUsageRead(emptyList())
            }
        }
        env.source.totals = listOf(daily("com.example.used", dayStart, 3_600_000))

        val status = runner(env).run(enabled = true)
        assertEquals("ok", status.status)
        val body = env.transport.bodies.single()
        val cov = coverage(body)

        val eventWindow = cov.single { it.start == ActivityContract.ts(usedWindow) }
        assertEquals("complete", eventWindow.state)
        assertEquals(1, eventWindow.count)

        // The other three windows of the day have zero events but the daily total shows usage:
        // Android pruned the event log, so they are expired (count 0), never complete/0.
        val expired = cov.filter { it.state == "expired" }
        assertEquals(3, expired.size)
        assertTrue(expired.all { it.count == 0 })
        assertEquals(
            setOf("2026-12-31T06:00:00Z", "2026-12-31T12:00:00Z", "2026-12-31T18:00:00Z"),
            expired.map { it.start }.toSet(),
        )
        // All remaining windows really were unused: read succeeded, no usage, no events.
        val completeZero = cov.filter { it.state == "complete" && it.count == 0 }
        assertEquals(120, completeZero.size)
        assertEquals(124, cov.size)

        // Read succeeded for every window (complete + expired), so after ack the cursor advances.
        assertEquals(lastCompleted, env.store.runtime().cursorMs)
        assertTrue(env.store.runtime().firstRunDone)
        // Totals travel separately from events.
        assertEquals(listOf(Triple("com.example.used", "daily", 3_600_000L)), totals(body))
        assertEquals(listOf("com.example.used"), eventApps(body))
        assertEquals(listOf("app.resumed"), eventTypes(body))
    }

    @Test
    fun firstRunPreservesEventsAndDailyWeeklyMonthlyYearlyCompletedTotalsSeparately() = withEnv { env ->
        val day = ActivityContract.DAY_MS
        val eventWindow = lastCompleted - ActivityContract.WINDOW_MS
        env.source.eventsByWindow = { start, _ ->
            if (start == eventWindow) {
                RawUsageRead(listOf(eventOf("screen.on", eventWindow + 1000, null)))
            } else {
                RawUsageRead(emptyList())
            }
        }
        val dayStart = Instant.parse("2026-12-31T00:00:00Z").toEpochMilli()
        val weekStart = Instant.parse("2026-12-28T00:00:00Z").toEpochMilli()
        val monthStart = Instant.parse("2026-12-01T00:00:00Z").toEpochMilli()
        val yearStart = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        val inProgressStart = Instant.parse("2027-01-04T00:00:00Z").toEpochMilli()
        env.source.totals = listOf(
            daily("com.example.app", dayStart, 3_600_000),
            RawAppTotal("com.example.app", "weekly", weekStart, weekStart + 7 * day, 7_200_000, null),
            RawAppTotal("com.example.app", "monthly", monthStart, Instant.parse("2027-01-01T00:00:00Z").toEpochMilli(), 36_000_000, null),
            RawAppTotal("com.example.app", "yearly", yearStart, Instant.parse("2027-01-01T00:00:00Z").toEpochMilli(), 86_400_000, null),
            // In-progress daily bucket (ends after sent_at) must never be sent.
            daily("com.example.app", inProgressStart, 123_456),
        )

        val status = runner(env).run(enabled = true)
        assertEquals("ok", status.status)
        val body = env.transport.bodies.single()
        val sent = totals(body)
        assertEquals(setOf("daily", "weekly", "monthly", "yearly"), sent.map { it.second }.toSet())
        assertEquals(4, sent.size)
        assertFalse("in-progress totals are never sent", sent.any { it.second == "daily" && it.third == 123_456L })
        val sentAt = json(body).get("sent_at").asString
        for (entry in json(body).getAsJsonArray("totals")) {
            val end = entry.asJsonObject.get("end").asString
            assertTrue("total bucket must be completed: $end <= $sentAt", end <= sentAt)
        }
        // Events are preserved with their coverage separately from totals.
        assertEquals(listOf("screen.on"), eventTypes(body))
        val cov = coverage(body)
        assertEquals(1, cov.single { it.start == ActivityContract.ts(eventWindow) }.count)
        assertEquals(124, cov.size)
    }

    @Test
    fun overlapReReadsFortyEightHoursAndCursorAdvancesOnlyAfterAck() = withEnv { env ->
        // A previous run completed up to `firstCompleted`; clock is six hours later.
        val firstCompleted = lastCompleted - ActivityContract.WINDOW_MS
        env.store.saveRuntime(ActivityRuntime(cursorMs = firstCompleted, firstRunDone = true))
        val clock = lastCompleted + 60_000
        val expectedStart = firstCompleted - ActivityContract.OVERLAP_MS
        val expectedLast = lastCompleted
        val expectedWindows = ((expectedLast - expectedStart) / ActivityContract.WINDOW_MS).toInt()
        assertEquals(9, expectedWindows)

        // Run 1: server unavailable (503 device_activity_disabled). Spool kept, cursor not advanced.
        env.transport.handler = { ActivityPostResult.Disabled(503, "device_activity_disabled") }
        val run1 = runner(env, clock = { clock }).run(enabled = true)
        assertEquals("retry", run1.status)
        assertEquals(1, run1.batchesSpooled)
        assertEquals(0, run1.batchesAcked)
        val firstBody = env.transport.bodies.single()
        val cov1 = coverage(firstBody)
        assertEquals(9, cov1.size)
        assertEquals(ActivityContract.ts(expectedStart), cov1.first().start)
        assertEquals(ActivityContract.ts(expectedLast), cov1.last().end)
        assertTrue("windows are fixed UTC-aligned six-hour intervals", cov1.all {
            Instant.parse(it.start).epochSecond % (6 * 3600) == 0L
        })
        assertEquals("cursor must not advance on a failed upload", firstCompleted, env.store.runtime().cursorMs)
        assertEquals(1, env.dao.pendingCount())

        // Run 2: server accepts. The spooled batch is replayed verbatim with the same batch_id,
        // the same 48h-overlap windows are re-read, and only then does the cursor advance.
        env.transport.handler = { ackStored() }
        val run2 = runner(env, clock = { clock }).run(enabled = true)
        assertEquals("ok", run2.status)
        assertEquals(0, run2.pending)
        assertEquals(0, run2.stalled)
        assertTrue("first post of run 2 must be the verbatim replay", env.transport.bodies.size >= 2)
        assertEquals(firstBody, env.transport.bodies[1])
        assertEquals(batchId(firstBody), batchId(env.transport.bodies[1]))
        // Fresh re-read of the same overlap windows creates a new batch with identical evidence.
        val reread = env.transport.bodies.last()
        assertNotEquals(batchId(firstBody), batchId(reread))
        assertEquals(cov1, coverage(reread))
        assertEquals(json(firstBody).getAsJsonArray("events"), json(reread).getAsJsonArray("events"))
        assertEquals(expectedLast, env.store.runtime().cursorMs)
        assertTrue(env.store.runtime().firstRunDone)
        assertEquals(0, env.dao.allBatches().size)
    }

    @Test
    fun durableSpoolReplayUsesIdenticalBatchIdAndBodyAfterCrash() = withEnv { env ->
        env.transport.onPost = { body ->
            assertEquals("batch body must be persisted in Room before the first send", 1, env.dao.pendingCount())
            assertEquals("the persisted body is exactly the sent body", body, env.dao.pendingBatches().single().bodyJson)
        }
        env.transport.handler = {
            throw CancellationException("synthetic crash after persist, before acknowledgement")
        }
        var crashed = false
        try {
            runner(env).run(enabled = true)
        } catch (_: CancellationException) {
            crashed = true
        }
        assertTrue(crashed)
        val stored = env.dao.pendingBatches().single()
        assertEquals("pending", stored.state)
        assertEquals(0, stored.attempts)
        assertEquals(0L, env.store.runtime().cursorMs)

        // New process: same Room spool is replayed verbatim (same batch_id, same body).
        env.transport.handler = { ackStored() }
        val run2 = runner(env).run(enabled = true)
        assertEquals("ok", run2.status)
        assertEquals("replayed batch must be byte-identical", stored.bodyJson, env.transport.bodies.first())
        assertEquals(stored.batchId, batchId(env.transport.bodies.first()))
        assertEquals(0, env.dao.allBatches().size)
        assertEquals(lastCompleted, env.store.runtime().cursorMs)
        assertTrue(env.store.runtime().firstRunDone)
    }

    @Test
    fun serviceUnavailableKeepsSpoolAndRetriesSameBatchOnNextRun() = withEnv { env ->
        env.transport.handler = { ActivityPostResult.Disabled(503, "device_activity_disabled") }
        val run1 = runner(env).run(enabled = true)
        assertEquals("retry", run1.status)
        val pending = env.dao.pendingBatches().single()
        assertEquals(1, pending.attempts)
        assertEquals("device_activity_disabled", pending.lastError)
        assertEquals(0L, env.store.runtime().cursorMs)

        env.transport.handler = { ackStored() }
        val run2 = runner(env).run(enabled = true)
        assertEquals("ok", run2.status)
        assertEquals("503 retry replays the exact spooled body", env.transport.bodies[1], env.transport.bodies[0])
        assertEquals(0, env.dao.allBatches().size)
        assertEquals(lastCompleted, env.store.runtime().cursorMs)
    }

    @Test
    fun boundedRetriesEndStalledAndStalledSpoolPausesCollection() = withEnv { env ->
        env.transport.handler = { ActivityPostResult.Disabled(503, "device_activity_disabled") }
        val r = runner(env, maxAttempts = 3)
        assertEquals("retry", r.run(enabled = true).status)
        assertEquals("retry", r.run(enabled = true).status)
        assertEquals("stalled", r.run(enabled = true).status)
        val stalled = env.dao.allBatches().single()
        assertEquals("stalled", stalled.state)
        assertEquals(3, stalled.attempts)
        assertEquals(1, env.dao.stalledCount())
        assertEquals(0, env.dao.pendingCount())
        assertEquals(0L, env.store.runtime().cursorMs)
        assertEquals("stalled", env.store.runtime().lastStatus)
        val postsBefore = env.transport.bodies.size
        val readsBefore = env.source.readEventsCalls

        // A stalled spool is visible and pauses collection: no provider read, no post, spool kept.
        val again = r.run(enabled = true)
        assertEquals("stalled", again.status)
        assertEquals(1, again.stalled)
        assertEquals(0, again.pending)
        assertEquals(postsBefore, env.transport.bodies.size)
        assertEquals(readsBefore, env.source.readEventsCalls)
        assertEquals(1, env.dao.allBatches().size)
    }

    @Test
    fun authFailureStopsRunWithoutRetryLoopAndKeepsSpool() = withEnv { env ->
        for (result in listOf(
            ActivityPostResult.AuthFailure(401, "unauthorized"),
            ActivityPostResult.AuthFailure(403, "domain_not_permitted"),
        )) {
            env.transport.bodies.clear()
            env.transport.handler = { result }
            val cursorBefore = env.store.runtime().cursorMs
            val run1 = runner(env).run(enabled = true)
            assertEquals("auth_failed", run1.status)
            assertEquals("one post per run, no retry loop", 1, env.transport.bodies.size)
            val kept = env.dao.pendingBatches().single()
            assertEquals("auth failures never consume bounded retry attempts", 0, kept.attempts)
            assertEquals(cursorBefore, env.store.runtime().cursorMs)
            val readsAfterRun1 = env.source.readEventsCalls

            val run2 = runner(env).run(enabled = true)
            assertEquals("auth_failed", run2.status)
            assertEquals("one post per scheduled run, never a loop inside a run", 2, env.transport.bodies.size)
            assertEquals("no provider re-read while the spool blocks", readsAfterRun1, env.source.readEventsCalls)
            assertEquals(1, env.dao.pendingCount())
            assertTrue(env.dao.allBatches().single().lastError!!.startsWith("auth_"))
            assertEquals(cursorBefore, env.store.runtime().cursorMs)

            // Clean up between loop iterations by accepting the kept spool.
            env.transport.handler = { ackStored() }
            val cleanup = runner(env).run(enabled = true)
            assertEquals("ok", cleanup.status)
            assertEquals(0, env.dao.allBatches().size)
        }
    }

    @Test
    fun ackPerEntryStatusesDuplicateConflictRefusedAndReplayAreAcknowledged() = withEnv { env ->
        val variants = listOf(
            ActivityPostResult.Ack(
                "stored",
                listOf(
                    com.example.watchdogbridge.data.activity.ActivityEntryResult("coverage", 0, "stored", "stored"),
                    com.example.watchdogbridge.data.activity.ActivityEntryResult("events", 0, "duplicate", "duplicate"),
                    com.example.watchdogbridge.data.activity.ActivityEntryResult("events", 1, "conflict", "content_conflict"),
                    com.example.watchdogbridge.data.activity.ActivityEntryResult("totals", 0, "refused", "suppressed"),
                ),
            ),
            ActivityPostResult.Ack("replay", emptyList()),
        )
        for (ack in variants) {
            env.transport.bodies.clear()
            env.transport.handler = { ack }
            val run = runner(env).run(enabled = true)
            assertEquals("ok", run.status)
            assertEquals(1, run.batchesAcked)
            assertEquals(0, env.dao.allBatches().size)
            assertEquals(lastCompleted, env.store.runtime().cursorMs)
        }
    }

    @Test
    fun suppressedIsTerminalDroppedFencesWindowsNeverResentAndDoesNotAdvanceCursor() = withEnv { env ->
        val newWindowStart = lastCompleted // [Jan 4 18:00, Jan 5 00:00) is not part of the first run
        env.source.eventsByWindow = { start, _ ->
            if (start == newWindowStart) {
                RawUsageRead(listOf(eventOf("screen.on", newWindowStart + 1000, null)))
            } else {
                RawUsageRead(emptyList())
            }
        }
        env.transport.handler = { ActivityPostResult.Suppressed(emptyList()) }
        val run1 = runner(env).run(enabled = true)
        assertEquals("suppressed", run1.status)
        assertEquals("suppressed batch is dropped from the spool", 0, env.dao.allBatches().size)
        assertEquals("suppressed never advances the cursor", 0L, env.store.runtime().cursorMs)
        assertEquals(1, env.transport.bodies.size)
        val suppressedBody = env.transport.bodies.single()
        val suppressedWindows = coverage(suppressedBody).map { "${Instant.parse(it.start).toEpochMilli()}:${Instant.parse(it.end).toEpochMilli()}" }.toSet()
        assertEquals(124, suppressedWindows.size)
        assertEquals("suppressed windows are fenced durably", suppressedWindows, env.store.suppressedWindows())
        val readsAfterRun1 = env.source.readEventsCalls

        // Same clock: every due window is fenced -> nothing is re-read or resent under a new batch_id.
        env.transport.handler = { ackStored() }
        val run2 = runner(env).run(enabled = true)
        assertEquals("suppressed", run2.status)
        assertEquals("fenced suppressed windows are never resent", 1, env.transport.bodies.size)
        assertEquals("fenced suppressed windows are never re-read", readsAfterRun1, env.source.readEventsCalls)
        assertEquals(0L, env.store.runtime().cursorMs)

        // Six hours later a new (unfenced) window appears: only that window is read and sent.
        val clock2 = lastCompleted + ActivityContract.WINDOW_MS + 60_000
        val run3 = runner(env, clock = { clock2 }).run(enabled = true)
        assertEquals("ok", run3.status)
        assertEquals("only the new unfenced window is sent", 2, env.transport.bodies.size)
        val run3Body = env.transport.bodies[1]
        assertNotEquals(batchId(suppressedBody), batchId(run3Body))
        val cov3 = coverage(run3Body)
        assertEquals(1, cov3.size)
        assertEquals(ActivityContract.ts(newWindowStart), cov3.single().start)
        assertEquals("complete", cov3.single().state)
        assertEquals(1, cov3.single().count)
        assertEquals(1, run3.windowsRead)
        assertEquals(lastCompleted + ActivityContract.WINDOW_MS, env.store.runtime().cursorMs)
        assertFalse("no suppressed window was resent", coverage(run3Body).any { it.start == "2027-01-04T12:00:00Z" })
    }

    @Test
    fun batchIdConflictDropsThatBatchWithoutAdvancingCursorThenRecovers() = withEnv { env ->
        env.transport.handler = { ActivityPostResult.BatchConflict(409, "batch_id_conflict") }
        val run1 = runner(env).run(enabled = true)
        assertEquals("rejected", run1.status)
        assertEquals(0, env.dao.allBatches().size)
        assertEquals(0L, env.store.runtime().cursorMs)
        val rejectedBody = env.transport.bodies.single()

        env.transport.handler = { ackStored() }
        val run2 = runner(env).run(enabled = true)
        assertEquals("ok", run2.status)
        assertNotEquals(batchId(rejectedBody), batchId(env.transport.bodies[1]))
        assertEquals(lastCompleted, env.store.runtime().cursorMs)
    }

    @Test
    fun permanentBadBatchDropsWithoutAdvancingCursorAndIsNotResent() = withEnv { env ->
        for (status in listOf(400, 413, 422)) {
            env.transport.bodies.clear()
            env.transport.handler = { ActivityPostResult.Permanent(status, "invalid_batch") }
            val cursorBefore = env.store.runtime().cursorMs
            val run1 = runner(env).run(enabled = true)
            assertEquals("rejected", run1.status)
            assertEquals(0, env.dao.allBatches().size)
            assertEquals("permanent bad batch never advances the cursor", cursorBefore, env.store.runtime().cursorMs)
            val dropped = env.transport.bodies.single()
            val run2 = runner(env).run(enabled = true)
            assertEquals(2, env.transport.bodies.size)
            assertNotEquals("permanently dropped batch is not resent", batchId(dropped), batchId(env.transport.bodies[1]))
            assertEquals(cursorBefore, env.store.runtime().cursorMs)
            // Accept the replacement batch so the next loop iteration starts clean.
            env.transport.handler = { ackStored() }
            val cleanup = runner(env).run(enabled = true)
            assertEquals("ok", cleanup.status)
            assertEquals(0, env.dao.allBatches().size)
        }
    }

    @Test
    fun excludedPackagesAreFilteredBeforeCountingSpoolingAndStorage() = withEnv { env ->
        assertFalse(env.store.addExclusion("1invalid"))
        assertFalse(env.store.addExclusion("bad package"))
        assertTrue(env.store.addExclusion("com.example.secret"))
        assertTrue(env.store.addExclusion("com.example.totalonly"))
        assertEquals(setOf("com.example.secret", "com.example.totalonly"), env.store.exclusions())

        val windowStart = lastCompleted - ActivityContract.WINDOW_MS
        val dayStart = Instant.parse("2026-12-31T00:00:00Z").toEpochMilli()
        env.source.eventsByWindow = { start, _ ->
            if (start == windowStart) {
                RawUsageRead(
                    listOf(
                        eventOf("app.resumed", windowStart + 1000, "com.example.secret", "com.example.secret/.Main"),
                        eventOf("app.resumed", windowStart + 2000, "com.example.allowed", "com.example.allowed/.Main"),
                        eventOf("screen.on", windowStart + 3000, null),
                    )
                )
            } else {
                RawUsageRead(emptyList())
            }
        }
        env.source.totals = listOf(
            daily("com.example.secret", dayStart, 9_000_000),
            daily("com.example.totalonly", dayStart, 8_000_000),
            daily("com.example.allowed", dayStart, 1_000_000),
        )

        val status = runner(env).run(enabled = true)
        assertEquals("ok", status.status)
        val body = env.transport.bodies.single()
        assertFalse("excluded package must never appear anywhere in the batch", body.contains("com.example.secret"))
        assertFalse(body.contains("com.example.totalonly"))
        assertEquals(listOf("com.example.allowed"), eventApps(body))
        assertEquals(listOf("app.resumed", "screen.on"), eventTypes(body))
        assertEquals(listOf("com.example.allowed"), totals(body).map { it.first })
        val window = coverage(body).single { it.start == ActivityContract.ts(windowStart) }
        assertEquals("count excludes filtered events before storage", 2, window.count)
        assertEquals("complete", window.state)
    }

    @Test
    fun chunkedRunAdvancesCursorOnlyWhenEveryBatchIsAcknowledged() = withEnv { env ->
        // 2500 events in the last window force two event batches (coverage only in the first).
        val windowStart = lastCompleted - ActivityContract.WINDOW_MS
        env.source.eventsByWindow = { start, _ ->
            if (start == windowStart) {
                RawUsageRead(
                    (0 until 2500).map { i ->
                        eventOf("app.resumed", windowStart + 1000 + i, "com.example.app${i % 10}", "com.example.app/.Main")
                    }
                )
            } else {
                RawUsageRead(emptyList())
            }
        }
        var calls = 0
        env.transport.handler = {
            calls++
            if (calls == 1) ackStored() else ActivityPostResult.Disabled(503, "device_activity_disabled")
        }
        val run1 = runner(env).run(enabled = true)
        assertEquals("retry", run1.status)
        assertEquals("run produced multiple batches", 2, run1.batchesSpooled)
        assertEquals(1, run1.batchesAcked)
        assertEquals(1, run1.pending)
        assertEquals("one acknowledged chunk of a multi-batch run never advances the cursor", 0L, env.store.runtime().cursorMs)
        assertEquals(2, env.transport.bodies.size)
        for (body in env.transport.bodies) {
            assertTrue(body.toByteArray(Charsets.UTF_8).size <= ActivityContract.MAX_BODY_BYTES)
            assertTrue(json(body).getAsJsonArray("events").size() <= ActivityContract.MAX_EVENTS)
        }
        assertEquals(2000, json(env.transport.bodies[0]).getAsJsonArray("events").size())
        assertEquals(500, json(env.transport.bodies[1]).getAsJsonArray("events").size())

        // Next run drains the remaining chunk, re-reads the unacknowledged range and advances.
        env.transport.handler = { ackStored() }
        val run2 = runner(env).run(enabled = true)
        assertEquals("ok", run2.status)
        assertEquals(0, run2.pending)
        assertEquals(lastCompleted, env.store.runtime().cursorMs)
        assertEquals(0, env.dao.allBatches().size)
    }

    @Test
    fun totalsReadFailureMarksWindowsUnavailableAndDoesNotAdvanceCursor() = withEnv { env ->
        val eventWindow = lastCompleted - ActivityContract.WINDOW_MS
        env.source.eventsByWindow = { start, _ ->
            if (start == eventWindow) {
                RawUsageRead(listOf(eventOf("app.resumed", eventWindow + 1000, "com.example.app", "com.example.app/.Main")))
            } else {
                RawUsageRead(emptyList())
            }
        }
        // Both failure shapes: a thrown provider exception and the production
        // AndroidActivitySource shape (null return when the aggregate read failed).
        env.source.totalsError = IllegalStateException("synthetic aggregate read failure")

        val run1 = runner(env).run(enabled = true)
        assertEquals("unavailable", run1.status)
        assertEquals("no events are read when totals failed", 0, env.source.readEventsCalls)
        val cov = coverage(env.transport.bodies.single())
        assertEquals(124, cov.size)
        assertTrue("a totals read failure marks every window unavailable/0", cov.all { it.state == "unavailable" && it.count == 0 })
        assertFalse("no window is complete/0 when totals failed", cov.any { it.state == "complete" })
        assertEquals(0L, env.store.runtime().cursorMs)
        assertFalse(env.store.runtime().firstRunDone)

        // Production shape: provider returns null (not an exception) -> same fail-closed result.
        env.source.totalsError = null
        env.source.totalsReturnNull = true
        val run2 = runner(env).run(enabled = true)
        assertEquals("unavailable", run2.status)
        assertEquals("no events are read when totals return null", 0, env.source.readEventsCalls)
        val cov2 = coverage(env.transport.bodies.last())
        assertEquals(124, cov2.size)
        assertTrue("null totals mark every window unavailable/0", cov2.all { it.state == "unavailable" && it.count == 0 })
        assertFalse("null totals never produce complete/0", cov2.any { it.state == "complete" })
        assertEquals(0L, env.store.runtime().cursorMs)
        assertFalse(env.store.runtime().firstRunDone)

        // Once aggregate reads succeed (empty list = genuinely no usage is success), the same
        // windows are re-read and the cursor advances.
        env.source.totalsReturnNull = false
        val run3 = runner(env).run(enabled = true)
        assertEquals("ok", run3.status)
        assertEquals(lastCompleted, env.store.runtime().cursorMs)
        assertTrue(env.store.runtime().firstRunDone)
    }

    @Test
    fun expiredIsDetectedFromWeeklyAndMonthlyTotalsWithoutDailyAggregates() = withEnv { env ->
        // Mid-year first run: Android keeps only ~7 days of daily aggregates, so old windows
        // with zero events must be expired based on weekly/monthly totals alone.
        val clock = Instant.parse("2027-07-15T12:00:00Z").toEpochMilli()
        val last = ActivityContract.floorSixHour(clock) // 2027-07-15T12:00:00Z
        val weeklyStart = Instant.parse("2027-07-05T00:00:00Z").toEpochMilli() // Monday
        val monthlyStart = Instant.parse("2027-06-01T00:00:00Z").toEpochMilli()
        val monthlyEnd = Instant.parse("2027-07-01T00:00:00Z").toEpochMilli()
        env.source.totals = listOf(
            RawAppTotal("com.example.used", "weekly", weeklyStart, weeklyStart + 7 * ActivityContract.DAY_MS, 5_400_000, null),
            RawAppTotal("com.example.used", "monthly", monthlyStart, monthlyEnd, 20_000_000, null),
        )

        val status = runner(env, clock = { clock }).run(enabled = true)
        assertEquals("ok", status.status)
        val cov = coverage(env.transport.bodies.single())
        val totalsOut = totals(env.transport.bodies.single())
        assertTrue("no daily aggregate exists in this scenario", totalsOut.none { it.second == "daily" })
        assertEquals(setOf("weekly", "monthly"), totalsOut.map { it.second }.toSet())

        // Inside the weekly bucket only (outside monthly): zero events + weekly usage => expired.
        val weeklyWindow = cov.single { it.start == "2027-07-06T00:00:00Z" }
        assertEquals("expired", weeklyWindow.state)
        assertEquals(0, weeklyWindow.count)
        // Inside the monthly bucket only (outside weekly/daily): expired.
        val monthlyWindow = cov.single { it.start == "2027-06-15T00:00:00Z" }
        assertEquals("expired", monthlyWindow.state)
        assertEquals(0, monthlyWindow.count)
        // After both buckets end and with no usage at all: genuinely complete/0.
        val unused = cov.single { it.start == "2027-07-14T12:00:00Z" }
        assertEquals("complete", unused.state)
        assertEquals(0, unused.count)
        assertFalse(
            "zero-event windows with weekly/monthly usage are never complete/0",
            cov.any { it.state == "complete" && it.count == 0 && (it.start == "2027-07-06T00:00:00Z" || it.start == "2027-06-15T00:00:00Z") },
        )
        // Every window was read successfully (complete or expired), so the cursor advances.
        assertEquals(last, env.store.runtime().cursorMs)
        assertTrue(env.store.runtime().firstRunDone)
    }

    @Test
    fun stalledBatchRecoversAfterCooldownAndServerBecomesAvailable() = withEnv { env ->
        var clock = nowMs
        env.transport.handler = { ActivityPostResult.Disabled(503, "device_activity_disabled") }
        val r = runner(env, clock = { clock }, maxAttempts = 2)
        assertEquals("retry", r.run(enabled = true).status)
        assertEquals("stalled", r.run(enabled = true).status)
        val stalled = env.dao.allBatches().single()
        assertEquals("stalled", stalled.state)
        assertEquals(2, stalled.attempts)
        assertEquals(nowMs + ActivityCollectRunner.STALLED_RETRY_MS, stalled.nextAttemptAt)
        assertEquals(0L, env.store.runtime().cursorMs)
        val postsAfterStall = env.transport.bodies.size
        assertEquals(2, postsAfterStall)

        // Inside the cooldown: still stalled, no provider read, no post.
        clock = nowMs + ActivityCollectRunner.STALLED_RETRY_MS - 1000
        val cooling = r.run(enabled = true)
        assertEquals("stalled", cooling.status)
        assertEquals(1, cooling.stalled)
        assertEquals(postsAfterStall, env.transport.bodies.size)
        assertEquals(1, env.dao.stalledCount())

        // Cooldown elapsed and the server now answers: the stalled batch is replayed verbatim,
        // accepted, and collection resumes (new windows read, cursor advances).
        clock = nowMs + ActivityCollectRunner.STALLED_RETRY_MS + 1000
        env.transport.handler = { ackStored() }
        val recovered = r.run(enabled = true)
        assertEquals("ok", recovered.status)
        assertEquals(0, recovered.stalled)
        assertEquals(0, recovered.pending)
        assertEquals("stalled batch replay uses the identical spooled body", env.transport.bodies[postsAfterStall], env.transport.bodies.first())
        assertEquals(0, env.dao.allBatches().size)
        assertEquals(0, env.dao.stalledCount())
        assertTrue("collection recovers after the server starts answering", env.store.runtime().cursorMs > 0L)
        assertTrue(env.store.runtime().firstRunDone)
    }

    @Test
    fun ownerRetryMovesStalledBatchBackToPendingAndReplaysSameBody() = withEnv { env ->
        env.transport.handler = { ActivityPostResult.Disabled(503, "device_activity_disabled") }
        val r = runner(env, maxAttempts = 2)
        r.run(enabled = true)
        r.run(enabled = true)
        assertEquals("stalled", env.dao.allBatches().single().state)
        assertEquals(1, env.dao.stalledCount())
        assertEquals(0, env.dao.pendingCount())
        val originalBody = env.transport.bodies.first()
        assertEquals(2, env.transport.bodies.size)

        // Explicit owner recovery (UI "Retry Stalled Batches" -> resetStalled): stalled -> pending,
        // attempts reset, durable body kept; it retries immediately, before any cooldown.
        env.store.resetStalled()
        assertEquals(0, env.dao.stalledCount())
        assertEquals(1, env.dao.pendingCount())
        val released = env.dao.pendingBatches().single()
        assertEquals(0, released.attempts)
        assertEquals(0L, released.nextAttemptAt)
        assertEquals(originalBody, released.bodyJson)

        env.transport.handler = { ackStored() }
        val run = r.run(enabled = true)
        assertEquals("ok", run.status)
        assertEquals("owner-retried batch replays the identical body", env.transport.bodies[2], originalBody)
        assertEquals(0, env.dao.allBatches().size)
        assertEquals(0, env.dao.stalledCount())
        assertTrue(env.store.runtime().cursorMs > 0L)
    }
}
