package com.example.watchdogbridge

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.comparison.ComparisonProvider
import com.example.watchdogbridge.data.comparison.ComparisonSendResult
import com.example.watchdogbridge.data.comparison.ComparisonTransport
import com.example.watchdogbridge.data.comparison.NutritionComparisonRunner
import com.example.watchdogbridge.data.comparison.OwnNutritionRead
import com.example.watchdogbridge.data.comparison.OwnNutritionRecord
import com.example.watchdogbridge.data.comparison.RoomComparisonStore
import com.example.watchdogbridge.data.export.ExportDeleteOutcome
import com.example.watchdogbridge.data.export.ExportPendingItem
import com.example.watchdogbridge.data.export.ExportPendingPage
import com.example.watchdogbridge.data.export.ExportProvider
import com.example.watchdogbridge.data.export.ExportRecordSpec
import com.example.watchdogbridge.data.export.ExportReceiptItem
import com.example.watchdogbridge.data.export.ExportTransport
import com.example.watchdogbridge.data.export.ExportWriteOutcome
import com.example.watchdogbridge.data.export.NutritionExportRunner
import com.example.watchdogbridge.data.export.PendingFetch
import com.example.watchdogbridge.data.export.ReceiptSendResult
import com.example.watchdogbridge.data.export.RoomExportStore
import com.example.watchdogbridge.data.hc2.AggregateRead
import com.example.watchdogbridge.data.hc2.CanonicalJson
import com.example.watchdogbridge.data.hc2.ChangesDrain
import com.example.watchdogbridge.data.hc2.Hc2Backend
import com.example.watchdogbridge.data.hc2.Hc2SyncRunner
import com.example.watchdogbridge.data.hc2.Hc2Transport
import com.example.watchdogbridge.data.hc2.SendResult
import com.example.watchdogbridge.data.hc2.TypeRead
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.network.RemoteAck
import com.example.watchdogbridge.network.RemoteSyncRequest
import com.example.watchdogbridge.worker.HealthConnectDailyWorker
import com.example.watchdogbridge.worker.WorkerUtil
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Instant

/**
 * Worker-level proof for the weekly readback comparison: runs in the same serialized
 * worker after inbound sync and the export pass, is gated to once per 7 days, is
 * disabled while export is off, and its failures/permission refusal/network errors
 * never alter inbound sync, its remote ack or the export pass.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ComparisonWorkerTest {
    private val foodName = "Synthetic Oat Bowl"

    private class FakeBackend(private val events: MutableList<String>) : Hc2Backend {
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
            return TypeRead.Complete(listOf(nutritionRecordValue))
        }
        override suspend fun aggregateSteps(start: Instant, end: Instant): AggregateRead = AggregateRead.Value(0)
        override suspend fun changesToken(type: String): String? = null
        override suspend fun drainChanges(type: String, token: String): ChangesDrain =
            ChangesDrain(emptyList(), emptyList(), token, false)

        companion object {
            val nutritionRecordValue: JsonElement = JsonParser.parseString(
                """{"metadata":{"id":"n-1","clientRecordVersion":1,"dataOrigin":{"packageName":"com.loseit"}},"startTime":"2026-12-01T12:00:00Z","endTime":"2026-12-01T12:01:00Z"}"""
            )
        }
    }

    private class FakeInboundTransport : Hc2Transport {
        override suspend fun sendUnit(canonicalBody: String): SendResult {
            val obj = JsonParser.parseString(canonicalBody).asJsonObject
            val state = obj.get("state").asString
            val records = obj.getAsJsonArray("records")
            val digest = when {
                obj.has("confirm") -> obj.get("confirm").asString
                state == "complete" && records != null -> CanonicalJson.windowDigest(records.map { it })
                else -> null
            }
            return SendResult.Accepted(
                receipt = "inbound-receipt-1",
                state = state,
                digest = digest,
                counts = mapOf("stored" to (records?.size() ?: 0), "unchanged" to 0),
                projection = "capture_only",
            )
        }
    }

    private class FakeExportProvider(private val events: MutableList<String>) : ExportProvider {
        var writes = 0
        override suspend fun hasWritePermission(): Boolean = true
        override suspend fun write(spec: ExportRecordSpec, version: Long): ExportWriteOutcome {
            writes++
            events.add("exportWrite:${spec.clientRecordId}")
            return ExportWriteOutcome.Written("hc-written-${writes}")
        }
        override suspend fun delete(clientRecordId: String): ExportDeleteOutcome = ExportDeleteOutcome.Deleted
    }

    private class FakeExportTransport(
        private val events: MutableList<String>,
        var page: PendingFetch,
    ) : ExportTransport {
        var fetchCalls = 0
        val receiptCalls = mutableListOf<List<ExportReceiptItem>>()
        override suspend fun fetchPending(cursor: String?, limit: Int): PendingFetch {
            fetchCalls++
            events.add("exportFetch")
            return page
        }
        override suspend fun sendReceipts(items: List<ExportReceiptItem>): ReceiptSendResult {
            receiptCalls.add(items)
            events.add("exportReceipt:${items.joinToString(",") { it.state }}")
            return ReceiptSendResult.Accepted
        }
    }

    private class FakeComparisonProvider(private val events: MutableList<String>) : ComparisonProvider {
        var permission = true
        var result: OwnNutritionRead = OwnNutritionRead(emptyList(), complete = true)
        var throwOnRead: Exception? = null
        var reads = 0
        override suspend fun hasReadPermission(): Boolean = permission
        override suspend fun readOwnNutrition(start: Instant, end: Instant): OwnNutritionRead {
            reads++
            events.add("comparisonRead")
            throwOnRead?.let { throw it }
            return result
        }
    }

    private class FakeComparisonTransport(private val events: MutableList<String>) : ComparisonTransport {
        val bodies = mutableListOf<String>()
        var throwOnSend: Exception? = null
        override suspend fun sendComparison(body: String): ComparisonSendResult {
            events.add("comparisonSend")
            bodies.add(body)
            throwOnSend?.let { throw it }
            return ComparisonSendResult.Accepted
        }
    }

    private fun resetWorkerSeams() {
        HealthConnectDailyWorker.databaseProvider = { AppDatabase.getDatabase(it) }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, prefs, db -> Hc2SyncRunner(ctx, prefs, db) }
        HealthConnectDailyWorker.exportRunnerFactory = { ctx, prefs, db ->
            NutritionExportRunner.defaultRunner(ctx, prefs, db)
        }
        HealthConnectDailyWorker.comparisonRunnerFactory = { ctx, prefs, db ->
            NutritionComparisonRunner.defaultRunner(ctx, prefs, db)
        }
    }

    private fun exportItem(entry: String): ExportPendingItem = ExportPendingItem(
        entryId = entry,
        clientRecordId = "contextkernel:$entry",
        wanted = "present",
        version = 1,
        contentHash = "hash-1",
        hcRecordId = null,
        confirmedVersion = null,
        recordJson = JsonObject().apply {
            addProperty("client_record_id", "contextkernel:$entry")
            addProperty("name", foodName)
            addProperty("start", "2026-10-05T12:00:00+00:00")
            addProperty("end", "2026-10-05T12:01:00+00:00")
            addProperty("zone_offset", "+00:00")
            addProperty("meal_type", "lunch")
            addProperty("calories_kcal", 650.0)
            addProperty("recording_method", "manual_entry")
        }.toString(),
    )

    private fun request(): RemoteSyncRequest = RemoteSyncRequest(
        id = "worker-comparison-request",
        claimToken = "tok-comparison",
        lookback = "configured",
        startDate = null,
        endDate = null,
        types = listOf("NutritionRecord"),
    )

    private fun ownRecord(): OwnNutritionRecord = OwnNutritionRecord(
        clientRecordId = "contextkernel:00000000-0000-4000-8000-000000000001",
        hcRecordId = "hc-own-1",
        version = 2,
        caloriesKcal = 650.0,
        startTime = Instant.now(),
    )

    private fun setup(
        context: Application,
        events: MutableList<String>,
        database: AppDatabase,
        exportPage: PendingFetch,
        prefsInit: (PreferencesRepository) -> Unit,
    ): Triple<FakeExportProvider, FakeComparisonProvider, FakeComparisonTransport> {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        prefsInit(prefs)
        val exportProvider = FakeExportProvider(events)
        val exportTransport = FakeExportTransport(events, exportPage)
        val comparisonProvider = FakeComparisonProvider(events).apply {
            result = OwnNutritionRead(listOf(ownRecord()), complete = true)
        }
        val comparisonTransport = FakeComparisonTransport(events)
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db,
                backendOverride = FakeBackend(events),
                transportOverride = FakeInboundTransport(),
                ackSender = { _, body -> ackBodies.add(body); RemoteAck.Accepted },
            )
        }
        HealthConnectDailyWorker.exportRunnerFactory = { _, _, db ->
            NutritionExportRunner(RoomExportStore(db), exportTransport, exportProvider)
        }
        HealthConnectDailyWorker.comparisonRunnerFactory = { _, _, db ->
            NutritionComparisonRunner(comparisonTransport, comparisonProvider, RoomComparisonStore(db))
        }
        return Triple(exportProvider, comparisonProvider, comparisonTransport)
    }

    private val ackBodies = mutableListOf<String>()

    private suspend fun runWorker(context: Application): ListenableWorker.Result {
        val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
            .setInputData(WorkerUtil.remoteInput(request()))
            .build()
        return worker.doWork()
    }

    @Test
    fun weeklyComparisonRunsAfterInboundAndExportOnceThenSkipsWithinSevenDays() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        ackBodies.clear()
        val events = mutableListOf<String>()
        val database = AppDatabase.testInstance(context)
        try {
            val (_, comparisonProvider, comparisonTransport) = setup(
                context, events, database,
                PendingFetch.Ok(ExportPendingPage(emptyList(), null, false)),
            ) { prefs -> prefs.setExportEnabled(true) }
            val prefs = PreferencesRepository(context)

            val first = runWorker(context)
            assertTrue(first is ListenableWorker.Result.Success)
            assertEquals(1, ackBodies.size)
            assertEquals("succeeded", JsonParser.parseString(ackBodies.single()).asJsonObject.get("status").asString)
            assertTrue(
                "comparison must run after inbound sync and the export pass",
                events.indexOf("inboundRead:NutritionRecord") < events.indexOf("exportFetch") &&
                    events.indexOf("exportFetch") < events.indexOf("comparisonRead") &&
                    events.indexOf("comparisonRead") < events.indexOf("comparisonSend"),
            )
            assertEquals(1, comparisonProvider.reads)
            assertEquals(1, comparisonTransport.bodies.size)
            assertTrue(prefs.getComparisonLastAt() > 0)
            assertEquals("ok", prefs.getComparisonLastStatus())
            assertTrue(prefs.getComparisonLastComplete())
            assertEquals("granted", prefs.getComparisonReadPermission())
            val line = prefs.comparisonStatusLine()
            assertTrue(line.contains("last comparison:"))
            assertTrue(line.contains("complete"))
            assertTrue(line.contains("read permission: granted"))
            assertFalse(line.contains(foodName))
            assertFalse(prefs.exportStatusLine().contains(foodName))

            // A run within 7 days makes no provider read and no network call.
            val lastAt = prefs.getComparisonLastAt()
            val second = runWorker(context)
            assertTrue(second is ListenableWorker.Result.Success)
            assertEquals(2, ackBodies.size)
            assertEquals("not due: no provider read", 1, comparisonProvider.reads)
            assertEquals("not due: no comparison network call", 1, comparisonTransport.bodies.size)
            assertEquals(lastAt, prefs.getComparisonLastAt())

            // Due again after 7 days.
            prefs.setComparisonLastAt(System.currentTimeMillis() - 8L * 24 * 60 * 60 * 1000)
            val third = runWorker(context)
            assertTrue(third is ListenableWorker.Result.Success)
            assertEquals(2, comparisonProvider.reads)
            assertEquals(2, comparisonTransport.bodies.size)
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun comparisonOffWhenExportDisabledMakesNoProviderReadOrNetwork() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        ackBodies.clear()
        val events = mutableListOf<String>()
        val database = AppDatabase.testInstance(context)
        try {
            val (_, comparisonProvider, comparisonTransport) = setup(
                context, events, database,
                PendingFetch.Ok(ExportPendingPage(emptyList(), null, false)),
            ) { /* export switch stays OFF */ }
            var factoryCalls = 0
            HealthConnectDailyWorker.comparisonRunnerFactory = { _, _, db ->
                factoryCalls++
                NutritionComparisonRunner(comparisonTransport, comparisonProvider, RoomComparisonStore(db))
            }
            assertFalse(PreferencesRepository(context).isExportEnabled())
            val result = runWorker(context)
            assertTrue(result is ListenableWorker.Result.Success)
            assertEquals(1, ackBodies.size)
            assertEquals("off: comparison factory must not even be built", 0, factoryCalls)
            assertEquals(0, comparisonProvider.reads)
            assertEquals(0, comparisonTransport.bodies.size)
            assertTrue(events.none { it.startsWith("comparison") })
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun comparisonPermissionReadAndNetworkFailuresNeverAlterInboundOrExport() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        ackBodies.clear()
        val events = mutableListOf<String>()
        val database = AppDatabase.testInstance(context)
        try {
            val (exportProvider, comparisonProvider, comparisonTransport) = setup(
                context, events, database,
                PendingFetch.Ok(ExportPendingPage(listOf(exportItem("e1")), null, false)),
            ) { prefs -> prefs.setExportEnabled(true) }
            val prefs = PreferencesRepository(context)

            // Scenario A: READ_NUTRITION missing -> incomplete comparison, export and inbound untouched.
            comparisonProvider.permission = false
            val first = runWorker(context)
            assertTrue(first is ListenableWorker.Result.Success)
            assertEquals("succeeded", JsonParser.parseString(ackBodies.last()).asJsonObject.get("status").asString)
            assertEquals(1, exportProvider.writes)
            assertEquals("written", events.last { it.startsWith("exportReceipt:") }.removePrefix("exportReceipt:"))
            assertEquals("ok", prefs.getExportLastStatus())
            assertTrue(prefs.getExportLastSuccess() > 0)
            assertEquals("permission_missing", prefs.getComparisonLastStatus())
            assertFalse(prefs.getComparisonLastComplete())
            assertEquals("missing", prefs.getComparisonReadPermission())
            assertEquals("permission missing: no provider read", 0, comparisonProvider.reads)
            assertEquals(1, comparisonTransport.bodies.size)
            assertFalse(JsonParser.parseString(comparisonTransport.bodies.single()).asJsonObject.get("complete").asBoolean)
            assertFalse(prefs.comparisonStatusLine().contains(foodName))
            assertTrue("failed/incomplete attempt is stamped for the weekly gate", prefs.getComparisonLastAt() > 0)
            val repeated = runWorker(context)
            assertTrue(repeated is ListenableWorker.Result.Success)
            assertEquals("a stamped weekly comparison makes no tight retry", 1, comparisonTransport.bodies.size)
            assertEquals(0, comparisonProvider.reads)

            // Scenario B: provider throws mid-read -> incomplete, status read_failed, no failure to worker.
            prefs.setComparisonLastAt(0L)
            comparisonProvider.permission = true
            comparisonProvider.throwOnRead = IOException("Synthetic Oat Bowl provider failure")
            val second = runWorker(context)
            assertTrue(second is ListenableWorker.Result.Success)
            assertEquals("succeeded", JsonParser.parseString(ackBodies.last()).asJsonObject.get("status").asString)
            assertEquals("written", events.last { it.startsWith("exportReceipt:") }.removePrefix("exportReceipt:"))
            assertEquals("ok", prefs.getExportLastStatus())
            assertEquals("read_failed", prefs.getComparisonLastStatus())
            assertFalse(prefs.getComparisonLastComplete())
            assertEquals("granted", prefs.getComparisonReadPermission())
            assertEquals(2, comparisonTransport.bodies.size)
            assertFalse(JsonParser.parseString(comparisonTransport.bodies.last()).asJsonObject.get("complete").asBoolean)
            assertFalse(prefs.comparisonStatusLine().contains(foodName))

            // Scenario C: comparison report network error -> retry recorded; export still ok.
            prefs.setComparisonLastAt(0L)
            comparisonProvider.throwOnRead = null
            comparisonTransport.throwOnSend = IOException("Synthetic Oat Bowl network failure")
            val third = runWorker(context)
            assertTrue(third is ListenableWorker.Result.Success)
            assertEquals("succeeded", JsonParser.parseString(ackBodies.last()).asJsonObject.get("status").asString)
            assertEquals("written", events.last { it.startsWith("exportReceipt:") }.removePrefix("exportReceipt:"))
            assertEquals("ok", prefs.getExportLastStatus())
            assertEquals("retry", prefs.getComparisonLastStatus())
            assertTrue(prefs.getComparisonLastComplete())
            assertEquals(3, comparisonTransport.bodies.size)
            assertFalse(prefs.comparisonStatusLine().contains(foodName))
            assertFalse(prefs.exportStatusLine().contains(foodName))
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun settingsStatusShowsLastExportWaitingFailedPermissionsAndComparisonWithoutFoodNames() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = PreferencesRepository(context)
        assertFalse(prefs.isExportEnabled())
        assertEquals("Export to Health Connect: off", prefs.exportStatusLine())

        prefs.setExportEnabled(true)
        prefs.setExportStatus(1_700_000_000_000L, "ok", waiting = 2, failed = 1, permission = "granted")
        prefs.setExportSuccess(1_700_000_100_000L)
        prefs.setComparisonStatus(1_700_000_200_000L, "incomplete", complete = false, readPermission = "missing")
        val exportLine = prefs.exportStatusLine()
        assertTrue(exportLine.contains("last export: " + Instant.ofEpochMilli(1_700_000_100_000L)))
        assertTrue(exportLine.contains("waiting: 2"))
        assertTrue(exportLine.contains("failed: 1"))
        assertTrue(exportLine.contains("write permission: granted"))
        assertTrue(exportLine.contains("read permission: missing"))
        val comparisonLine = prefs.comparisonStatusLine()
        assertTrue(comparisonLine.contains("last comparison: " + Instant.ofEpochMilli(1_700_000_200_000L)))
        assertTrue(comparisonLine.contains("incomplete"))
        assertTrue(comparisonLine.contains("read permission: missing"))
        assertFalse(exportLine.contains(foodName))
        assertFalse(comparisonLine.contains(foodName))
    }
}
