package com.example.watchdogbridge

import android.app.Application
import android.app.usage.UsageEvents
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.example.healthconnectbridge.BuildConfig
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.activity.ActivityCollectRunner
import com.example.watchdogbridge.data.activity.ActivityContract
import com.example.watchdogbridge.data.activity.ActivityPostResult
import com.example.watchdogbridge.data.activity.ActivityRecovery
import com.example.watchdogbridge.data.activity.ActivitySource
import com.example.watchdogbridge.data.activity.ActivityTransport
import com.example.watchdogbridge.data.activity.RawAppTotal
import com.example.watchdogbridge.data.activity.RawUsageEvent
import com.example.watchdogbridge.data.activity.RawUsageRead
import com.example.watchdogbridge.data.activity.RoomActivityStore
import com.example.watchdogbridge.data.activity.UsageAccess
import com.example.watchdogbridge.data.export.NutritionExportRunner
import com.example.watchdogbridge.data.hc2.AggregateRead
import com.example.watchdogbridge.data.hc2.CanonicalJson
import com.example.watchdogbridge.data.hc2.ChangesDrain
import com.example.watchdogbridge.data.hc2.Hc2Backend
import com.example.watchdogbridge.data.hc2.Hc2SyncRunner
import com.example.watchdogbridge.data.hc2.Hc2Transport
import com.example.watchdogbridge.data.hc2.SendResult
import com.example.watchdogbridge.data.hc2.TypeRead
import com.example.watchdogbridge.data.local.ActivitySpoolBatch
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.network.RemoteAck
import com.example.watchdogbridge.network.RemoteSyncRequest
import com.example.watchdogbridge.worker.ActivityCollectWorker
import com.example.watchdogbridge.worker.HealthConnectDailyWorker
import com.example.watchdogbridge.worker.WorkerUtil
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * Worker-level proof for T-502 / CONTRACT C14: opt-in default OFF makes no
 * provider read, network call or DB write; missing dedicated credential stops
 * cleanly; status is counts/state only; and health sync stays independent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ActivityWorkerTest {
    private val nowMs = Instant.parse("2027-01-04T21:15:00Z").toEpochMilli()
    private val lastCompleted = ActivityContract.floorSixHour(nowMs)

    private class FakeActivitySource : ActivitySource {
        var access = UsageAccess.GRANTED
        var unlocked = true
        var readEventsCalls = 0
        override fun usageAccess(): UsageAccess = access
        override fun isDeviceUnlocked(): Boolean = unlocked
        override fun readEvents(startMs: Long, endMs: Long): RawUsageRead? {
            readEventsCalls++
            if (startMs == lastWindowStart) {
                return RawUsageRead(
                    listOf(
                        RawUsageEvent(
                            UsageEvents.Event.ACTIVITY_RESUMED,
                            startMs + 1000,
                            "com.example.synthetic",
                            "com.example.synthetic/.Main",
                        )
                    )
                )
            }
            return RawUsageRead(emptyList())
        }
        override fun readTotals(fromMs: Long, nowMs: Long): List<RawAppTotal>? = emptyList()
        private val lastWindowStart =
            ActivityContract.floorSixHour(Instant.parse("2027-01-04T21:15:00Z").toEpochMilli()) -
                ActivityContract.WINDOW_MS
    }

    private class FakeActivityTransport : ActivityTransport {
        val bodies = mutableListOf<String>()
        override suspend fun post(bodyJson: String): ActivityPostResult {
            bodies.add(bodyJson)
            return ActivityPostResult.Ack("stored", emptyList())
        }
    }

    private fun resetSeams() {
        ActivityCollectWorker.databaseProvider = { AppDatabase.getDatabase(it) }
        ActivityCollectWorker.runnerFactory = { c, p, db -> ActivityCollectRunner.defaultRunner(c, p, db) }
        HealthConnectDailyWorker.databaseProvider = { AppDatabase.getDatabase(it) }
        HealthConnectDailyWorker.hc2RunnerFactory = { c, p, db -> Hc2SyncRunner(c, p, db) }
        HealthConnectDailyWorker.exportRunnerFactory = { c, p, db -> NutritionExportRunner.defaultRunner(c, p, db) }
    }

    private fun freshContext(): Application {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        return context
    }

    @Test
    fun offByDefaultMakesNoProviderReadNetworkOrDbWrite() = runBlocking {
        val context = freshContext()
        val prefs = PreferencesRepository(context)
        val database = AppDatabase.testInstance(context)
        var databaseCalls = 0
        var runnerCalls = 0
        ActivityCollectWorker.databaseProvider = { databaseCalls++; database }
        ActivityCollectWorker.runnerFactory = { _, _, _ ->
            runnerCalls++
            throw AssertionError("runner must not be built while the switch is off")
        }
        try {
            assertFalse("activity collection must default OFF (owner consent)", prefs.isActivityCollectionEnabled())
            assertEquals("Android activity history: off", prefs.activityStatusLine())
            val worker = TestListenableWorkerBuilder<ActivityCollectWorker>(context).build()
            val result = worker.doWork()
            assertTrue(result is ListenableWorker.Result.Success)
            assertEquals(0, databaseCalls)
            assertEquals(0, runnerCalls)
            assertNull("no DB write while off", database.activityDao().runtime())
            assertTrue(database.activityDao().allBatches().isEmpty())
            assertEquals("", prefs.getActivityApiKey())
        } finally {
            resetSeams()
            database.close()
        }
    }

    @Test
    fun enabledWithoutDedicatedKeyStopsBeforeProviderOrNetworkAndHealthKeyStaysSeparate() = runBlocking {
        val context = freshContext()
        val prefs = PreferencesRepository(context)
        val database = AppDatabase.testInstance(context)
        prefs.setV2ApiKey("hc2-test-key")
        prefs.setActivityCollectionEnabled(true)
        var databaseCalls = 0
        var runnerCalls = 0
        ActivityCollectWorker.databaseProvider = { databaseCalls++; database }
        ActivityCollectWorker.runnerFactory = { _, _, _ ->
            runnerCalls++
            throw AssertionError("runner must not run without the dedicated activity key")
        }
        try {
            val worker = TestListenableWorkerBuilder<ActivityCollectWorker>(context).build()
            assertTrue(worker.doWork() is ListenableWorker.Result.Success)
            assertEquals("no provider/network/DB path without the dedicated key", 0, runnerCalls)
            assertEquals(0, databaseCalls)
            assertEquals("missing_key", prefs.getActivityLastStatus())
            assertEquals("hc2-test-key", prefs.getV2ApiKey())
            assertEquals("", prefs.getActivityApiKey())
            assertNull(database.activityDao().runtime())

            prefs.setActivityApiKey("  activity-key  ")
            assertEquals("activity-key", prefs.getActivityApiKey())
            assertEquals("hc2-test-key", prefs.getV2ApiKey())
            assertEquals("activity-key", context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE).getString("api_key_activity", null))
            assertEquals("hc2-test-key", context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE).getString("api_key_v2", null))
        } finally {
            resetSeams()
            database.close()
        }
    }

    @Test
    fun workerRunsCollectorAndStatusLineHasCountsOnlyNeverAppNames() = runBlocking {
        val context = freshContext()
        val prefs = PreferencesRepository(context)
        val database = AppDatabase.testInstance(context)
        prefs.setActivityCollectionEnabled(true)
        prefs.setActivityApiKey("activity-test-key")
        val source = FakeActivitySource()
        val transport = FakeActivityTransport()
        ActivityCollectWorker.databaseProvider = { database }
        ActivityCollectWorker.runnerFactory = { _, p, db ->
            ActivityCollectRunner(
                store = RoomActivityStore(db),
                source = source,
                transport = transport,
                deviceId = p.getDeviceId(),
                collectorVersion = BuildConfig.VERSION_NAME,
                now = { nowMs },
            )
        }
        try {
            val worker = TestListenableWorkerBuilder<ActivityCollectWorker>(context).build()
            assertTrue(worker.doWork() is ListenableWorker.Result.Success)
            assertEquals("ok", prefs.getActivityLastStatus())
            assertEquals(0, prefs.getActivityPending())
            assertEquals(0, prefs.getActivityStalled())
            assertTrue(prefs.getActivityLastAttempt() > 0)
            assertEquals(lastCompleted, database.activityDao().runtime()?.cursorMs)
            assertEquals(1, transport.bodies.size)
            val body = transport.bodies.single()
            assertEquals("device.activity/1", JsonParser.parseString(body).asJsonObject.get("format").asString)
            val activityDevice = JsonParser.parseString(body).asJsonObject.getAsJsonObject("device")
            assertEquals(prefs.getDeviceId(), activityDevice.get("id").asString)
            assertEquals("android", activityDevice.get("platform").asString)
            assertEquals("bridge", activityDevice.get("collector").asString)
            assertEquals(BuildConfig.VERSION_NAME, activityDevice.get("version").asString)

            val line = prefs.activityStatusLine()
            assertTrue(line.contains("Activity: ok"))
            assertTrue(line.contains("pending batches: 0"))
            assertTrue(line.contains("stalled: 0"))
            assertFalse("status line must never include app names", line.contains("com.example.synthetic"))
            assertFalse(line.contains("activity-test-key"))
            // Window diagnostics are counts/state only.
            val windows = database.activityDao().windowStates()
            assertEquals(124, windows.size)
            assertTrue(windows.all { it.state == "complete" })
        } finally {
            resetSeams()
            database.close()
        }
    }

    // ---- Health sync independence (activity work never touches the health path) ----

    private class FakeHc2Backend(private val events: MutableList<String>) : Hc2Backend {
        override val deviceId = "phone-1"
        override val epoch = "store-A"
        override suspend fun grantedPermissions(): Set<String> = setOf("android.permission.health.READ_NUTRITION")
        override suspend fun readRecordsBounded(
            type: String,
            start: Instant,
            end: Instant,
            onPage: suspend (List<JsonElement>) -> Unit,
        ): TypeRead {
            events.add("inboundRead:$type")
            return TypeRead.Complete(listOf(JsonParser.parseString("""{"metadata":{"id":"n-1"}}""")))
        }
        override suspend fun aggregateSteps(start: Instant, end: Instant): AggregateRead = AggregateRead.Value(0)
        override suspend fun changesToken(type: String): String? = null
        override suspend fun drainChanges(type: String, token: String): ChangesDrain =
            ChangesDrain(emptyList(), emptyList(), token, false)
    }

    private class FakeHc2Transport : Hc2Transport {
        override suspend fun sendUnit(canonicalBody: String): SendResult {
            val obj = JsonParser.parseString(canonicalBody).asJsonObject
            val state = obj.get("state").asString
            val records = obj.getAsJsonArray("records")
            val digest = when {
                obj.has("confirm") -> obj.get("confirm").asString
                state == "complete" && records != null -> CanonicalJson.windowDigest(records.map { it })
                else -> null
            }
            return SendResult.Accepted("receipt-1", state, digest, mapOf("stored" to (records?.size() ?: 0)), "capture_only")
        }
    }

    @Test
    fun failingActivityWorkerLeavesHealthSyncAndRemoteAckUntouched() = runBlocking {
        val context = freshContext()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        prefs.setActivityCollectionEnabled(true)
        prefs.setActivityApiKey("activity-test-key")
        val database = AppDatabase.testInstance(context)
        val events = mutableListOf<String>()
        val ackBodies = mutableListOf<String>()
        ActivityCollectWorker.databaseProvider = { database }
        ActivityCollectWorker.runnerFactory = { _, _, _ -> throw IllegalStateException("synthetic activity failure") }
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db,
                backendOverride = FakeHc2Backend(events),
                transportOverride = FakeHc2Transport(),
                ackSender = { _, body -> ackBodies.add(body); RemoteAck.Accepted },
            )
        }
        try {
            // Activity worker fails internally but still returns success and never crashes the app.
            val activityWorker = TestListenableWorkerBuilder<ActivityCollectWorker>(context).build()
            assertTrue(activityWorker.doWork() is ListenableWorker.Result.Success)

            // Health sync runs exactly as before: inbound read, upload and remote ack all succeed.
            val request = RemoteSyncRequest(
                id = "worker-health-independence",
                claimToken = "tok-health",
                lookback = "configured",
                types = listOf("NutritionRecord"),
            )
            val healthWorker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
                .setInputData(WorkerUtil.remoteInput(request))
                .build()
            val result = healthWorker.doWork()
            assertTrue("health sync must stay independent and succeed", result is ListenableWorker.Result.Success)
            assertEquals(1, ackBodies.size)
            assertEquals("succeeded", JsonParser.parseString(ackBodies.single()).asJsonObject.get("status").asString)
            assertEquals(1, events.count { it.startsWith("inboundRead:") })
            assertTrue("activity worker never wrote activity spool rows", database.activityDao().allBatches().isEmpty())
            assertTrue("health worker never touched activity runtime", database.activityDao().runtime() == null)
        } finally {
            resetSeams()
            database.close()
        }
    }

    @Test
    fun activityTablesAndHealthTablesNeverShareNamesOrWorkers() {
        assertFalse(WorkerUtil.ACTIVITY_PERIODIC_NAME == WorkerUtil.PERIODIC_NAME)
        assertFalse(WorkerUtil.ACTIVITY_MANUAL_NAME == WorkerUtil.PERIODIC_NAME)
    }

    /** Keeps enqueued work unfinished so the immediate one-time run can be observed. */
    private class HangingWorker(
        appContext: Context,
        params: WorkerParameters,
    ) : ListenableWorker(appContext, params) {
        override fun startWork(): ListenableFuture<Result> = SettableFuture.create()
    }

    @Test
    fun retryStalledResetsBatchesAndEnqueuesImmediateOneTimeRun() = runBlocking {
        val context = freshContext()
        val config = Configuration.Builder()
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters,
                ): ListenableWorker = HangingWorker(appContext, workerParameters)
            })
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        val database = AppDatabase.testInstance(context)
        try {
            val dao = database.activityDao()
            val stalledBody = """{"format":"device.activity/1","batch_id":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"}"""
            dao.putBatch(
                ActivitySpoolBatch(
                    batchId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    runId = "run-stalled",
                    chunkIndex = 0,
                    chunkTotal = 1,
                    bodyJson = stalledBody,
                    bodyDigest = "digest",
                    createdAt = 10,
                    attempts = 5,
                    lastError = "device_activity_disabled",
                    state = "stalled",
                    coveredEndMs = 100,
                    nextAttemptAt = nowMs + ActivityCollectRunner.STALLED_RETRY_MS,
                )
            )
            assertEquals(1, dao.stalledCount())

            // Owner action (UI "Retry Stalled Batches"): reset stalled rows AND enqueue an
            // immediate one-time run instead of waiting for the next six-hour periodic window.
            assertTrue(ActivityRecovery.retryStalled(context, database))
            assertEquals(0, dao.stalledCount())
            assertEquals(1, dao.pendingCount())
            val pending = dao.pendingBatches().single()
            assertEquals(0, pending.attempts)
            assertEquals(0L, pending.nextAttemptAt)
            assertEquals("durable body kept without data loss", stalledBody, pending.bodyJson)

            val manager = WorkManager.getInstance(context)
            val immediate = manager.getWorkInfosForUniqueWork(WorkerUtil.ACTIVITY_MANUAL_NAME).get()
                .filter { !it.state.isFinished }
            assertEquals("immediate one-time activity run is enqueued", 1, immediate.size)
            assertTrue(immediate.single().tags.contains("activity_collection_manual"))
            // The periodic job is independent and untouched by the owner retry enqueue.
            assertTrue(
                manager.getWorkInfosForUniqueWork(WorkerUtil.PERIODIC_NAME).get().all { it.state.isFinished }
            )
        } finally {
            database.close()
        }
    }
}
