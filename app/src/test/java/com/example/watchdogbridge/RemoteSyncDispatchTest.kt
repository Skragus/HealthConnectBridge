package com.example.watchdogbridge

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.hc2.AGGREGATE_TYPE
import com.example.watchdogbridge.data.hc2.AckWindow
import com.example.watchdogbridge.data.hc2.AggregateRead
import com.example.watchdogbridge.data.hc2.CanonicalJson
import com.example.watchdogbridge.data.hc2.ChangesDrain
import com.example.watchdogbridge.data.hc2.Hc2Backend
import com.example.watchdogbridge.data.hc2.Hc2Json
import com.example.watchdogbridge.data.hc2.Hc2SyncRunner
import com.example.watchdogbridge.data.hc2.Hc2Transport
import com.example.watchdogbridge.data.hc2.RemoteProgress
import com.example.watchdogbridge.data.hc2.RemoteProgressStore
import com.example.watchdogbridge.data.hc2.RemoteRangeOrchestrator
import com.example.watchdogbridge.data.hc2.SendResult
import com.example.watchdogbridge.data.hc2.SyncReport
import com.example.watchdogbridge.data.hc2.TypeRead
import com.example.watchdogbridge.data.hc2.UnitSummary
import com.example.watchdogbridge.data.hc2.WindowCheckpoint
import com.example.watchdogbridge.data.hc2.planDayWindows
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.network.RemoteAck
import com.example.watchdogbridge.network.RemoteSyncRequest
import com.example.watchdogbridge.worker.HealthConnectDailyWorker
import com.example.watchdogbridge.worker.WorkerUtil
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Exercises the actual dated-vs-configured dispatch in the worker/runner and the
 * failure paths of persisted dated-sync progress (retry, claim conflict, stale
 * claim re-claim and bounded receipts).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteSyncDispatchTest {
    private class MemoryProgressStore : RemoteProgressStore {
        var raw: String? = null
        val saves = mutableListOf<RemoteProgress>()
        override fun load(): RemoteProgress = RemoteProgress.parse(raw)
        override fun save(progress: RemoteProgress) {
            saves.add(progress)
            raw = progress.toJson()
        }
        override fun clear() {
            raw = null
        }
    }

    private class FakeBackend(
        private val granted: Set<String> = setOf("android.permission.health.READ_NUTRITION"),
        private val readResults: Map<String, TypeRead> = emptyMap(),
        private val failType: String? = null,
        private val failure: Throwable? = null,
        private val cancelOnRead: Int? = null,
        private val cancelType: String? = null,
    ) : Hc2Backend {
        override val deviceId = "phone-1"
        override val epoch = "store-A"
        val reads = mutableListOf<Pair<Instant, Instant>>()
        var aggregateCalls = 0
        private var cancelled = false
        override suspend fun grantedPermissions(): Set<String> = granted
        override suspend fun readRecordsBounded(
            type: String,
            start: Instant,
            end: Instant,
            onPage: suspend (List<JsonElement>) -> Unit,
        ): TypeRead {
            reads.add(start to end)
            if (!cancelled && type == cancelType && cancelOnRead != null && reads.size > cancelOnRead) {
                cancelled = true
                throw CancellationException("worker cancelled")
            }
            if (type == failType && failure != null) throw failure
            return readResults[type] ?: TypeRead.Complete(emptyList())
        }
        override suspend fun aggregateSteps(start: Instant, end: Instant): AggregateRead {
            aggregateCalls++
            return AggregateRead.Value(0)
        }
        override suspend fun changesToken(type: String): String? = null
        override suspend fun drainChanges(type: String, token: String): ChangesDrain =
            ChangesDrain(emptyList(), emptyList(), token, false)
    }

    private class ThrowingProgressStore(private val error: Throwable) : RemoteProgressStore {
        private var loads = 0
        override fun load(): RemoteProgress {
            loads++
            if (loads == 1) throw error
            return RemoteProgress(null)
        }
        override fun save(progress: RemoteProgress) {}
        override fun clear() {}
    }

    private class FakeTransport(private val scripted: Map<Int, SendResult> = emptyMap()) : Hc2Transport {
        val sent = mutableListOf<String>()
        private var counter = 0
        override suspend fun sendUnit(canonicalBody: String): SendResult {
            sent.add(canonicalBody)
            val obj = JsonParser.parseString(canonicalBody).asJsonObject
            counter++
            scripted[counter]?.let { return it }
            val state = obj.get("state").asString
            val records = obj.getAsJsonArray("records")
            val digest = when {
                obj.has("confirm") -> obj.get("confirm").asString
                state == "complete" && records != null -> CanonicalJson.windowDigest(records.map { it })
                else -> null
            }
            return SendResult.Accepted(
                receipt = "receipt-$counter",
                state = state,
                digest = digest,
                counts = mapOf("stored" to (records?.size() ?: 0), "unchanged" to 0),
                projection = "capture_only",
            )
        }
    }

    private fun report(
        receipts: List<String> = listOf("00000000-0000-0000-0000-000000000001"),
        count: Int = 3,
        blocking: String? = null,
        counts: Map<String, Int> = mapOf("complete" to 1, "units" to 1),
    ): SyncReport {
        val at = Instant.parse("2026-03-06T03:00:00Z")
        val units = if (blocking != null) emptyList() else listOf(
            UnitSummary("NutritionRecord", "complete", count, receipts.firstOrNull(), false)
        )
        return SyncReport(at, at, units, counts, false, blocking, receipts)
    }

    private fun resetWorkerSeams() {
        HealthConnectDailyWorker.databaseProvider = { AppDatabase.getDatabase(it) }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, prefs, db ->
            Hc2SyncRunner(ctx, prefs, db)
        }
    }

    @Test
    fun reportRemoteClearsProgressOnlyWhenAckAccepted() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PreferencesRepository(context)
        val database = AppDatabase.testInstance(context)
        try {
            val progressStore = MemoryProgressStore()
            val persisted = RemoteProgress(
                requestId = "req-progress",
                windows = listOf(AckWindow("2026-03-05", "2026-03-05", 4)),
                receipts = listOf("00000000-0000-0000-0000-000000000001"),
            )
            progressStore.save(persisted)
            var ackResult: RemoteAck = RemoteAck.Retry
            val runner = Hc2SyncRunner(
                context, prefs, database, progressStore,
                ackSender = { _, _ -> ackResult },
            )
            val range = Hc2SyncRunner.RemoteRangeOutcome(
                requestedStartDate = "2026-03-05",
                requestedEndDate = "2026-03-05",
                readStartDate = "2026-03-05",
                readEndDate = "2026-03-05",
                windows = listOf(AckWindow("2026-03-05", "2026-03-05", 3)),
                complete = true,
                receipts = listOf("00000000-0000-0000-0000-000000000001"),
            )

            runner.reportRemote("req-progress", "tok-1", report(), range)
            assertEquals("Retry must keep resume progress", persisted, RemoteProgress.parse(progressStore.raw))
            val retried = database.hc2Dao().allAcks().single()
            assertEquals(1, retried.attempts)

            ackResult = RemoteAck.Conflict("claim_conflict")
            runner.reportRemote("req-progress", "tok-1", report(), range)
            assertEquals("409 claim conflict must keep resume progress", persisted, RemoteProgress.parse(progressStore.raw))
            assertTrue("stale-claim ack is discarded", database.hc2Dao().allAcks().isEmpty())

            ackResult = RemoteAck.Accepted
            runner.reportRemote("req-progress", "tok-2", report(), range)
            assertNull("accepted ack ends resume progress", progressStore.raw)
            assertTrue(database.hc2Dao().allAcks().isEmpty())
        } finally {
            database.close()
        }
    }

    @Test
    fun acceptedAckForDifferentRequestKeepsOpenProgress() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PreferencesRepository(context)
        val database = AppDatabase.testInstance(context)
        try {
            val progressStore = MemoryProgressStore()
            val open = RemoteProgress(
                requestId = "req-open",
                windows = listOf(AckWindow("2026-03-05", "2026-03-05", 4)),
                receipts = listOf("00000000-0000-0000-0000-000000000001"),
            )
            progressStore.save(open)
            val runner = Hc2SyncRunner(
                context, prefs, database, progressStore,
                ackSender = { _, _ -> RemoteAck.Accepted },
            )
            val range = Hc2SyncRunner.RemoteRangeOutcome(
                requestedStartDate = "2026-03-05",
                requestedEndDate = "2026-03-05",
                readStartDate = "2026-03-05",
                readEndDate = "2026-03-05",
                windows = listOf(AckWindow("2026-03-05", "2026-03-05", 3)),
                complete = true,
                receipts = listOf("00000000-0000-0000-0000-000000000002"),
            )

            runner.reportRemote("req-other", "tok-other", report(), range)
            assertTrue("the other request's accepted ack is removed", database.hc2Dao().allAcks().isEmpty())
            assertEquals(
                "an accepted ack for a different request must not clear the open request's progress",
                open,
                RemoteProgress.parse(progressStore.raw),
            )
        } finally {
            database.close()
        }
    }

    @Test
    fun workerStartFlushAcceptsAckPersistedByRetry() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        prefs.setLookbackDays(1)
        val database = AppDatabase.testInstance(context)
        val progressStore = MemoryProgressStore()
        val open = RemoteProgress(
            requestId = "req-retry-flush",
            windows = listOf(AckWindow("2026-03-05", "2026-03-05", 2)),
            receipts = listOf("00000000-0000-0000-0000-000000000001"),
        )
        progressStore.save(open)
        val range = Hc2SyncRunner.RemoteRangeOutcome(
            requestedStartDate = "2026-03-05",
            requestedEndDate = "2026-03-05",
            readStartDate = "2026-03-05",
            readEndDate = "2026-03-05",
            windows = listOf(AckWindow("2026-03-05", "2026-03-05", 2)),
            complete = true,
            receipts = listOf("00000000-0000-0000-0000-000000000001"),
        )
        val retrying = Hc2SyncRunner(
            context, prefs, database, progressStore,
            ackSender = { _, _ -> RemoteAck.Retry },
        )
        retrying.reportRemote("req-retry-flush", "tok-retry", report(), range)
        val persisted = database.hc2Dao().allAcks().single()
        assertEquals(1, persisted.attempts)
        assertEquals("Retry must keep resume progress", open, RemoteProgress.parse(progressStore.raw))

        val acceptedBodies = mutableListOf<String>()
        val backend = FakeBackend()
        val transport = FakeTransport()
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db, progressStore,
                backendOverride = backend,
                transportOverride = transport,
                ackSender = { _, body -> acceptedBodies.add(body); RemoteAck.Accepted },
            )
        }
        try {
            val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context).build()
            val result = worker.doWork()
            assertTrue(result is ListenableWorker.Result.Success)
            assertEquals(
                "worker-start flushPendingAcks must deliver the ack persisted by the Retry",
                listOf(persisted.bodyJson),
                acceptedBodies,
            )
            assertTrue("the accepted ack is removed", database.hc2Dao().allAcks().isEmpty())
            assertNull("an accepted retried ack clears open progress at worker start", progressStore.raw)
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun staleTokenReclaimReusesPersistedWindowsWithoutRestartingAtWindowOne() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PreferencesRepository(context)
        val database = AppDatabase.testInstance(context)
        try {
            val progressStore = MemoryProgressStore()
            val backend = FakeBackend()
            val transport = FakeTransport()
            var ackResult: RemoteAck = RemoteAck.Conflict("claim_conflict")
            val ackBodies = mutableListOf<String>()
            val runner = Hc2SyncRunner(
                context, prefs, database, progressStore,
                backendOverride = backend,
                transportOverride = transport,
                ackSender = { _, body -> ackBodies.add(body); ackResult },
            )
            val start = LocalDate.parse("2026-01-01")
            val end = LocalDate.parse("2026-02-10")
            val types = listOf("NutritionRecord")
            val first = runner.run(start, end, ZoneOffset.UTC, types, false, "req-stale", resumed = false, datedRemote = true)
            assertNotNull(first.range)
            assertTrue(first.range!!.complete)
            assertEquals(2, first.range!!.windows.size)
            assertEquals(2, backend.reads.size)

            runner.reportRemote("req-stale", "tok-stale", first.merged(), first.range)
            val persisted = RemoteProgress.parse(progressStore.raw)
            assertEquals("req-stale", persisted.requestId)
            assertEquals(2, persisted.windows.size)
            assertEquals(1, ackBodies.size)
            assertTrue(database.hc2Dao().allAcks().isEmpty())

            ackResult = RemoteAck.Accepted
            val second = runner.run(start, end, ZoneOffset.UTC, types, false, "req-stale", resumed = true, datedRemote = true)
            assertEquals("re-claim must reuse persisted windows instead of rereading", 2, backend.reads.size)
            assertNotNull(second.range)
            assertTrue(second.range!!.complete)
            assertEquals(2, second.range!!.windows.size)
            assertEquals("2026-01-01", second.range!!.readStartDate)
            assertEquals("2026-02-10", second.range!!.readEndDate)
            assertEquals(1, second.reports.size)

            runner.reportRemote("req-stale", "tok-new", second.merged(), second.range)
            assertNull(progressStore.raw)
            val body = JsonParser.parseString(ackBodies.last()).asJsonObject
            assertEquals("succeeded", body.get("status").asString)
            val outcome = body.getAsJsonObject("outcome")
            assertEquals("2026-01-01", outcome.get("read_start_date").asString)
            assertEquals("2026-02-10", outcome.get("read_end_date").asString)
            assertEquals(2, outcome.getAsJsonArray("windows").size())
        } finally {
            database.close()
        }
    }

    @Test
    fun persistedProgressReceiptsAreBoundedToAckLimit() = runBlocking {
        val store = MemoryProgressStore()
        val orchestrator = RemoteRangeOrchestrator(store)
        val start = LocalDate.parse("2026-01-01")
        val end = LocalDate.parse("2026-05-31")
        val planned = planDayWindows(start, end)
        assertTrue(planned.size >= 5)
        val outcome = orchestrator.run("req-bounded", start, end, resumed = false) { window ->
            val receipts = (1..100).map { "window-${window.startDate}-receipt-%03d".format(it) }
            report(receipts = receipts, count = 1)
        }
        assertTrue(outcome.complete)
        assertEquals(planned.size, outcome.windows.size)
        assertTrue(outcome.receipts.size <= Hc2Json.MAX_RECEIPTS)
        val raw = store.raw!!
        val parsed = JsonParser.parseString(raw).asJsonObject
        assertEquals(Hc2Json.MAX_RECEIPTS, parsed.getAsJsonArray("receipts").size())
        assertEquals(Hc2Json.MAX_RECEIPTS, RemoteProgress.parse(raw).receipts.size)
        assertEquals(planned.size, parsed.getAsJsonArray("windows").size())
        assertTrue("persisted progress must stay bounded", raw.length < 16_384)

        val oversized = RemoteProgress("req-big", emptyList(), (1..1000).map { "receipt-$it" })
        val encoded = JsonParser.parseString(oversized.toJson()).asJsonObject
        assertEquals(Hc2Json.MAX_RECEIPTS, encoded.getAsJsonArray("receipts").size())
        assertEquals(Hc2Json.MAX_RECEIPTS, RemoteProgress.parse(oversized.toJson()).receipts.size)
    }

    @Test
    fun datedRemoteRequestThroughWorkerUsesOrchestratorAndDatedAck() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        val database = AppDatabase.testInstance(context)
        val progressStore = MemoryProgressStore()
        val backend = FakeBackend()
        val transport = FakeTransport()
        val ackBodies = mutableListOf<String>()
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db, progressStore,
                backendOverride = backend,
                transportOverride = transport,
                ackSender = { _, body -> ackBodies.add(body); RemoteAck.Accepted },
            )
        }
        try {
            val todayUtc = LocalDate.now(ZoneOffset.UTC)
            val start = todayUtc.minusDays(40)
            val end = todayUtc.minusDays(1)
            val request = RemoteSyncRequest(
                id = "worker-dated-request",
                claimToken = "tok-dated",
                lookback = "requested",
                startDate = start.toString(),
                endDate = end.toString(),
                types = listOf("NutritionRecord"),
            )
            val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
                .setInputData(WorkerUtil.remoteInput(request))
                .build()
            val result = worker.doWork()
            assertTrue(result is ListenableWorker.Result.Success)
            assertTrue("dated request must persist orchestrator progress", progressStore.saves.isNotEmpty())
            assertEquals("dated range must be split into two planned windows", 2, backend.reads.size)
            assertNull("accepted dated ack clears progress", progressStore.raw)
            assertEquals(1, ackBodies.size)
            val body = JsonParser.parseString(ackBodies.single()).asJsonObject
            assertEquals("tok-dated", body.get("claim_token").asString)
            assertEquals("succeeded", body.get("status").asString)
            val outcome = body.getAsJsonObject("outcome")
            assertEquals(start.toString(), outcome.get("read_start_date").asString)
            assertEquals(end.toString(), outcome.get("read_end_date").asString)
            val windows = outcome.getAsJsonArray("windows")
            assertEquals(2, windows.size())
            assertEquals(start.toString(), windows[0].asJsonObject.get("start_date").asString)
            assertEquals(end.toString(), windows[1].asJsonObject.get("end_date").asString)
            assertTrue(outcome.getAsJsonArray("receipts").size() >= 1)
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun configuredLookbackRequestThroughWorkerUsesLegacyLoopAndLegacyAck() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        prefs.setLookbackDays(3)
        val database = AppDatabase.testInstance(context)
        val progressStore = MemoryProgressStore()
        val backend = FakeBackend()
        val transport = FakeTransport()
        val ackBodies = mutableListOf<String>()
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db, progressStore,
                backendOverride = backend,
                transportOverride = transport,
                ackSender = { _, body -> ackBodies.add(body); RemoteAck.Accepted },
            )
        }
        try {
            val request = RemoteSyncRequest(
                id = "worker-configured-request",
                claimToken = "tok-configured",
                lookback = "configured",
                startDate = null,
                endDate = null,
                types = listOf("NutritionRecord"),
            )
            val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
                .setInputData(WorkerUtil.remoteInput(request))
                .build()
            val result = worker.doWork()
            assertTrue(result is ListenableWorker.Result.Success)
            assertTrue("configured request must not use the dated orchestrator", progressStore.saves.isEmpty())
            assertNull(progressStore.raw)
            assertEquals(1, backend.reads.size)
            assertEquals(1, ackBodies.size)
            val body = JsonParser.parseString(ackBodies.single()).asJsonObject
            assertEquals("tok-configured", body.get("claim_token").asString)
            assertEquals("succeeded", body.get("status").asString)
            val outcome = body.getAsJsonObject("outcome")
            assertFalse(outcome.has("read_start_date"))
            assertFalse(outcome.has("read_end_date"))
            assertFalse(outcome.has("windows"))
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun datedRequestWithUnreadableTypeAcksTerminalFailureNamingType() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        val database = AppDatabase.testInstance(context)
        val progressStore = MemoryProgressStore()
        val sleepRecord = JsonParser.parseString(
            """{"metadata":{"id":"night-1","clientRecordVersion":1,"dataOrigin":{"packageName":"test.writer"}},"startTime":"2026-12-01T01:00:00Z","endTime":"2026-12-01T07:00:00Z"}"""
        )
        val backend = FakeBackend(
            granted = setOf(
                "android.permission.health.READ_NUTRITION",
                "android.permission.health.READ_SLEEP",
            ),
            readResults = mapOf("SleepSessionRecord" to TypeRead.Complete(listOf(sleepRecord))),
            failType = "NutritionRecord",
            failure = OutOfMemoryError("oom"),
        )
        val transport = FakeTransport()
        val ackBodies = mutableListOf<String>()
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db, progressStore,
                backendOverride = backend,
                transportOverride = transport,
                ackSender = { _, body -> ackBodies.add(body); RemoteAck.Accepted },
            )
        }
        try {
            val todayUtc = LocalDate.now(ZoneOffset.UTC)
            val start = todayUtc.minusDays(3)
            val end = todayUtc.minusDays(1)
            val request = RemoteSyncRequest(
                id = "worker-unreadable-type",
                claimToken = "tok-type",
                lookback = "requested",
                startDate = start.toString(),
                endDate = end.toString(),
                types = listOf("NutritionRecord", "SleepSessionRecord"),
            )
            val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
                .setInputData(WorkerUtil.remoteInput(request))
                .build()
            val result = worker.doWork()
            assertTrue(result is ListenableWorker.Result.Success)
            assertEquals("both requested types must be processed", 2, backend.reads.size)
            assertEquals("one terminal ack, not an endless re-claim", 1, ackBodies.size)
            val body = JsonParser.parseString(ackBodies.single()).asJsonObject
            assertEquals("tok-type", body.get("claim_token").asString)
            assertEquals("partial", body.get("status").asString)
            val outcome = body.getAsJsonObject("outcome")
            val blockingReason = outcome.get("blocking_reason").asString
            assertTrue(
                "blocking_reason must keep the failed_types shape and name the last active window/type",
                blockingReason.startsWith("failed_types=NutritionRecord:1;last=NutritionRecord@"),
            )
            assertTrue("blocking_reason must stay within the Kernel 200-char limit", blockingReason.length <= 200)
            val units = outcome.getAsJsonArray("units").map { it.asJsonObject }
            assertTrue(units.any { it.get("type").asString == "SleepSessionRecord" && it.get("state").asString == "complete" })
            assertTrue(units.any { it.get("type").asString == "NutritionRecord" && it.get("state").asString == "failed" })
            assertNull("accepted terminal ack clears resume progress", progressStore.raw)
            assertTrue(database.hc2Dao().allAcks().isEmpty())
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun workerCancellationPersistsTerminalRemoteAck() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        val database = AppDatabase.testInstance(context)
        val progressStore = ThrowingProgressStore(CancellationException("worker cancelled"))
        val ackBodies = mutableListOf<String>()
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db, progressStore,
                backendOverride = FakeBackend(),
                transportOverride = FakeTransport(),
                ackSender = { _, body -> ackBodies.add(body); RemoteAck.Accepted },
            )
        }
        try {
            val todayUtc = LocalDate.now(ZoneOffset.UTC)
            val request = RemoteSyncRequest(
                id = "worker-cancelled-request",
                claimToken = "tok-cancel",
                lookback = "requested",
                startDate = todayUtc.minusDays(2).toString(),
                endDate = todayUtc.minusDays(1).toString(),
                types = listOf("NutritionRecord"),
            )
            val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
                .setInputData(WorkerUtil.remoteInput(request))
                .build()
            var thrown: Throwable? = null
            try {
                worker.doWork()
            } catch (error: Throwable) {
                thrown = error
            }
            assertTrue(thrown is CancellationException)
            assertTrue("cancellation does not flush over the network mid-cancel", ackBodies.isEmpty())
            val ack = database.hc2Dao().allAcks().single()
            assertEquals("worker-cancelled-request", ack.requestId)
            val body = JsonParser.parseString(ack.bodyJson).asJsonObject
            assertEquals("tok-cancel", body.get("claim_token").asString)
            assertEquals("failed", body.get("status").asString)
            assertEquals(
                "worker_cancelled",
                body.getAsJsonObject("outcome").get("blocking_reason").asString,
            )
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun workerErrorPersistsTerminalRemoteAckWithoutRetryLoop() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        val database = AppDatabase.testInstance(context)
        val progressStore = ThrowingProgressStore(OutOfMemoryError("oom"))
        val ackBodies = mutableListOf<String>()
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db, progressStore,
                backendOverride = FakeBackend(),
                transportOverride = FakeTransport(),
                ackSender = { _, body -> ackBodies.add(body); RemoteAck.Accepted },
            )
        }
        try {
            val todayUtc = LocalDate.now(ZoneOffset.UTC)
            val request = RemoteSyncRequest(
                id = "worker-error-request",
                claimToken = "tok-error",
                lookback = "requested",
                startDate = todayUtc.minusDays(2).toString(),
                endDate = todayUtc.minusDays(1).toString(),
                types = listOf("NutritionRecord"),
            )
            val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
                .setInputData(WorkerUtil.remoteInput(request))
                .build()
            val result = worker.doWork()
            assertTrue("an Error must not schedule a retry loop", result is ListenableWorker.Result.Failure)
            assertEquals(1, ackBodies.size)
            val body = JsonParser.parseString(ackBodies.single()).asJsonObject
            assertEquals("failed", body.get("status").asString)
            val outcome = body.getAsJsonObject("outcome")
            assertEquals("worker_error:OutOfMemoryError", outcome.get("blocking_reason").asString)
            assertTrue("accepted terminal ack leaves no pending ack", database.hc2Dao().allAcks().isEmpty())
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun workerCancellationWithProgressPersistsPartialAckNamingLastActiveAndWindows() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        val database = AppDatabase.testInstance(context)
        val progressStore = MemoryProgressStore()
        val ackBodies = mutableListOf<String>()
        val backend = FakeBackend(
            granted = setOf(
                "android.permission.health.READ_SLEEP",
                "android.permission.health.READ_HEART_RATE",
            ),
            cancelOnRead = 3,
            cancelType = "HeartRateRecord",
        )
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db, progressStore,
                backendOverride = backend,
                transportOverride = FakeTransport(),
                ackSender = { _, body -> ackBodies.add(body); RemoteAck.Accepted },
            )
        }
        try {
            val todayUtc = LocalDate.now(ZoneOffset.UTC)
            val start = todayUtc.minusDays(40)
            val end = todayUtc.minusDays(1)
            val request = RemoteSyncRequest(
                id = "worker-cancel-progress",
                claimToken = "tok-cancel-progress",
                lookback = "requested",
                startDate = start.toString(),
                endDate = end.toString(),
                types = listOf("SleepSessionRecord", "HeartRateRecord"),
            )
            val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
                .setInputData(WorkerUtil.remoteInput(request))
                .build()
            var thrown: Throwable? = null
            try {
                worker.doWork()
            } catch (error: Throwable) {
                thrown = error
            }
            assertTrue(thrown is CancellationException)
            assertTrue("cancellation does not flush over the network mid-cancel", ackBodies.isEmpty())
            val ack = database.hc2Dao().allAcks().single()
            val body = JsonParser.parseString(ack.bodyJson).asJsonObject
            assertEquals("tok-cancel-progress", body.get("claim_token").asString)
            assertEquals("partial", body.get("status").asString)
            val outcome = body.getAsJsonObject("outcome")
            assertEquals(
                "worker_cancelled;last=HeartRateRecord@${start.plusDays(31)}..$end",
                outcome.get("blocking_reason").asString,
            )
            val windows = outcome.getAsJsonArray("windows")
            assertEquals("the completed first window is reported in the cancel ack", 1, windows.size())
            assertEquals(start.toString(), windows[0].asJsonObject.get("start_date").asString)
            assertEquals(start.plusDays(30).toString(), windows[0].asJsonObject.get("end_date").asString)
            assertEquals(start.toString(), outcome.get("read_start_date").asString)
            assertEquals(start.plusDays(30).toString(), outcome.get("read_end_date").asString)
            assertTrue("the completed types' receipts are reported", outcome.getAsJsonArray("receipts").size() >= 1)
            assertTrue("ack body stays within the Kernel result limit", ack.bodyJson.length <= Hc2Json.MAX_ACK_BODY_BYTES)
            val persisted = RemoteProgress.parse(progressStore.raw)
            assertEquals(1, persisted.windows.size)
            val checkpoint = persisted.checkpointFor(start.plusDays(31).toString(), end.toString())
            assertNotNull("the unfinished window keeps a checkpoint", checkpoint)
            assertEquals("HeartRateRecord", checkpoint!!.lastType)
            assertEquals(listOf("SleepSessionRecord"), checkpoint.completedTypes)
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun resumedWorkerContinuesFromCheckpointAfterCancellation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        val database = AppDatabase.testInstance(context)
        val progressStore = MemoryProgressStore()
        val ackBodies = mutableListOf<String>()
        var ackCalls = 0
        val backend = FakeBackend(
            granted = setOf(
                "android.permission.health.READ_SLEEP",
                "android.permission.health.READ_HEART_RATE",
            ),
            cancelOnRead = 3,
            cancelType = "HeartRateRecord",
        )
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db, progressStore,
                backendOverride = backend,
                transportOverride = FakeTransport(),
                ackSender = { _, body ->
                    ackBodies.add(body)
                    // The stale cancel ack for the old claim token is refused; the new one is accepted.
                    if (ackCalls++ == 0) RemoteAck.Conflict("claim_conflict") else RemoteAck.Accepted
                },
            )
        }
        try {
            val todayUtc = LocalDate.now(ZoneOffset.UTC)
            val start = todayUtc.minusDays(40)
            val end = todayUtc.minusDays(1)
            val request = RemoteSyncRequest(
                id = "worker-resume-checkpoint",
                claimToken = "tok-first",
                lookback = "requested",
                startDate = start.toString(),
                endDate = end.toString(),
                types = listOf("SleepSessionRecord", "HeartRateRecord"),
            )
            val firstWorker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
                .setInputData(WorkerUtil.remoteInput(request))
                .build()
            var thrown: Throwable? = null
            try {
                firstWorker.doWork()
            } catch (error: Throwable) {
                thrown = error
            }
            assertTrue(thrown is CancellationException)
            assertEquals(4, backend.reads.size)
            assertEquals("one durable cancel ack is pending", 1, database.hc2Dao().allAcks().size)

            // The lease expired and the request was re-claimed with a new token; the
            // stale cancel ack is refused (409 claim_conflict) and progress survives.
            val resumedRequest = request.copy(claimToken = "tok-resumed", claimAttempt = 2, resumed = true)
            val resumedWorker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
                .setInputData(WorkerUtil.remoteInput(resumedRequest))
                .build()
            val result = resumedWorker.doWork()
            assertTrue(result is ListenableWorker.Result.Success)
            assertEquals("only the unfinished type of window 2 is re-read", 5, backend.reads.size)
            val zone = ZoneId.systemDefault()
            assertEquals(
                start.plusDays(31).atStartOfDay(zone).toInstant(),
                backend.reads.last().first,
            )
            assertEquals(end.plusDays(1).atStartOfDay(zone).toInstant(), backend.reads.last().second)
            assertEquals(2, ackBodies.size)
            val stale = JsonParser.parseString(ackBodies[0]).asJsonObject
            assertEquals("tok-first", stale.get("claim_token").asString)
            val body = JsonParser.parseString(ackBodies[1]).asJsonObject
            assertEquals("tok-resumed", body.get("claim_token").asString)
            assertEquals("succeeded", body.get("status").asString)
            val outcome = body.getAsJsonObject("outcome")
            assertEquals(start.toString(), outcome.get("read_start_date").asString)
            assertEquals(end.toString(), outcome.get("read_end_date").asString)
            assertEquals(2, outcome.getAsJsonArray("windows").size())
            assertNull("accepted ack clears resume progress", progressStore.raw)
            assertTrue(database.hc2Dao().allAcks().isEmpty())
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun perTypeCheckpointKeepsRawRecordAndIngestContractsUnchanged() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PreferencesRepository(context)
        val database = AppDatabase.testInstance(context)
        try {
            val record = JsonParser.parseString(
                """{"metadata":{"id":"rec-1","clientRecordVersion":1,"dataOrigin":{"packageName":"test.writer"}},"startTime":"2026-12-01T01:00:00Z","endTime":"2026-12-01T02:00:00Z"}"""
            )
            val start = LocalDate.parse("2026-12-01")
            val end = LocalDate.parse("2026-12-02")
            val types = listOf("SleepSessionRecord", "NutritionRecord")
            val granted = setOf(
                "android.permission.health.READ_SLEEP",
                "android.permission.health.READ_NUTRITION",
            )
            val readResults = mapOf(
                "SleepSessionRecord" to TypeRead.Complete(listOf(record)),
                "NutritionRecord" to TypeRead.Complete(listOf(record)),
            )
            suspend fun sent(dated: Boolean): List<JsonObject> {
                val store = MemoryProgressStore()
                val transport = FakeTransport()
                val runner = Hc2SyncRunner(
                    context, prefs, database, store,
                    backendOverride = FakeBackend(granted = granted, readResults = readResults),
                    transportOverride = transport,
                    ackSender = { _, _ -> RemoteAck.Accepted },
                )
                runner.run(
                    start, end, ZoneOffset.UTC, types, fullRead = true,
                    remoteRequestId = if (dated) "req-contract" else null,
                    resumed = false, datedRemote = dated,
                )
                return transport.sent.map { JsonParser.parseString(it).asJsonObject }
            }
            fun contract(bodies: List<JsonObject>): List<List<String>> = bodies.map { body ->
                listOf(
                    body.get("contract").asString,
                    body.get("type").asString,
                    body.get("state").asString,
                    body.get("start").asString,
                    body.get("end").asString,
                    body.get("device").asString,
                    body.get("epoch").asString,
                    body.getAsJsonArray("records").toString(),
                )
            }
            val legacy = sent(dated = false)
            val dated = sent(dated = true)
            assertEquals("both paths send the same number of units", legacy.size, dated.size)
            assertEquals("raw hc/2 record units must be identical on both paths", contract(legacy), contract(dated))
            assertTrue(dated.all { it.get("contract").asString == "hc/2" })
            assertTrue(dated.all { it.getAsJsonArray("records").size() == 1 })
            assertTrue(dated.all { it.getAsJsonArray("records")[0].asJsonObject.getAsJsonObject("metadata").get("id").asString == "rec-1" })
        } finally {
            database.close()
        }
    }

    @Test
    fun fullReadDatedRequestThroughRunnerPlansSevenDayWindows() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PreferencesRepository(context)
        val database = AppDatabase.testInstance(context)
        try {
            val progressStore = MemoryProgressStore()
            val backend = FakeBackend(granted = setOf("android.permission.health.READ_SLEEP"))
            val transport = FakeTransport()
            val runner = Hc2SyncRunner(
                context, prefs, database, progressStore,
                backendOverride = backend, transportOverride = transport,
                ackSender = { _, _ -> RemoteAck.Accepted },
            )
            val start = LocalDate.parse("2026-11-07")
            val end = LocalDate.parse("2026-12-19")
            val run = runner.run(
                start, end, ZoneOffset.UTC, listOf("SleepSessionRecord"),
                fullRead = true, remoteRequestId = "req-full-windows", resumed = false, datedRemote = true,
            )
            assertNotNull(run.range)
            assertTrue(run.range!!.complete)
            assertEquals("a 43-day full read plans 7-day windows", 7, run.range!!.windows.size)
            assertEquals(7, backend.reads.size)
            assertTrue(
                "every full-read window stays within the smaller window size",
                backend.reads.all { (from, to) -> java.time.temporal.ChronoUnit.DAYS.between(from, to) <= 7 },
            )
            assertEquals("2026-11-07", run.range!!.readStartDate)
            assertEquals("2026-12-19", run.range!!.readEndDate)
            assertTrue("progress is saved after each window", progressStore.saves.size >= 7)
        } finally {
            database.close()
        }
    }

    @Test
    fun multiUnitTypeWithAcceptedThenPendingUnitIsNotCheckpointedOrCompleted() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PreferencesRepository(context)
        val start = LocalDate.parse("2026-12-01")
        val end = LocalDate.parse("2026-12-01")
        val types = listOf("NutritionRecord")
        val granted = setOf("android.permission.health.READ_NUTRITION")
        // More than MAX_UNIT_RECORDS forces a two-page (multi-unit) type.
        val records = (1..1001).map { index ->
            JsonParser.parseString(
                """{"metadata":{"id":"rec-$index","clientRecordVersion":1,"dataOrigin":{"packageName":"test.writer"}},"startTime":"2026-12-01T01:00:00Z","endTime":"2026-12-01T02:00:00Z"}"""
            )
        }
        for (blocking in listOf("upload_retry_pending", "page_conflict")) {
            val database = AppDatabase.testInstance(context)
            try {
                val progressStore = MemoryProgressStore()
                val backend = FakeBackend(
                    granted = granted,
                    readResults = mapOf("NutritionRecord" to TypeRead.Complete(records)),
                )
                val scripted = if (blocking == "upload_retry_pending") {
                    // deliver retries a Retryable once before leaving the unit pending.
                    mapOf(2 to SendResult.Retryable(503, "unavailable"), 3 to SendResult.Retryable(503, "unavailable"))
                } else {
                    mapOf(2 to SendResult.Conflict("page_conflict"))
                }
                val transport = FakeTransport(scripted)
                val runner = Hc2SyncRunner(
                    context, prefs, database, progressStore,
                    backendOverride = backend, transportOverride = transport,
                    ackSender = { _, _ -> RemoteAck.Accepted },
                )
                val run = runner.run(
                    start, end, ZoneOffset.UTC, types, fullRead = false,
                    remoteRequestId = "req-multi-$blocking", resumed = false, datedRemote = true,
                )
                assertNotNull(run.range)
                assertFalse("a type with a pending $blocking unit must not complete the window", run.range!!.complete)
                assertTrue(run.range!!.windows.isEmpty())
                val persisted = RemoteProgress.parse(progressStore.raw)
                val checkpoint = persisted.checkpointFor(start.toString(), end.toString())
                assertNotNull("the unfinished window keeps a checkpoint", checkpoint)
                assertTrue(
                    "no type may be checkpointed from a $blocking report",
                    checkpoint!!.completedTypes.isEmpty(),
                )
                assertEquals("NutritionRecord", checkpoint.lastType)
                if (blocking == "upload_retry_pending") {
                    assertTrue(run.needsRetry)
                    assertFalse("retryable blocking defers the terminal ack", Hc2SyncRunner.shouldReportRemote(run))
                } else {
                    assertFalse(run.needsRetry)
                    val ack = Hc2SyncRunner.buildRemoteAck("phone-1", "tok-1", run.merged(), run.range)
                    assertNotEquals("a $blocking report must not produce a succeeded ack", "succeeded", ack.status)
                    assertTrue(
                        "a $blocking report names its blocking reason",
                        ack.blockingReason!!.startsWith("page_conflict"),
                    )
                }

                // A resumed claim must re-read/replay the type instead of skipping the window.
                val resumedBackend = FakeBackend(
                    granted = granted,
                    readResults = mapOf("NutritionRecord" to TypeRead.Complete(records)),
                )
                val resumedTransport = FakeTransport()
                val resumedRunner = Hc2SyncRunner(
                    context, prefs, database, progressStore,
                    backendOverride = resumedBackend, transportOverride = resumedTransport,
                    ackSender = { _, _ -> RemoteAck.Accepted },
                )
                val resumed = resumedRunner.run(
                    start, end, ZoneOffset.UTC, types, fullRead = false,
                    remoteRequestId = "req-multi-$blocking", resumed = true, datedRemote = true,
                )
                assertTrue("the resumed claim completes the window", resumed.range!!.complete)
                assertEquals(1, resumed.range!!.windows.size)
                assertTrue(
                    "the unfinished type is re-read or replayed on resume, never skipped",
                    resumedTransport.sent.isNotEmpty(),
                )
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun datedStepsRequestCheckpointsStepsAndAggregateItemsAndCompletesWindow() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val prefs = PreferencesRepository(context)
        val database = AppDatabase.testInstance(context)
        try {
            val progressStore = MemoryProgressStore()
            val steps = JsonParser.parseString(
                """{"metadata":{"id":"steps-1","clientRecordVersion":1,"dataOrigin":{"packageName":"test.writer"}},"startTime":"2026-12-01T01:00:00Z","endTime":"2026-12-01T02:00:00Z"}"""
            )
            val backend = FakeBackend(
                granted = setOf("android.permission.health.READ_STEPS"),
                readResults = mapOf("StepsRecord" to TypeRead.Complete(listOf(steps))),
            )
            val transport = FakeTransport()
            val runner = Hc2SyncRunner(
                context, prefs, database, progressStore,
                backendOverride = backend, transportOverride = transport,
                ackSender = { _, _ -> RemoteAck.Accepted },
            )
            val start = LocalDate.parse("2026-12-01")
            val end = LocalDate.parse("2026-12-02")
            val run = runner.run(
                start, end, ZoneOffset.UTC, listOf("StepsRecord"),
                fullRead = false, remoteRequestId = "req-steps-aggregate", resumed = false, datedRemote = true,
            )
            assertNotNull(run.range)
            assertTrue("the steps window completes with its aggregate", run.range!!.complete)
            assertEquals(1, run.range!!.windows.size)
            assertEquals("2026-12-01", run.range!!.windows.single().startDate)
            assertEquals("2026-12-02", run.range!!.windows.single().endDate)
            assertEquals("the StepsRecord item reads the window once", 1, backend.reads.size)
            assertEquals(
                "the aggregate branch checkpoints StepsAggregate so the separate aggregate item is skipped",
                2,
                backend.aggregateCalls,
            )
            val sentTypes = transport.sent.map { JsonParser.parseString(it).asJsonObject.get("type").asString }
            assertTrue("the steps record unit is sent", "StepsRecord" in sentTypes)
            assertEquals("one aggregate unit per day is sent", 2, sentTypes.count { it == AGGREGATE_TYPE })
            val ack = Hc2SyncRunner.buildRemoteAck("phone-1", "tok-steps", run.merged(), run.range)
            assertEquals("succeeded", ack.status)
        } finally {
            database.close()
        }
    }
}
