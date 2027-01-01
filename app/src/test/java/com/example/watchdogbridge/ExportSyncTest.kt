package com.example.watchdogbridge

import androidx.health.connect.client.records.MealType
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.metadata.Metadata
import com.example.watchdogbridge.data.export.ExportDeleteOutcome
import com.example.watchdogbridge.data.export.ExportErrorClassifier
import com.example.watchdogbridge.data.export.ExportPendingItem
import com.example.watchdogbridge.data.export.ExportPendingPage
import com.example.watchdogbridge.data.export.ExportProvider
import com.example.watchdogbridge.data.export.ExportReceiptItem
import com.example.watchdogbridge.data.export.ExportRecordMapper
import com.example.watchdogbridge.data.export.ExportRecordParser
import com.example.watchdogbridge.data.export.ExportRecordSpec
import com.example.watchdogbridge.data.export.ExportStore
import com.example.watchdogbridge.data.export.ExportTransport
import com.example.watchdogbridge.data.export.ExportWriteOutcome
import com.example.watchdogbridge.data.export.HttpExportTransport
import com.example.watchdogbridge.data.export.NutritionExportRunner
import com.example.watchdogbridge.data.export.PendingFetch
import com.example.watchdogbridge.data.export.ReceiptSendResult
import com.example.watchdogbridge.data.hc2.HealthConnectHc2Backend
import com.example.watchdogbridge.data.local.Hc2ExportQueueRow
import com.example.watchdogbridge.data.local.Hc2ExportedRecord
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset

/**
 * Export state machine tests with a fake provider, fake HTTP transport and an
 * in-memory queue store: off by default, persist-before-write, crash resume,
 * exact mapping, unknown macros omitted, replace/delete, receipts and bounds.
 */
class ExportSyncTest {
    private val prefix = "contextkernel:"

    private class MemoryStore(private val events: MutableList<String>) : ExportStore {
        val queue = linkedMapOf<String, Hc2ExportQueueRow>()
        val exported = linkedMapOf<String, Hc2ExportedRecord>()
        var calls = 0
        var failSaveOutcomeOnce = false

        override suspend fun persistFetched(items: List<ExportPendingItem>, now: Long) {
            calls++
            for (item in items) {
                events.add("persist:${item.clientRecordId}")
                val existing = queue[item.clientRecordId]
                val merged = merge(existing, item, now) ?: continue
                queue[item.clientRecordId] = merged
            }
        }

        private fun merge(existing: Hc2ExportQueueRow?, item: ExportPendingItem, now: Long): Hc2ExportQueueRow? {
            if (existing != null) {
                if (existing.version > item.version) return null
                if (existing.version == item.version) {
                    return when (existing.state) {
                        "written", "deleted", "rejected" -> null
                        else -> existing.copy(
                            entryId = item.entryId,
                            wanted = item.wanted,
                            contentHash = item.contentHash,
                            hcRecordId = item.hcRecordId ?: existing.hcRecordId,
                            recordJson = item.recordJson,
                            updatedAt = now,
                        )
                    }
                }
            }
            return Hc2ExportQueueRow(
                clientRecordId = item.clientRecordId,
                entryId = item.entryId,
                wanted = item.wanted,
                version = item.version,
                contentHash = item.contentHash,
                hcRecordId = item.hcRecordId,
                recordJson = item.recordJson,
                state = "queued",
                lastError = null,
                attempts = 0,
                receiptPending = false,
                fetchedAt = now,
                updatedAt = now,
            )
        }

        override suspend fun resetRetryToQueued(now: Long) {
            calls++
            for ((id, row) in queue.entries.toList()) {
                if (row.state == "retry") queue[id] = row.copy(state = "queued", updatedAt = now)
            }
        }

        override suspend fun queuedRows(limit: Int): List<Hc2ExportQueueRow> {
            calls++
            return queue.values.filter { it.state == "queued" }
                .sortedWith(compareBy({ it.fetchedAt }, { it.clientRecordId }))
                .take(limit)
        }

        override suspend fun saveOutcome(row: Hc2ExportQueueRow, writtenRecord: Hc2ExportedRecord?) {
            calls++
            events.add("outcome:${row.clientRecordId}:${row.state}")
            if (failSaveOutcomeOnce) {
                failSaveOutcomeOnce = false
                throw IOException("simulated crash between Health Connect write and outcome persist")
            }
            queue[row.clientRecordId] = row
            if (writtenRecord != null) exported[writtenRecord.hcRecordId] = writtenRecord
        }

        override suspend fun writtenRecordForClient(clientRecordId: String): Hc2ExportedRecord? {
            calls++
            return exported.values.filter { it.clientRecordId == clientRecordId }
                .sortedWith(compareByDescending<Hc2ExportedRecord> { it.version }.thenByDescending { it.writtenAt })
                .firstOrNull()
        }

        override suspend fun ownedRecordIds(ids: List<String>): Set<String> {
            calls++
            return ids.filter { exported.containsKey(it) }.toSet()
        }

        override suspend fun rowsForReceipt(limit: Int): List<Hc2ExportQueueRow> {
            calls++
            return queue.values.filter { it.receiptPending }
                .sortedWith(compareBy({ it.fetchedAt }, { it.clientRecordId }))
                .take(limit)
        }

        override suspend fun markReceiptAccepted(deleteIds: List<String>, keepIds: List<String>, now: Long) {
            calls++
            events.add("receiptAccepted:${deleteIds.size}:${keepIds.size}")
            deleteIds.forEach { queue.remove(it) }
            keepIds.forEach { id -> queue[id]?.let { queue[id] = it.copy(receiptPending = false, updatedAt = now) } }
        }

        override suspend fun counts(): Pair<Int, Int> {
            calls++
            val waiting = queue.values.count { it.state == "queued" || it.state == "retry" }
            val failed = queue.values.count { it.state == "rejected" || it.state == "retry" }
            return waiting to failed
        }
    }

    private class FakeTransport(private val events: MutableList<String>) : ExportTransport {
        var fetchScript: suspend (String?, Int) -> PendingFetch = { _, _ ->
            PendingFetch.Ok(ExportPendingPage(emptyList(), null, false))
        }
        var receiptScript: suspend (List<ExportReceiptItem>) -> ReceiptSendResult = { ReceiptSendResult.Accepted }
        val fetchCalls = mutableListOf<Pair<String?, Int>>()
        val receiptCalls = mutableListOf<List<ExportReceiptItem>>()

        override suspend fun fetchPending(cursor: String?, limit: Int): PendingFetch {
            fetchCalls.add(cursor to limit)
            return fetchScript(cursor, limit)
        }

        override suspend fun sendReceipts(items: List<ExportReceiptItem>): ReceiptSendResult {
            receiptCalls.add(items)
            events.add("receipt:${items.joinToString(",") { it.state }}")
            return receiptScript(items)
        }
    }

    private class FakeProvider(private val events: MutableList<String>) : ExportProvider {
        var permission = true
        var permissionCalls = 0
        val writeCalls = mutableListOf<Pair<ExportRecordSpec, Long>>()
        val deleteCalls = mutableListOf<String>()
        val recordsByClient = linkedMapOf<String, Pair<String, Long>>()
        private var nextId = 0
        var writeScript: suspend (ExportRecordSpec, Long) -> ExportWriteOutcome? = { _, _ -> null }
        var deleteScript: suspend (String) -> ExportDeleteOutcome = { ExportDeleteOutcome.Deleted }
        // Mirrors HealthConnectExportBackend: raw provider failure goes through ExportErrorClassifier.
        var throwOnWrite: Exception? = null
        var throwOnDelete: Exception? = null

        override suspend fun hasWritePermission(): Boolean {
            permissionCalls++
            return permission
        }

        override suspend fun write(spec: ExportRecordSpec, version: Long): ExportWriteOutcome {
            writeCalls.add(spec to version)
            events.add("write:${spec.clientRecordId}:$version")
            throwOnWrite?.let { return ExportErrorClassifier.writeFailure(it) }
            writeScript(spec, version)?.let { return it }
            val existing = recordsByClient[spec.clientRecordId]
            return if (existing != null) {
                // Health Connect keeps the same record id; a higher version replaces it.
                if (version > existing.second) {
                    recordsByClient[spec.clientRecordId] = existing.first to version
                }
                ExportWriteOutcome.Written(existing.first)
            } else {
                nextId++
                val id = "hc-$nextId"
                recordsByClient[spec.clientRecordId] = id to version
                ExportWriteOutcome.Written(id)
            }
        }

        override suspend fun delete(clientRecordId: String): ExportDeleteOutcome {
            deleteCalls.add(clientRecordId)
            events.add("delete:$clientRecordId")
            throwOnDelete?.let { return ExportErrorClassifier.deleteFailure(it) }
            return deleteScript(clientRecordId)
        }
    }

    private fun recordJson(
        clientRecordId: String,
        name: String = "Synthetic Bowl",
        start: String = "2026-10-05T12:00:00+00:00",
        end: String = "2026-10-05T12:01:00+00:00",
        meal: String = "lunch",
        kcal: Double = 650.0,
        protein: Double? = 30.0,
        carbs: Double? = null,
        fat: Double? = null,
    ): String = JsonObject().apply {
        addProperty("client_record_id", clientRecordId)
        addProperty("name", name)
        addProperty("start", start)
        addProperty("end", end)
        addProperty("zone_offset", "+00:00")
        addProperty("meal_type", meal)
        addProperty("calories_kcal", kcal)
        protein?.let { addProperty("protein_g", it) }
        carbs?.let { addProperty("carbs_g", it) }
        fat?.let { addProperty("fat_g", it) }
        addProperty("recording_method", "manual_entry")
    }.toString()

    private fun present(
        entry: String,
        version: Long,
        hash: String? = "hash-$version",
        recordJson: String? = recordJson("$prefix$entry"),
    ): ExportPendingItem = ExportPendingItem(
        entryId = entry,
        clientRecordId = "$prefix$entry",
        wanted = "present",
        version = version,
        contentHash = hash,
        hcRecordId = null,
        confirmedVersion = version - 1,
        recordJson = recordJson,
    )

    private fun absent(entry: String, version: Long): ExportPendingItem = ExportPendingItem(
        entryId = entry,
        clientRecordId = "$prefix$entry",
        wanted = "absent",
        version = version,
        contentHash = null,
        hcRecordId = "hc-old",
        confirmedVersion = version - 1,
        recordJson = null,
    )

    private fun page(
        items: List<ExportPendingItem>,
        nextCursor: String? = null,
        hasMore: Boolean = false,
    ): PendingFetch = PendingFetch.Ok(ExportPendingPage(items, nextCursor, hasMore))

    private fun runner(
        store: ExportStore,
        transport: ExportTransport,
        provider: ExportProvider,
        maxAttempts: Int = 5,
        maxFetchPages: Int = 100,
    ): NutritionExportRunner = NutritionExportRunner(
        store = store,
        transport = transport,
        provider = provider,
        now = { 1_000L },
        maxAttempts = maxAttempts,
        maxFetchPages = maxFetchPages,
    )

    private fun record(
        id: String,
        clientId: String,
    ): NutritionRecord = NutritionRecord(
        startTime = Instant.parse("2026-10-05T12:00:00Z"),
        startZoneOffset = ZoneOffset.UTC,
        endTime = Instant.parse("2026-10-05T12:01:00Z"),
        endZoneOffset = ZoneOffset.UTC,
        metadata = Metadata.manualEntry(clientId, 1L),
        energy = androidx.health.connect.client.units.Energy.kilocalories(100.0),
        name = "Synthetic Bowl",
        mealType = MealType.MEAL_TYPE_LUNCH,
    )

    @Test
    fun disabledMakesNoNetworkOrProviderOrStoreCalls() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        val status = runner(store, transport, provider).run(enabled = false)
        assertEquals("disabled", status.status)
        assertEquals(0, store.calls)
        assertTrue(transport.fetchCalls.isEmpty())
        assertTrue(transport.receiptCalls.isEmpty())
        assertEquals(0, provider.permissionCalls)
        assertTrue(provider.writeCalls.isEmpty())
        assertTrue(provider.deleteCalls.isEmpty())
    }

    @Test
    fun permissionRefusalDoesNothingAndReportsPermissionMissing() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events).apply {
            permission = false
            writeScript = { _, _ -> throw AssertionError("no write when permission refused") }
        }
        val status = runner(store, transport, provider).run()
        assertEquals("permission_missing", status.status)
        assertEquals("missing", status.permission)
        assertEquals(1, provider.permissionCalls)
        assertEquals(0, store.calls)
        assertTrue(transport.fetchCalls.isEmpty())
        assertTrue(transport.receiptCalls.isEmpty())
    }

    @Test
    fun persistHappensBeforeWriteAndReceiptOnlyAfterOutcomePersist() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        val item = present("e1", 1)
        transport.fetchScript = { _, _ -> page(listOf(item)) }
        provider.writeScript = { spec, version ->
            assertTrue("queue row must exist before Health Connect write", store.queue.containsKey(spec.clientRecordId))
            ExportWriteOutcome.Written("hc-1")
        }
        val status = runner(store, transport, provider).run()
        assertEquals("ok", status.status)
        assertEquals(1, status.written)
        val persistAt = events.indexOf("persist:${prefix}e1")
        val writeAt = events.indexOfFirst { it.startsWith("write:${prefix}e1") || it.startsWith("receipt:") }
        val outcomeAt = events.indexOf("outcome:${prefix}e1:written")
        val receiptAt = events.indexOfFirst { it.startsWith("receipt:") }
        assertTrue("persist before write/receipt: $events", persistAt >= 0 && persistAt < outcomeAt)
        assertTrue("outcome persisted before receipt: $events", outcomeAt < receiptAt)
        assertTrue(writeAt >= 0 && writeAt < outcomeAt)
        assertTrue(store.queue.isEmpty())
        assertEquals("written", transport.receiptCalls.single().single().state)
        assertEquals("hc-1", transport.receiptCalls.single().single().hcRecordId)
        assertEquals(setOf("hc-1"), store.exported.keys)
    }

    @Test
    fun writePresentMapsExactFieldsAndUnknownMacrosAreOmittedNeverZero() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        val json = recordJson(
            clientRecordId = "${prefix}e1",
            name = "Synthetic Bowl",
            meal = "breakfast",
            kcal = 650.0,
            protein = 30.0,
            carbs = null,
            fat = null,
        )
        transport.fetchScript = { _, _ -> page(listOf(present("e1", 3, hash = "h3", recordJson = json))) }
        val status = runner(store, transport, provider).run()
        assertEquals("ok", status.status)
        val (spec, version) = provider.writeCalls.single()
        assertEquals("$prefix" + "e1", spec.clientRecordId)
        assertEquals("Synthetic Bowl", spec.name)
        assertEquals("2026-10-05T12:00:00+00:00", spec.start)
        assertEquals("2026-10-05T12:01:00+00:00", spec.end)
        assertEquals("+00:00", spec.zoneOffset)
        assertEquals("breakfast", spec.mealType)
        assertEquals(650.0, spec.caloriesKcal, 0.0001)
        assertEquals(30.0, spec.proteinG!!, 0.0001)
        assertNull("absent carbs must stay unknown", spec.carbsG)
        assertNull("absent fat must stay unknown", spec.fatG)
        assertEquals("manual_entry", spec.recordingMethod)
        assertEquals(3L, version)

        val record = ExportRecordMapper.toNutritionRecord(spec, version)
        assertEquals("$prefix" + "e1", record.metadata.clientRecordId)
        assertEquals(3L, record.metadata.clientRecordVersion)
        assertEquals(Metadata.RECORDING_METHOD_MANUAL_ENTRY, record.metadata.recordingMethod)
        assertEquals(Instant.parse("2026-10-05T12:00:00Z"), record.startTime)
        assertEquals(Instant.parse("2026-10-05T12:01:00Z"), record.endTime)
        assertEquals(ZoneOffset.of("+00:00"), record.startZoneOffset)
        assertEquals(ZoneOffset.of("+00:00"), record.endZoneOffset)
        assertEquals(650.0, record.energy!!.inKilocalories, 0.0001)
        assertEquals(30.0, record.protein!!.inGrams, 0.0001)
        assertNull("unknown macro must not be written as zero", record.totalCarbohydrate)
        assertNull("unknown macro must not be written as zero", record.totalFat)
        assertEquals("Synthetic Bowl", record.name)
        assertEquals(MealType.MEAL_TYPE_BREAKFAST, record.mealType)

        // Explicitly present zero macro is kept, distinct from an unknown (absent) value.
        val zeroSpec = ExportRecordSpec(
            clientRecordId = "${prefix}e1", name = "Synthetic Bowl",
            start = "2026-10-05T12:00:00+00:00", end = "2026-10-05T12:01:00+00:00",
            zoneOffset = "+00:00", mealType = "snack", caloriesKcal = 10.0,
            proteinG = 0.0, carbsG = null, fatG = null,
        )
        val zeroRecord = ExportRecordMapper.toNutritionRecord(zeroSpec, 1)
        assertNotNull(zeroRecord.protein)
        assertEquals(0.0, zeroRecord.protein!!.inGrams, 0.0001)
        assertNull(zeroRecord.totalCarbohydrate)
        assertNull(zeroRecord.totalFat)
        assertEquals(MealType.MEAL_TYPE_SNACK, zeroRecord.mealType)
    }

    @Test
    fun invalidRecordIsRejectedWithoutProviderWrite() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        val bad = present("e1", 1, recordJson = "{}")
        transport.fetchScript = { _, _ -> page(listOf(bad)) }
        val status = runner(store, transport, provider).run()
        assertEquals("ok", status.status)
        assertTrue(provider.writeCalls.isEmpty())
        val receipt = transport.receiptCalls.single().single()
        assertEquals("rejected", receipt.state)
        assertEquals("invalid_record", receipt.error)
        assertTrue(store.queue.isEmpty())
    }

    @Test
    fun replaceBumpsVersionAndSameVersionIdenticalRecordIsNotRewritten() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        var current = present("e1", 1, hash = "h1")
        transport.fetchScript = { _, _ -> page(listOf(current)) }
        assertEquals("ok", runner(store, transport, provider).run().status)
        assertEquals(1, provider.writeCalls.size)
        assertEquals(1L, provider.writeCalls.single().second)
        assertTrue(store.queue.isEmpty())

        // Edited meal: server bumps the version; Health Connect replaces via the higher version.
        current = present("e1", 2, hash = "h2", recordJson = recordJson("${prefix}e1", name = "Synthetic Stew", kcal = 700.0))
        assertEquals("ok", runner(store, transport, provider).run().status)
        assertEquals(listOf(1L, 2L), provider.writeCalls.map { it.second })
        assertEquals("Synthetic Stew", provider.writeCalls.last().first.name)
        assertEquals(1, provider.recordsByClient.size)
        assertEquals("hc-1", provider.recordsByClient["${prefix}e1"]!!.first)
        assertEquals(2L, provider.recordsByClient["${prefix}e1"]!!.second)

        // Identical JSON at the same version already written: do not rewrite (no churn).
        store.exported["hc-9"] = Hc2ExportedRecord("hc-9", "${prefix}e9", 4, "h4", 1)
        val again = present("e9", 4, hash = "h4")
        transport.fetchScript = { _, _ -> page(listOf(again)) }
        val before = provider.writeCalls.size
        val status = runner(store, transport, provider).run()
        assertEquals("ok", status.status)
        assertEquals(before, provider.writeCalls.size)
        assertEquals(4L, transport.receiptCalls.last().single().version)
        assertEquals("hc-9", transport.receiptCalls.last().single().hcRecordId)
        assertEquals(1, status.unchangedWrites)
    }

    @Test
    fun deleteUsesClientRecordIdAndReportsNoHcRecordId() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        store.exported["hc-old"] = Hc2ExportedRecord("hc-old", "${prefix}e1", 3, "h3", 1)
        transport.fetchScript = { _, _ -> page(listOf(absent("e1", 4))) }
        val status = runner(store, transport, provider).run()
        assertEquals("ok", status.status)
        assertEquals(listOf("${prefix}e1"), provider.deleteCalls)
        val receipt = transport.receiptCalls.single().single()
        assertEquals("deleted", receipt.state)
        assertEquals(4L, receipt.version)
        assertNull(receipt.hcRecordId)
        assertEquals(1, status.deleted)
        assertTrue(store.queue.isEmpty())
        // Written-record index is retained so own deletions stay recognised.
        assertEquals(setOf("hc-old"), store.ownedRecordIds(listOf("hc-old", "hc-other")))
    }

    @Test
    fun receiptStatesCoverWrittenDeletedRejectedRetryAndRetryResumes() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        val items = listOf(present("e1", 1), absent("e2", 2), present("e3", 1), present("e4", 1))
        transport.fetchScript = { _, _ -> page(items) }
        provider.writeScript = { spec, _ ->
            when (spec.clientRecordId) {
                "${prefix}e3" -> ExportWriteOutcome.Rejected("provider_rejected:IllegalArgumentException")
                "${prefix}e4" -> ExportWriteOutcome.Retry("provider_network")
                else -> null
            }
        }
        var status = runner(store, transport, provider).run()
        assertEquals("ok", status.status)
        val receipts = transport.receiptCalls.single()
        assertEquals(4, receipts.size)
        val byId = receipts.associateBy { it.clientRecordId }
        assertEquals("written", byId.getValue("${prefix}e1").state)
        assertNotNull(byId.getValue("${prefix}e1").hcRecordId)
        assertNull(byId.getValue("${prefix}e1").error)
        assertEquals("deleted", byId.getValue("${prefix}e2").state)
        assertNull(byId.getValue("${prefix}e2").hcRecordId)
        assertEquals("rejected", byId.getValue("${prefix}e3").state)
        assertEquals("provider_rejected:IllegalArgumentException", byId.getValue("${prefix}e3").error)
        assertEquals("retry", byId.getValue("${prefix}e4").state)
        assertEquals("provider_network", byId.getValue("${prefix}e4").error)
        for (item in receipts) {
            assertTrue((item.error ?: "").length <= 500)
        }
        assertEquals(setOf("${prefix}e4"), store.queue.keys)
        assertEquals("retry", store.queue.getValue("${prefix}e4").state)
        assertFalse(store.queue.getValue("${prefix}e4").receiptPending)
        assertEquals(1, status.rejected)
        assertEquals(1, status.retry)
        assertEquals(1, status.waiting)
        assertEquals(1, status.failed)

        // Next run: retry row is requeued and succeeds, sent once as written.
        // Server no longer offers the accepted items, only the retried one.
        provider.writeScript = { _, _ -> null }
        transport.fetchScript = { _, _ -> page(listOf(present("e4", 1))) }
        val writesBefore = provider.writeCalls.size
        status = runner(store, transport, provider).run()
        assertEquals("ok", status.status)
        assertEquals(writesBefore + 1, provider.writeCalls.size)
        assertEquals("written", transport.receiptCalls.last().single().state)
        assertTrue(store.queue.isEmpty())
    }

    @Test
    fun receiptFailureKeepsQueueAndNextRunResendsWithoutRewriting() = runBlocking {
        for (failure in listOf(
            ReceiptSendResult.Retry,
            ReceiptSendResult.RateLimited,
            ReceiptSendResult.AuthFailure(401),
            ReceiptSendResult.PermissionMissing,
            ReceiptSendResult.Permanent(422),
        )) {
            val events = mutableListOf<String>()
            val store = MemoryStore(events)
            val transport = FakeTransport(events)
            val provider = FakeProvider(events)
            val item = present("e1", 1)
            transport.fetchScript = { _, _ -> page(listOf(item)) }
            transport.receiptScript = { failure }
            val first = runner(store, transport, provider).run()
            assertTrue("receipt failure keeps the queue row: $failure", store.queue.containsKey("${prefix}e1"))
            assertTrue(store.queue.getValue("${prefix}e1").receiptPending)
            assertEquals(1, provider.writeCalls.size)
            assertEquals(1, store.exported.size)
            assertTrue(first.status != "ok")

            // Server still offers the item because the receipt was never accepted.
            transport.receiptScript = { ReceiptSendResult.Accepted }
            val second = runner(store, transport, provider).run()
            assertEquals("ok", second.status)
            assertEquals("same version must not be rewritten after a kept outcome", 1, provider.writeCalls.size)
            assertEquals(2, transport.receiptCalls.sumOf { it.size })
            assertTrue(store.queue.isEmpty())
        }
    }

    @Test
    fun fetchRateLimitStopsPassAndKeepsPersistedRows() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        val item = present("e1", 1)
        transport.fetchScript = { cursor, _ ->
            if (cursor == null) page(listOf(item), nextCursor = "c1", hasMore = true) else PendingFetch.RateLimited
        }
        val status = runner(store, transport, provider).run()
        assertEquals("rate_limited", status.status)
        assertEquals(listOf(null to 100, "c1" to 100), transport.fetchCalls)
        assertTrue("stop the pass on 429: no writes", provider.writeCalls.isEmpty())
        assertTrue("no receipts on 429", transport.receiptCalls.isEmpty())
        assertEquals(setOf("${prefix}e1"), store.queue.keys)
        assertEquals("queued", store.queue.getValue("${prefix}e1").state)

        // Next run resumes from the persisted table without doubles.
        transport.fetchScript = { _, _ -> page(listOf(present("e1", 1))) }
        val resumed = runner(store, transport, provider).run()
        assertEquals("ok", resumed.status)
        assertEquals(1, provider.writeCalls.size)
        assertTrue(store.queue.isEmpty())
    }

    @Test
    fun fetchAuthAndPermissionFailuresStopWithoutRetryLoop() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        transport.fetchScript = { _, _ -> PendingFetch.AuthFailure(401) }
        val auth = runner(store, transport, provider).run()
        assertEquals("auth_failed_401", auth.status)
        assertEquals("fetch must be attempted exactly once on 401", 1, transport.fetchCalls.size)
        assertTrue(provider.writeCalls.isEmpty())

        val authStore = MemoryStore(mutableListOf())
        val authTransport = FakeTransport(mutableListOf())
        authTransport.fetchScript = { _, _ -> PendingFetch.PermissionMissing }
        val denied = runner(authStore, authTransport, provider).run()
        assertEquals("permission_denied_http", denied.status)
        assertEquals("missing", denied.permission)
        assertEquals(1, authTransport.fetchCalls.size)
        assertTrue(provider.writeCalls.isEmpty())
        assertTrue(authTransport.receiptCalls.isEmpty())
    }

    @Test
    fun paginationFollowsCursorAndBatchesReceiptsAtMost100() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        val all = (1..250).map { present("e$it", 1) }
        transport.fetchScript = { cursor, _ ->
            when (cursor) {
                null -> page(all.subList(0, 100), nextCursor = "c1", hasMore = true)
                "c1" -> page(all.subList(100, 200), nextCursor = "c2", hasMore = true)
                "c2" -> page(all.subList(200, 250), nextCursor = null, hasMore = false)
                else -> PendingFetch.Permanent(422)
            }
        }
        val status = runner(store, transport, provider).run()
        assertEquals("ok", status.status)
        assertEquals(listOf(null to 100, "c1" to 100, "c2" to 100), transport.fetchCalls)
        assertEquals(250, provider.writeCalls.size)
        assertEquals(3, transport.receiptCalls.size)
        assertEquals(listOf(100, 100, 50), transport.receiptCalls.map { it.size })
        assertTrue(transport.receiptCalls.all { it.size <= 100 })
        assertEquals(250, status.receiptsAccepted)
        assertTrue(store.queue.isEmpty())
    }

    @Test
    fun repeatedCursorAndPageBoundStopTheFetchLoop() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        transport.fetchScript = { _, _ ->
            page(listOf(present("e1", 1)), nextCursor = "same", hasMore = true)
        }
        val repeated = runner(store, transport, provider).run()
        assertEquals("ok", repeated.status)
        assertEquals(2, transport.fetchCalls.size)

        val events2 = mutableListOf<String>()
        val store2 = MemoryStore(events2)
        val transport2 = FakeTransport(events2)
        var counter = 0
        transport2.fetchScript = { _, _ ->
            counter++
            page(listOf(present("p$counter", 1)), nextCursor = "c$counter", hasMore = true)
        }
        val bounded = runner(store2, transport2, FakeProvider(events2), maxFetchPages = 3).run()
        assertEquals("ok", bounded.status)
        assertEquals(3, transport2.fetchCalls.size)
        assertEquals(3, bounded.fetched)
    }

    @Test
    fun crashAfterPersistResumesWithoutDoublesAndGap() = runBlocking {
        // Crash before write: row persisted, next run writes and receipts once.
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        transport.fetchScript = { _, _ -> page(listOf(present("e1", 1))) }
        provider.writeScript = { _, _ -> throw CancellationException("stop before write") }
        var thrown = false
        try {
            runner(store, transport, provider).run()
        } catch (_: CancellationException) {
            thrown = true
        }
        assertTrue(thrown)
        assertTrue(store.queue.containsKey("${prefix}e1"))
        assertEquals("queued", store.queue.getValue("${prefix}e1").state)
        assertTrue(store.exported.isEmpty())

        provider.writeScript = { _, _ -> null }
        val resumed = runner(store, transport, provider).run()
        assertEquals("ok", resumed.status)
        assertEquals(1, provider.recordsByClient.size)
        assertTrue(store.queue.isEmpty())
        assertEquals(1, transport.receiptCalls.sumOf { it.size })
    }

    @Test
    fun crashBetweenHealthConnectWriteAndOutcomePersistDedupesWithoutDoubles() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        transport.fetchScript = { _, _ -> page(listOf(present("e1", 1))) }
        store.failSaveOutcomeOnce = true
        var failed = false
        try {
            runner(store, transport, provider).run()
        } catch (_: IOException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals("one record written before the crash", 1, provider.recordsByClient.size)
        assertTrue("queue row is still queued until the outcome persists", store.queue.containsKey("${prefix}e1"))
        assertTrue("no receipt was sent before the outcome persisted", transport.receiptCalls.isEmpty())

        val resumed = runner(store, transport, provider).run()
        assertEquals("ok", resumed.status)
        assertEquals("re-inserting the same clientRecordId + version must not double the record", 1, provider.recordsByClient.size)
        assertEquals(1, store.exported.size)
        assertTrue(store.queue.isEmpty())
        assertEquals(1, transport.receiptCalls.sumOf { it.size })
    }

    @Test
    fun providerRateLimitStopsPassAndKeepsRemainingRowsQueued() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        val items = listOf(present("e1", 1), present("e2", 1), present("e3", 1))
        transport.fetchScript = { _, _ -> page(items) }
        provider.writeScript = { spec, _ ->
            if (spec.clientRecordId == "${prefix}e1") ExportWriteOutcome.RateLimited("provider_rate_limited") else null
        }
        val status = runner(store, transport, provider).run()
        assertEquals("rate_limited", status.status)
        assertEquals(listOf("${prefix}e1"), provider.writeCalls.map { it.first.clientRecordId })
        assertTrue("no receipts after provider rate limit stop", transport.receiptCalls.isEmpty())
        assertEquals("retry", store.queue.getValue("${prefix}e1").state)
        assertEquals("queued", store.queue.getValue("${prefix}e2").state)
        assertEquals("queued", store.queue.getValue("${prefix}e3").state)

        provider.writeScript = { _, _ -> null }
        val resumed = runner(store, transport, provider).run()
        assertEquals("ok", resumed.status)
        assertEquals(3, provider.recordsByClient.size)
        assertTrue(store.queue.isEmpty())
    }

    @Test
    fun retryAttemptsAreBoundedAndEndRejected() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        transport.fetchScript = { _, _ -> page(listOf(present("e1", 1))) }
        provider.writeScript = { _, _ -> ExportWriteOutcome.Retry("provider_network") }
        val runner = runner(store, transport, provider, maxAttempts = 3)
        repeat(3) {
            val status = runner.run()
            assertEquals("ok", status.status)
            assertEquals("retry", transport.receiptCalls.last().single().state)
            assertTrue(store.queue.containsKey("${prefix}e1"))
        }
        assertEquals(3, provider.writeCalls.size)
        val finalStatus = runner.run()
        assertEquals("ok", finalStatus.status)
        assertEquals("bounded attempts must end rejected", "rejected", transport.receiptCalls.last().single().state)
        assertEquals("retry_exhausted", transport.receiptCalls.last().single().error)
        assertEquals(3, provider.writeCalls.size)
        assertTrue(store.queue.isEmpty())
    }

    @Test
    fun receiptErrorTextIsTruncatedTo500SafeChars() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        transport.fetchScript = { _, _ -> page(listOf(present("e1", 1))) }
        provider.writeScript = { _, _ -> ExportWriteOutcome.Rejected("x".repeat(900)) }
        runner(store, transport, provider).run()
        val receipt = transport.receiptCalls.single().single()
        assertEquals("rejected", receipt.state)
        assertEquals(500, receipt.error!!.length)
        assertEquals(500, HttpExportTransport.sanitizeError("y".repeat(900))!!.length)
    }

    @Test
    fun ownNutritionRecordsAreSkippedOnInboundRead() {
        val appPackage = "com.example.watchdogbridge"
        val ownByClientId = record("hc-1", "contextkernel:entry-1")
        val foreign = record("hc-3", "client-other")
        val foreignByOtherPackage = record("hc-4", "client-fourth")
        val kept = HealthConnectHc2Backend.filterOwnNutritionRecords(
            listOf(ownByClientId, foreign, foreignByOtherPackage),
            appPackage,
        )
        assertEquals(listOf("client-other", "client-fourth"), kept.map { it.metadata.clientRecordId })
        assertTrue(HealthConnectHc2Backend.isOwnNutritionRecord(ownByClientId, appPackage))
        assertFalse(HealthConnectHc2Backend.isOwnNutritionRecord(foreign, appPackage))
        // Own package data origin (as Health Connect reports for records this app wrote).
        assertTrue(HealthConnectHc2Backend.isOwnNutrition("client-x", appPackage, appPackage))
        assertTrue(HealthConnectHc2Backend.isOwnNutrition("contextkernel:entry-1", "com.other", appPackage))
        assertFalse(HealthConnectHc2Backend.isOwnNutrition("client-other", "com.loseit", appPackage))
        assertFalse(HealthConnectHc2Backend.isOwnNutrition(null, null, appPackage))
    }

    @Test
    fun providerErrorsAreClassifiedAsTypedSafeOutcomesWithoutMessages() {
        val permission = ExportErrorClassifier.writeFailure(SecurityException("Synthetic Oat Bowl secret"))
        assertTrue(permission is ExportWriteOutcome.PermissionMissing)
        val rate = ExportErrorClassifier.writeFailure(IllegalStateException("quota exceeded Synthetic Oat Bowl"))
        assertTrue(rate is ExportWriteOutcome.RateLimited)
        assertFalse((rate as ExportWriteOutcome.RateLimited).error.contains("Synthetic"))
        val retry = ExportErrorClassifier.writeFailure(IOException("Synthetic Oat Bowl"))
        assertEquals("provider_network", (retry as ExportWriteOutcome.Retry).error)
        assertFalse(retry.error.contains("Synthetic"))
        val rejected = ExportErrorClassifier.writeFailure(IllegalArgumentException("Synthetic Oat Bowl"))
        assertTrue(rejected is ExportWriteOutcome.Rejected)
        assertEquals("provider_rejected:IllegalArgumentException", (rejected as ExportWriteOutcome.Rejected).error)
        assertFalse(rejected.error.contains("Synthetic"))
        val transient = ExportErrorClassifier.writeFailure(IllegalStateException("Data sync is in progress"))
        assertEquals("provider_transient:IllegalStateException", (transient as ExportWriteOutcome.Retry).error)
        assertFalse(transient.error.contains("Data sync"))
        val unknown = ExportErrorClassifier.writeFailure(RuntimeException("Synthetic Oat Bowl unknown"))
        assertEquals("provider_transient:RuntimeException", (unknown as ExportWriteOutcome.Retry).error)
        assertFalse(unknown.error.contains("Synthetic"))
        assertTrue(ExportErrorClassifier.deleteFailure(SecurityException("x")) is ExportDeleteOutcome.PermissionMissing)
        assertTrue(ExportErrorClassifier.deleteFailure(IllegalStateException("too many requests")) is ExportDeleteOutcome.RateLimited)
        assertTrue(ExportErrorClassifier.deleteFailure(IllegalStateException("Data sync is in progress")) is ExportDeleteOutcome.Retry)
        assertTrue(ExportErrorClassifier.deleteFailure(IOException("x")) is ExportDeleteOutcome.Retry)
        assertTrue(ExportErrorClassifier.deleteFailure(IllegalArgumentException("x")) is ExportDeleteOutcome.Rejected)
    }

    @Test
    fun transientProviderErrorsAreRetryReceiptsNotRejectedAndKeepTheRow() = runBlocking {
        for (error in listOf(
            IllegalStateException("Data sync is in progress"),
            IllegalStateException("internal provider error"),
            IOException("io failure"),
        )) {
            val events = mutableListOf<String>()
            val store = MemoryStore(events)
            val transport = FakeTransport(events)
            val provider = FakeProvider(events)
            transport.fetchScript = { _, _ -> page(listOf(present("e1", 1))) }
            provider.throwOnWrite = error
            val status = runner(store, transport, provider).run()
            assertEquals("ok", status.status)
            val receipt = transport.receiptCalls.single().single()
            assertNotEquals("transient provider error must not be rejected", "rejected", receipt.state)
            assertEquals("retry", receipt.state)
            val row = store.queue.getValue("${prefix}e1")
            assertEquals("retry", row.state)
            assertEquals(1, row.attempts)
            assertFalse(row.receiptPending)
            assertTrue("no exported record on transient failure", store.exported.isEmpty())
        }
    }

    @Test
    fun validationRejectionAndPermissionStopKeepTheirOutcomes() = runBlocking {
        // IllegalArgumentException is permanent validation rejection.
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        transport.fetchScript = { _, _ -> page(listOf(present("e1", 1))) }
        provider.throwOnWrite = IllegalArgumentException("synthetic validation")
        val rejected = runner(store, transport, provider).run()
        assertEquals("ok", rejected.status)
        val rejectedReceipt = transport.receiptCalls.single().single()
        assertEquals("rejected", rejectedReceipt.state)
        assertEquals("provider_rejected:IllegalArgumentException", rejectedReceipt.error)
        assertTrue(store.queue.isEmpty())

        // SecurityException stops the pass as a permission-missing status, not granted.
        val events2 = mutableListOf<String>()
        val store2 = MemoryStore(events2)
        val transport2 = FakeTransport(events2)
        val provider2 = FakeProvider(events2)
        transport2.fetchScript = { _, _ -> page(listOf(present("e1", 1))) }
        provider2.throwOnWrite = SecurityException("synthetic")
        val denied = runner(store2, transport2, provider2).run()
        assertEquals("permission_missing", denied.status)
        assertEquals("missing", denied.permission)
        assertTrue(transport2.receiptCalls.isEmpty())
        val row = store2.queue.getValue("${prefix}e1")
        assertEquals("queued", row.state)
        assertEquals(0, row.attempts)
    }

    @Test
    fun consecutiveRateLimitedRunsNeverConsumeAttemptsOrBecomeRejected() = runBlocking {
        val events = mutableListOf<String>()
        val store = MemoryStore(events)
        val transport = FakeTransport(events)
        val provider = FakeProvider(events)
        transport.fetchScript = { _, _ -> page(listOf(present("e1", 1))) }
        provider.writeScript = { _, _ -> ExportWriteOutcome.RateLimited("provider_rate_limited") }
        val runner = runner(store, transport, provider, maxAttempts = 3)
        repeat(8) { index ->
            val status = runner.run()
            assertEquals("rate_limited", status.status)
            val row = store.queue.getValue("${prefix}e1")
            assertEquals("retry", row.state)
            assertEquals("rate limit must not consume attempts at run $index", 0, row.attempts)
            assertTrue("no receipt is sent while the provider rate limit stops the pass", transport.receiptCalls.isEmpty())
            assertTrue(transport.receiptCalls.flatten().none { it.state == "rejected" })
        }
        // Once the rate limit clears the same row still exports successfully.
        provider.writeScript = { _, _ -> null }
        val cleared = runner.run()
        assertEquals("ok", cleared.status)
        val receipts = transport.receiptCalls.flatten()
        assertTrue(receipts.none { it.state == "rejected" })
        assertEquals("written", receipts.single().state)
        assertTrue(store.queue.isEmpty())
        assertEquals(1, store.exported.size)
        assertEquals(1, provider.writeCalls.last().second)
    }

    @Test
    fun parserRejectsMalformedAndKeepsUnknownMacrosAbsent() {
        val noJson: String? = null
        assertNull(ExportRecordParser.parse(noJson))
        assertNull(ExportRecordParser.parse("{}"))
        assertNull(ExportRecordParser.parse("not json"))
        val parsed = ExportRecordParser.parse(recordJson("contextkernel:e1", protein = null, carbs = 12.5, fat = null))
        assertNotNull(parsed)
        assertNull(parsed!!.proteinG)
        assertEquals(12.5, parsed.carbsG!!, 0.0001)
        assertNull(parsed.fatG)
        assertEquals(650.0, parsed.caloriesKcal, 0.0001)
    }
}
