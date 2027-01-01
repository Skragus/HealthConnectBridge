package com.example.watchdogbridge

import android.app.Application
import android.content.Context
import android.os.RemoteException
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
import com.example.watchdogbridge.data.export.ExportErrorClassifier
import com.example.watchdogbridge.data.export.ExportPendingItem
import com.example.watchdogbridge.data.export.ExportPendingPage
import com.example.watchdogbridge.data.export.ExportProvider
import com.example.watchdogbridge.data.export.ExportReceiptItem
import com.example.watchdogbridge.data.export.ExportRecordSpec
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

/**
 * Worker-level proof that the opt-in export pass runs in the same serialized
 * worker after inbound hc/2 sync and that export switches/failures/permission
 * refusal never fail or alter inbound sync or its remote ack.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ExportWorkerTest {
    private val syntheticNutrition = JsonParser.parseString(
        """{"metadata":{"id":"n-1","clientRecordVersion":1,"dataOrigin":{"packageName":"com.loseit"}},"startTime":"2026-12-01T12:00:00Z","endTime":"2026-12-01T12:01:00Z"}"""
    )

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
            return TypeRead.Complete(listOf(nutritionRecord()))
        }
        private fun nutritionRecord(): JsonElement = nutritionRecordValue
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
        var permission = true
        var writes = 0
        var throwOnWrite: Exception? = null
        var writeScript: suspend (ExportRecordSpec, Long) -> ExportWriteOutcome? = { _, _ -> null }
        override suspend fun hasWritePermission(): Boolean = permission
        override suspend fun write(spec: ExportRecordSpec, version: Long): ExportWriteOutcome {
            writes++
            events.add("exportWrite:${spec.clientRecordId}")
            throwOnWrite?.let { error ->
                if (error is CancellationException) throw error
                return ExportErrorClassifier.writeFailure(error)
            }
            writeScript(spec, version)?.let { return it }
            return ExportWriteOutcome.Written("hc-written-1")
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

    private class ThrowingExportTransport(private val events: MutableList<String>) : ExportTransport {
        override suspend fun fetchPending(cursor: String?, limit: Int): PendingFetch {
            events.add("exportFetch")
            throw RuntimeException("synthetic export failure")
        }
        override suspend fun sendReceipts(items: List<ExportReceiptItem>): ReceiptSendResult =
            ReceiptSendResult.Accepted
    }

    private class FakeComparisonProvider(private val events: MutableList<String>) : ComparisonProvider {
        var permission = true
        var records: List<OwnNutritionRecord> = emptyList()
        var complete = true
        var reads = 0
        override suspend fun hasReadPermission(): Boolean = permission
        override suspend fun readOwnNutrition(start: Instant, end: Instant): OwnNutritionRead {
            reads++
            events.add("comparisonRead")
            return OwnNutritionRead(records, complete)
        }
    }

    private class FakeComparisonTransport(private val events: MutableList<String>) : ComparisonTransport {
        var calls = 0
        override suspend fun sendComparison(body: String): ComparisonSendResult {
            calls++
            events.add("comparisonSend")
            return ComparisonSendResult.Accepted
        }
    }

    private fun useFakeComparison(events: MutableList<String>): Pair<FakeComparisonProvider, FakeComparisonTransport> {
        val provider = FakeComparisonProvider(events)
        val transport = FakeComparisonTransport(events)
        HealthConnectDailyWorker.comparisonRunnerFactory = { _, _, db ->
            NutritionComparisonRunner(transport, provider, RoomComparisonStore(db))
        }
        return provider to transport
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
            addProperty("name", "Synthetic Oat Bowl")
            addProperty("start", "2026-10-05T12:00:00+00:00")
            addProperty("end", "2026-10-05T12:01:00+00:00")
            addProperty("zone_offset", "+00:00")
            addProperty("meal_type", "lunch")
            addProperty("calories_kcal", 650.0)
            addProperty("recording_method", "manual_entry")
        }.toString(),
    )

    private fun syntheticJsonContainsFoodName(): String = "Synthetic Oat Bowl"

    private fun request(): RemoteSyncRequest = RemoteSyncRequest(
        id = "worker-export-request",
        claimToken = "tok-export",
        lookback = "configured",
        startDate = null,
        endDate = null,
        types = listOf("NutritionRecord"),
    )

    @Test
    fun exportOffByDefaultMakesNoExportCallsAndInboundAckSucceeds() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        val database = AppDatabase.testInstance(context)
        val events = mutableListOf<String>()
        var factoryCalls = 0
        val exportTransport = FakeExportTransport(events, PendingFetch.Ok(ExportPendingPage(listOf(exportItem("e1")), null, false)))
        val exportProvider = FakeExportProvider(events)
        val ackBodies = mutableListOf<String>()
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db,
                backendOverride = FakeBackend(events),
                transportOverride = FakeInboundTransport(),
                ackSender = { _, body -> ackBodies.add(body); RemoteAck.Accepted },
            )
        }
        HealthConnectDailyWorker.exportRunnerFactory = { ctx, p, db ->
            factoryCalls++
            NutritionExportRunner(RoomExportStore(db), exportTransport, exportProvider)
        }
        try {
            assertFalse("export switch must default OFF", prefs.isExportEnabled())
            assertEquals("Export to Health Connect: off", prefs.exportStatusLine())
            val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
                .setInputData(WorkerUtil.remoteInput(request()))
                .build()
            val result = worker.doWork()
            assertTrue(result is ListenableWorker.Result.Success)
            assertEquals(1, ackBodies.size)
            assertEquals("succeeded", JsonParser.parseString(ackBodies.single()).asJsonObject.get("status").asString)
            assertEquals("export factory must not even be built when OFF", 0, factoryCalls)
            assertEquals(0, exportTransport.fetchCalls)
            assertEquals(0, exportProvider.writes)
            assertTrue(events.none { it.startsWith("export") })
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun exportFailureNeverFailsInboundSyncOrRemoteAck() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        prefs.setExportEnabled(true)
        val database = AppDatabase.testInstance(context)
        val events = mutableListOf<String>()
        val exportProvider = FakeExportProvider(events)
        val ackBodies = mutableListOf<String>()
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db,
                backendOverride = FakeBackend(events),
                transportOverride = FakeInboundTransport(),
                ackSender = { _, body -> ackBodies.add(body); RemoteAck.Accepted },
            )
        }
        HealthConnectDailyWorker.exportRunnerFactory = { ctx, p, db ->
            NutritionExportRunner(
                RoomExportStore(db),
                ThrowingExportTransport(events),
                exportProvider,
            )
        }
        useFakeComparison(events)
        try {
            val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
                .setInputData(WorkerUtil.remoteInput(request()))
                .build()
            val result = worker.doWork()
            assertTrue("export exception must not fail the worker", result is ListenableWorker.Result.Success)
            assertEquals("remote ack must still be sent", 1, ackBodies.size)
            val body = JsonParser.parseString(ackBodies.single()).asJsonObject
            assertEquals("tok-export", body.get("claim_token").asString)
            assertEquals("succeeded", body.get("status").asString)
            assertEquals(1, events.count { it.startsWith("inboundRead:") })
            assertTrue(events.indexOf("inboundRead:NutritionRecord") < events.indexOf("exportFetch"))
            assertTrue(database.hc2Dao().allAcks().isEmpty())
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun refusedWriteNutritionPermissionLeavesInboundSyncAndAckWorking() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        prefs.setExportEnabled(true)
        val database = AppDatabase.testInstance(context)
        val events = mutableListOf<String>()
        val exportTransport = FakeExportTransport(events, PendingFetch.Ok(ExportPendingPage(listOf(exportItem("e1")), null, false)))
        val exportProvider = FakeExportProvider(events).apply { permission = false }
        val ackBodies = mutableListOf<String>()
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db,
                backendOverride = FakeBackend(events),
                transportOverride = FakeInboundTransport(),
                ackSender = { _, body -> ackBodies.add(body); RemoteAck.Accepted },
            )
        }
        HealthConnectDailyWorker.exportRunnerFactory = { ctx, p, db ->
            NutritionExportRunner(RoomExportStore(db), exportTransport, exportProvider)
        }
        useFakeComparison(events)
        try {
            val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
                .setInputData(WorkerUtil.remoteInput(request()))
                .build()
            val result = worker.doWork()
            assertTrue(result is ListenableWorker.Result.Success)
            assertEquals(1, ackBodies.size)
            assertEquals("succeeded", JsonParser.parseString(ackBodies.single()).asJsonObject.get("status").asString)
            assertEquals(0, exportTransport.fetchCalls)
            assertEquals(0, exportProvider.writes)
            assertEquals("permission_missing", prefs.getExportLastStatus())
            assertEquals("missing", prefs.getExportPermission())
            val line = prefs.exportStatusLine()
            assertTrue(line.contains("permission: missing"))
            assertTrue(line.contains("waiting: 0"))
            assertTrue(line.contains("failed: 0"))
            assertFalse("status line must never contain food names", line.contains(syntheticJsonContainsFoodName()))
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun exportRunsAfterInboundWritesAndReceiptsAndStatusHasNoFoodNames() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = PreferencesRepository(context)
        prefs.setV2ApiKey("hc2-test-key")
        prefs.setExportEnabled(true)
        val database = AppDatabase.testInstance(context)
        val events = mutableListOf<String>()
        val exportTransport = FakeExportTransport(events, PendingFetch.Ok(ExportPendingPage(listOf(exportItem("e1")), null, false)))
        val exportProvider = FakeExportProvider(events)
        val ackBodies = mutableListOf<String>()
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, p, db ->
            Hc2SyncRunner(
                ctx, p, db,
                backendOverride = FakeBackend(events),
                transportOverride = FakeInboundTransport(),
                ackSender = { _, body -> ackBodies.add(body); RemoteAck.Accepted },
            )
        }
        HealthConnectDailyWorker.exportRunnerFactory = { ctx, p, db ->
            NutritionExportRunner(RoomExportStore(db), exportTransport, exportProvider)
        }
        useFakeComparison(events)
        try {
            val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context)
                .setInputData(WorkerUtil.remoteInput(request()))
                .build()
            val result = worker.doWork()
            assertTrue(result is ListenableWorker.Result.Success)
            assertEquals(1, ackBodies.size)
            assertEquals("succeeded", JsonParser.parseString(ackBodies.single()).asJsonObject.get("status").asString)
            assertTrue(
                "export pass must run after inbound sync",
                events.indexOf("inboundRead:NutritionRecord") < events.indexOf("exportFetch"),
            )
            assertEquals(1, exportProvider.writes)
            assertEquals(1, exportTransport.receiptCalls.size)
            assertEquals("written", exportTransport.receiptCalls.single().single().state)
            assertTrue(database.exportDao().queuedRows(100).isEmpty())
            assertEquals(
                "contextkernel:e1",
                database.exportDao().writtenRecordForClient("contextkernel:e1")?.clientRecordId,
            )
            assertEquals("ok", prefs.getExportLastStatus())
            assertEquals(0, prefs.getExportWaiting())
            assertEquals(0, prefs.getExportFailed())
            assertEquals("granted", prefs.getExportPermission())
            assertTrue(prefs.getExportLastAttempt() > 0)
            val line = prefs.exportStatusLine()
            assertFalse("status line must never contain food names", line.contains(syntheticJsonContainsFoodName()))
            assertTrue(line.contains("ok"))
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }

    @Test
    fun remoteAndIllegalStateProviderFailuresStayRetryInRoomWithoutRejectedReceipt() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val database = AppDatabase.testInstance(context)
        try {
            val events = mutableListOf<String>()
            val transport = FakeExportTransport(
                events,
                PendingFetch.Ok(ExportPendingPage(listOf(exportItem("e1")), null, false)),
            )
            val provider = FakeExportProvider(events)
            val runner = NutritionExportRunner(
                RoomExportStore(database), transport, provider, now = { 1_000L }, maxAttempts = 3,
            )
            val dao = database.exportDao()

            provider.throwOnWrite = RemoteException("synthetic remote provider failure")
            val remoteStatus = runner.run()
            assertEquals("ok", remoteStatus.status)
            assertEquals("retry", transport.receiptCalls.last().single().state)
            var row = dao.queueRow("contextkernel:e1")
            assertTrue("row must stay queued/pending after RemoteException", row != null)
            assertEquals("retry", row!!.state)
            assertEquals(1, row.attempts)
            assertFalse(row.receiptPending)
            assertTrue(dao.writtenRecordForClient("contextkernel:e1") == null)
            assertTrue(transport.receiptCalls.flatten().none { it.state == "rejected" })

            provider.throwOnWrite = IllegalStateException("Data sync is in progress")
            val busyStatus = runner.run()
            assertEquals("ok", busyStatus.status)
            assertEquals("retry", transport.receiptCalls.last().single().state)
            assertEquals("provider_transient:IllegalStateException", transport.receiptCalls.last().single().error)
            row = dao.queueRow("contextkernel:e1")
            assertTrue(row != null)
            assertEquals("retry", row!!.state)
            assertEquals(2, row.attempts)
            assertTrue("no rejected receipt for transient provider errors", transport.receiptCalls.flatten().none { it.state == "rejected" })
        } finally {
            database.close()
        }
    }

    @Test
    fun roomBackedExportResumesAfterCrashRateLimitAndTransientRetryThenWrites() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val database = AppDatabase.testInstance(context)
        try {
            val events = mutableListOf<String>()
            val transport = FakeExportTransport(
                events,
                PendingFetch.Ok(ExportPendingPage(listOf(exportItem("e1")), null, false)),
            )
            val provider = FakeExportProvider(events)
            val store = RoomExportStore(database)
            val runner = NutritionExportRunner(store, transport, provider, now = { 1_000L }, maxAttempts = 3)
            val dao = database.exportDao()

            // Run 1: crash after Room persist before the Health Connect write.
            provider.throwOnWrite = CancellationException("crash before write")
            var cancelled = false
            try {
                runner.run()
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            var row = dao.queueRow("contextkernel:e1")
            assertTrue("pending item persisted in real Room before crash", row != null)
            assertEquals("queued", row!!.state)
            assertEquals(0, row.attempts)
            assertTrue(dao.rowsForReceipt(100).isEmpty())

            // Run 2: transient provider failure -> retry receipt, row retained in Room.
            provider.throwOnWrite = IllegalStateException("Data sync is in progress")
            assertEquals("ok", runner.run().status)
            row = dao.queueRow("contextkernel:e1")
            assertTrue(row != null)
            assertEquals("retry", row!!.state)
            assertEquals(1, row.attempts)
            assertFalse(row.receiptPending)
            assertEquals("retry", transport.receiptCalls.last().single().state)
            assertEquals(1, dao.waitingCount())
            assertEquals(1, dao.failedCount())

            // Runs 3..5: provider rate limits stop the pass and never consume attempts.
            provider.throwOnWrite = null
            provider.writeScript = { _, _ -> ExportWriteOutcome.RateLimited("provider_rate_limited") }
            repeat(3) {
                val status = runner.run()
                assertEquals("rate_limited", status.status)
                row = dao.queueRow("contextkernel:e1")
                assertTrue(row != null)
                assertEquals("rate_limit must not keep attempts growing", 1, row!!.attempts)
                assertEquals(1, transport.receiptCalls.size) // no receipt on stopped rate-limit pass
            }
            assertTrue(transport.receiptCalls.flatten().none { it.state == "rejected" })

            // Run 6: rate limit cleared -> written outcome, receipt, real Room cleanup + exported index.
            provider.writeScript = { _, _ -> null }
            val done = runner.run()
            assertEquals("ok", done.status)
            assertTrue("written receipt accepted removes the Room queue row", dao.queueRow("contextkernel:e1") == null)
            val exported = dao.writtenRecordForClient("contextkernel:e1")
            assertEquals("hc-written-1", exported?.hcRecordId)
            assertEquals(1L, exported?.version)
            assertEquals(setOf("hc-written-1"), store.ownedRecordIds(listOf("hc-written-1", "other")))
            assertEquals(0, dao.waitingCount())
            assertEquals(0, dao.failedCount())
            val receipts = transport.receiptCalls.flatten()
            assertEquals(listOf("retry", "written"), receipts.map { it.state })
            assertTrue(receipts.none { it.state == "rejected" })
        } finally {
            database.close()
        }
    }
}
