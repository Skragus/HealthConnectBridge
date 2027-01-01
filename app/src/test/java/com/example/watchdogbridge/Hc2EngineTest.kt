package com.example.watchdogbridge

import com.example.watchdogbridge.data.hc2.AggregateRead
import com.example.watchdogbridge.data.hc2.CanonicalJson
import com.example.watchdogbridge.data.hc2.ChangesDrain
import com.example.watchdogbridge.data.hc2.Hc2Backend
import com.example.watchdogbridge.data.hc2.Hc2Json
import com.example.watchdogbridge.data.hc2.Hc2Store
import com.example.watchdogbridge.data.hc2.Hc2SyncEngine
import com.example.watchdogbridge.data.hc2.Hc2Transport
import com.example.watchdogbridge.data.hc2.PendingUnitMeta
import com.example.watchdogbridge.data.hc2.SendResult
import com.example.watchdogbridge.data.hc2.TypeRead
import com.example.watchdogbridge.data.hc2.Window
import com.example.watchdogbridge.data.local.Hc2PendingUnit
import com.example.watchdogbridge.data.local.Hc2SpoolPage
import com.example.watchdogbridge.data.local.Hc2WindowState
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.UUID

class Hc2EngineTest {
    private val window = Window(
        Instant.parse("2026-09-12T00:00:00Z"),
        Instant.parse("2026-09-13T00:00:00Z"),
    )
    private val day2 = Window(
        Instant.parse("2026-09-13T00:00:00Z"),
        Instant.parse("2026-09-14T00:00:00Z"),
    )
    private val sleepRecord: JsonElement =
        JsonParser.parseString("""{"metadata":{"id":"night","clientRecordVersion":1,"dataOrigin":{"packageName":"test.writer"}},"startTime":"2026-09-12T01:00:00Z","endTime":"2026-09-12T07:00:00Z","stages":[{"startTime":"2026-09-12T01:00:00Z","endTime":"2026-09-12T02:00:00Z","stage":4}]}""")

    private class MemoryStore : Hc2Store {
        val pending = linkedMapOf<String, Hc2PendingUnit>()
        val windows = mutableMapOf<String, Hc2WindowState>()
        val tokens = mutableMapOf<String, String>()
        val spool = linkedMapOf<String, Hc2SpoolPage>()
        val spoolEvents = mutableListOf<String>()
        val pendingLoads = mutableListOf<String>()
        var pendingLoadListener: ((String) -> Unit)? = null
        var failPendingPageNo: Int? = null
        var failPendingError: Throwable? = null
        var allPendingCalls = 0
        override suspend fun allPending(): List<Hc2PendingUnit> {
            allPendingCalls++
            return pending.values.sortedWith(compareBy({ it.createdAt }, { it.requestId }))
        }
        override suspend fun allPendingMeta(): List<PendingUnitMeta> =
            pending.values.sortedWith(compareBy({ it.createdAt }, { it.requestId }))
                .map {
                    PendingUnitMeta(
                        requestId = it.requestId,
                        type = it.type,
                        kind = it.kind,
                        windowKey = it.windowKey,
                        scan = it.scan,
                        pageNo = it.pageNo,
                        pageTotal = it.pageTotal,
                    )
                }
        override suspend fun pending(requestId: String): Hc2PendingUnit? {
            pendingLoads.add(requestId)
            pendingLoadListener?.invoke(requestId)
            return pending[requestId]
        }
        override suspend fun pendingForType(type: String) =
            pending.values.filter { it.type == type }.sortedWith(compareBy({ it.createdAt }, { it.requestId }))
        override suspend fun hasPendingForType(type: String) = pending.values.any { it.type == type }
        override suspend fun putPending(unit: Hc2PendingUnit) {
            val failNo = failPendingPageNo
            if (failNo != null && unit.kind == "page" && unit.pageNo == failNo) {
                throw failPendingError ?: OutOfMemoryError("persist")
            }
            pending[unit.requestId] = unit
        }
        override suspend fun deletePending(requestId: String) { pending.remove(requestId) }
        override suspend fun deletePendingForScan(scan: String) {
            pending.values.filter { it.scan == scan }.forEach { pending.remove(it.requestId) }
        }
        override suspend fun window(key: String) = windows[key]
        override suspend fun putWindow(state: Hc2WindowState) { windows[state.key] = state }
        override suspend fun token(type: String) = tokens[type]
        override suspend fun putToken(type: String, token: String, updatedAt: Long) { tokens[type] = token }
        override suspend fun deleteToken(type: String) { tokens.remove(type) }
        override suspend fun putSpoolPage(page: Hc2SpoolPage) {
            spool[page.id] = page
            spoolEvents.add("put:${page.scan}:${page.pageNo}")
        }
        override suspend fun spoolPageCount(scan: String) = spool.values.count { it.scan == scan }
        override suspend fun spoolPage(scan: String, pageNo: Int): Hc2SpoolPage? {
            spoolEvents.add("get:$scan:$pageNo")
            return spool["$scan:$pageNo"]
        }
        override suspend fun deleteSpoolPage(scan: String, pageNo: Int) {
            spool.remove("$scan:$pageNo")
            spoolEvents.add("delete:$scan:$pageNo")
        }
        override suspend fun deleteSpool(scan: String) {
            spool.values.filter { it.scan == scan }.forEach { spool.remove(it.id) }
        }
        override suspend fun clearSpool() { spool.clear() }
    }

    private class FakeBackend(
        var granted: Set<String> = setOf("android.permission.health.READ_SLEEP"),
        var reads: MutableMap<String, TypeRead> = mutableMapOf(),
        var aggregates: MutableMap<String, AggregateRead> = mutableMapOf(),
        var tokenValue: String? = "t-1",
        var drain: (String, String) -> ChangesDrain = { _, token -> ChangesDrain(emptyList(), emptyList(), "$token-next", false) },
        var throwType: String? = null,
        var throwError: Throwable? = null,
    ) : Hc2Backend {
        val events = mutableListOf<String>()
        override val deviceId = "phone-1"
        override val epoch = "store-A"
        override suspend fun grantedPermissions() = granted
        override suspend fun readRecordsBounded(
            type: String,
            start: Instant,
            end: Instant,
            onPage: suspend (List<JsonElement>) -> Unit,
        ): TypeRead {
            events.add("read:$type")
            if (type == throwType) throw throwError ?: OutOfMemoryError("boom")
            return reads[type] ?: TypeRead.Complete(emptyList())
        }
        override suspend fun aggregateSteps(start: Instant, end: Instant): AggregateRead =
            aggregates[start.toString()] ?: AggregateRead.Value(0)
        override suspend fun changesToken(type: String): String? {
            events.add("token:$type")
            return tokenValue
        }
        override suspend fun drainChanges(type: String, token: String): ChangesDrain {
            events.add("drain:$type")
            return drain(type, token)
        }
    }

    private class FakeTransport(var script: ((JsonObject, String) -> SendResult?)? = null) : Hc2Transport {
        val sent = mutableListOf<String>()
        var counter = 0
        override suspend fun sendUnit(canonicalBody: String): SendResult {
            sent.add(canonicalBody)
            val obj = JsonParser.parseString(canonicalBody).asJsonObject
            script?.invoke(obj, canonicalBody)?.let { return it }
            counter++
            return accepted(obj, "receipt-$counter")
        }
        fun accepted(obj: JsonObject, receipt: String): SendResult.Accepted {
            val state = obj.get("state").asString
            val records = obj.getAsJsonArray("records")
            val digest = when {
                obj.has("confirm") -> obj.get("confirm").asString
                state == "complete" && records != null && obj.get("type").asString != "StepsAggregate" -> {
                    val elements = records.map { it }
                    CanonicalJson.windowDigest(elements)
                }
                state == "complete" && records != null -> CanonicalJson.windowDigest(records.map { it })
                else -> null
            }
            return SendResult.Accepted(
                receipt = receipt,
                state = state,
                digest = digest,
                counts = mapOf("stored" to (records?.size() ?: 0), "unchanged" to 0),
                projection = "capture_only",
            )
        }
    }

    private fun engine(
        backend: Hc2Backend,
        store: MemoryStore,
        transport: Hc2Transport,
        ids: Iterator<String>,
        ownedRecordFilter: (suspend (List<String>) -> Set<String>)? = null,
    ): Hc2SyncEngine = Hc2SyncEngine(
        backend = backend,
        store = store,
        transport = transport,
        sleep = {},
        now = { Instant.parse("2026-09-13T03:00:00Z") },
        newId = { ids.next() },
        ownedRecordFilter = ownedRecordFilter,
    )

    private fun ids(): Iterator<String> = generateSequence(1) { it + 1 }.map { "00000000-0000-0000-0000-%012d".format(it) }.iterator()

    @Test
    fun completeThenCheapUnchangedConfirm() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(reads = mutableMapOf("SleepSessionRecord" to TypeRead.Complete(listOf(sleepRecord))))
        val transport = FakeTransport()
        val iterator = ids()
        val first = engine(backend, store, transport, iterator).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("succeeded", first.overallStatus())
        assertEquals(1, first.counts["complete"])
        val body = JsonParser.parseString(transport.sent.single()).asJsonObject
        assertEquals("hc/2", body.get("contract").asString)
        assertEquals("complete", body.get("state").asString)
        assertEquals(1, body.getAsJsonArray("records").size())
        assertTrue(body.get("request_id").asString.isNotBlank())
        val digest = CanonicalJson.windowDigest(listOf(sleepRecord))
        assertEquals(digest, store.windows["SleepSessionRecord|2026-09-12T00:00:00Z|2026-09-13T00:00:00Z"]?.lastGoodDigest)
        assertEquals("t-1-next", store.tokens["SleepSessionRecord"])

        val second = engine(backend, store, transport, iterator).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals(1, second.counts["unchanged"])
        assertTrue(second.unchangedOnly())
        val confirm = JsonParser.parseString(transport.sent.last()).asJsonObject
        assertEquals("complete", confirm.get("state").asString)
        assertEquals(digest, confirm.get("confirm").asString)
        assertFalse(confirm.has("records"))
        assertEquals(digest, store.windows.values.first().lastGoodDigest)
    }

    @Test
    fun fullReadSkipsChecksumAndSendsAllRecords() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(reads = mutableMapOf("SleepSessionRecord" to TypeRead.Complete(listOf(sleepRecord))))
        val transport = FakeTransport()
        val iterator = ids()
        engine(backend, store, transport, iterator).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals(1, transport.sent.size)
        val digest = store.windows.values.first().lastGoodDigest
        assertNotNull(digest)

        // With fullRead the matching stored checksum must not collapse to a confirm.
        val full = engine(backend, store, transport, iterator).sync(
            window, listOf("SleepSessionRecord"), emptyList(), fullRead = true
        )
        assertEquals("succeeded", full.overallStatus())
        assertEquals(1, full.counts["complete"])
        assertEquals(0, full.counts["unchanged"] ?: 0)
        assertEquals(2, transport.sent.size)
        val body = JsonParser.parseString(transport.sent.last()).asJsonObject
        assertFalse(body.has("confirm"))
        assertEquals("complete", body.get("state").asString)
        assertEquals(1, body.getAsJsonArray("records").size())
        assertEquals(digest, store.windows.values.first().lastGoodDigest)
    }

    @Test
    fun restrictedTypesOnlyReadRequestedRecordTypesAndSkipAggregates() = runBlocking {
        val store = MemoryStore()
        store.putPending(
            Hc2PendingUnit(
                requestId = "pending-weight",
                type = "WeightRecord",
                kind = "confirm",
                windowKey = "WeightRecord|old|window",
                bodyJson = "{}",
                recordCount = 1,
                createdAt = 1,
            )
        )
        val backend = FakeBackend(
            granted = setOf("android.permission.health.READ_NUTRITION"),
            reads = mutableMapOf("NutritionRecord" to TypeRead.Complete(listOf(sleepRecord))),
        )
        val transport = FakeTransport()
        val report = engine(backend, store, transport, ids()).sync(
            window, listOf("NutritionRecord"), emptyList(), fullRead = false
        )
        assertEquals("succeeded", report.overallStatus())
        assertEquals(listOf("read:NutritionRecord"), backend.events.filter { it.startsWith("read:") })
        assertEquals(1, report.units.count { it.type == "NutritionRecord" })
        assertTrue(report.units.none { it.type.startsWith("StepsAggregate") })
        val body = JsonParser.parseString(transport.sent.single()).asJsonObject
        assertEquals("NutritionRecord", body.get("type").asString)
        // A pending unit of another type is not replayed for a restricted request.
        assertEquals(setOf("pending-weight"), store.pending.keys)
    }

    @Test
    fun rereadRequiredClearsBaselineAndResendsFullWithFreshRequestId() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(reads = mutableMapOf("SleepSessionRecord" to TypeRead.Complete(listOf(sleepRecord))))
        val transport = FakeTransport()
        val iterator = ids()
        engine(backend, store, transport, iterator).sync(window, listOf("SleepSessionRecord"), emptyList())
        var confirmRejected = false
        transport.script = { obj, _ ->
            if (obj.has("confirm") && !confirmRejected) {
                confirmRejected = true
                SendResult.Conflict("reread_required")
            } else null
        }
        val report = engine(backend, store, transport, iterator).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("succeeded", report.overallStatus())
        assertEquals(3, transport.sent.size)
        val confirm = JsonParser.parseString(transport.sent[1]).asJsonObject
        val full = JsonParser.parseString(transport.sent[2]).asJsonObject
        assertTrue(confirm.has("confirm"))
        assertFalse(full.has("confirm"))
        assertNotEquals(confirm.get("request_id").asString, full.get("request_id").asString)
        assertEquals(1, report.counts["complete"])
        assertNotNull(store.windows.values.first().lastGoodDigest)
    }

    @Test
    fun deletesUseChangesCursorAndAdvanceOnlyAfterAcceptance() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(
            reads = mutableMapOf("SleepSessionRecord" to TypeRead.Complete(listOf(sleepRecord))),
            drain = { _, _ -> ChangesDrain(listOf("night"), listOf("removed-1", "removed-2"), "t-2", false) },
        )
        val transport = FakeTransport()
        val iterator = ids()
        val report = engine(backend, store, transport, iterator).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("succeeded", report.overallStatus())
        val delete = transport.sent.map { JsonParser.parseString(it).asJsonObject }
            .first { obj -> obj.getAsJsonArray("records")?.any { it.asJsonObject.has("delete") } == true }
        val ids = delete.getAsJsonArray("records").map { it.asJsonObject.get("delete").asString }
        assertEquals(listOf("removed-1", "removed-2"), ids)
        assertEquals("complete", delete.get("state").asString)
        assertEquals("t-2", store.tokens["SleepSessionRecord"])
        assertTrue(store.pending.isEmpty())
    }

    @Test
    fun permanentRejectionDoesNotAdvanceChangesCursor() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(
            reads = mutableMapOf("SleepSessionRecord" to TypeRead.Complete(listOf(sleepRecord))),
            drain = { _, _ -> ChangesDrain(listOf("night"), listOf("removed-1"), "t-2", false) },
        )
        val transport = FakeTransport()
        transport.script = { obj, _ ->
            if (obj.has("records") && obj.get("state").asString == "complete") {
                SendResult.Permanent(422, "duplicate-conflict")
            } else null
        }
        val report = engine(backend, store, transport, ids()).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("rejected_duplicate-conflict", report.blockingReason)
        assertEquals("failed", report.units.single().state)
        assertEquals("t-1", store.tokens["SleepSessionRecord"])
        assertFalse(backend.events.contains("drain:SleepSessionRecord"))
        assertTrue(store.pending.isEmpty())

        // A later accepted retry advances only after durable acceptance.
        transport.script = null
        val resumed = engine(backend, store, transport, ids()).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("succeeded", resumed.overallStatus())
        assertEquals(1, backend.events.count { it == "drain:SleepSessionRecord" })
        assertEquals("t-2", store.tokens["SleepSessionRecord"])
    }

    @Test
    fun retryableConfirmStaysPendingAndDoesNotAdvanceChangesCursor() = runBlocking {
        val store = MemoryStore()
        var drainCalls = 0
        val backend = FakeBackend(
            reads = mutableMapOf("SleepSessionRecord" to TypeRead.Complete(listOf(sleepRecord))),
            drain = { _, token ->
                drainCalls++
                ChangesDrain(emptyList(), emptyList(), "$token-next", false)
            },
        )
        val transport = FakeTransport()
        engine(backend, store, transport, ids()).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("t-1-next", store.tokens["SleepSessionRecord"])
        assertEquals(1, drainCalls)

        transport.script = { obj, _ ->
            if (obj.has("confirm")) SendResult.Retryable(503, "busy") else null
        }
        val second = engine(backend, store, transport, ids()).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("upload_retry_pending", second.blockingReason)
        val pending = store.pending.values.single()
        assertEquals("confirm", pending.kind)
        assertEquals("t-1-next", store.tokens["SleepSessionRecord"])
        assertEquals(1, drainCalls)

        // Replaying the accepted pending confirm must not drain in the same run.
        transport.script = null
        val replay = engine(backend, store, transport, ids()).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("succeeded", replay.overallStatus())
        assertTrue(store.pending.isEmpty())
        assertEquals("t-1-next", store.tokens["SleepSessionRecord"])
        assertEquals(1, drainCalls)

        // With no unaccepted work left, the next run drains and advances.
        val third = engine(backend, store, transport, ids()).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("succeeded", third.overallStatus())
        assertEquals("t-1-next-next", store.tokens["SleepSessionRecord"])
        assertEquals(2, drainCalls)
    }

    @Test
    fun failedDeleteStaysPendingWithSameBodyAndCursorNotAdvanced() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(
            reads = mutableMapOf("SleepSessionRecord" to TypeRead.Complete(listOf(sleepRecord))),
            drain = { _, _ -> ChangesDrain(emptyList(), listOf("removed-1"), "t-9", false) },
        )
        val transport = FakeTransport()
        transport.script = { obj, _ ->
            val records = obj.getAsJsonArray("records")
            if (records != null && records.any { it.asJsonObject.has("delete") }) {
                SendResult.Retryable(503, "retry")
            } else null
        }
        val iterator = ids()
        val report = engine(backend, store, transport, iterator).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("upload_retry_pending", report.blockingReason)
        assertEquals("t-1", store.tokens["SleepSessionRecord"])
        val pending = store.pending.values.single()
        assertEquals("delete", pending.kind)
        val originalBody = pending.bodyJson
        val originalId = pending.requestId

        transport.script = null
        val resumed = engine(backend, store, transport, iterator).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("succeeded", resumed.overallStatus())
        val replayed = JsonParser.parseString(transport.sent.last()).asJsonObject
        assertEquals(originalId, replayed.get("request_id").asString)
        assertEquals(originalBody, transport.sent.last())
        assertTrue(store.pending.isEmpty())
        assertEquals("t-9", store.tokens["SleepSessionRecord"])
    }

    @Test
    fun permissionDeniedStopsTypeOnceWithoutTokenOrEndlessRetry() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(granted = emptySet())
        val transport = FakeTransport()
        val iterator = ids()
        val first = engine(backend, store, transport, iterator).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("permission_denied", first.units.single().state)
        val body = JsonParser.parseString(transport.sent.single()).asJsonObject
        assertEquals("permission_denied", body.get("state").asString)
        assertFalse(body.has("records"))
        assertFalse(body.has("actual_start"))
        assertNull(store.tokens["SleepSessionRecord"])
        assertEquals(1, transport.sent.size)
        val second = engine(backend, store, transport, iterator).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("permission_denied", second.units.single().state)
        assertEquals(1, transport.sent.size)
    }

    @Test
    fun authRejectionStopsWithoutFallbackAndKeepsPending() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(reads = mutableMapOf("SleepSessionRecord" to TypeRead.Complete(listOf(sleepRecord))))
        val transport = FakeTransport()
        transport.script = { _, _ -> SendResult.AuthFailure(403, "forbidden") }
        val report = engine(backend, store, transport, ids()).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertTrue(report.authRejected)
        assertEquals("authorization_rejected", report.blockingReason)
        assertEquals("failed", report.overallStatus())
        assertEquals(1, transport.sent.size) // no legacy fallback, no confirm retry
        assertTrue(store.pending.isNotEmpty())
    }

    @Test
    fun partialReadUsesActualSubrangeAndNeverAdvancesDigest() = runBlocking {
        val store = MemoryStore()
        val actualStart = Instant.parse("2026-09-12T01:00:00Z")
        val actualEnd = Instant.parse("2026-09-12T07:00:00Z")
        val backend = FakeBackend(
            reads = mutableMapOf(
                "SleepSessionRecord" to TypeRead.Partial(listOf(sleepRecord), actualStart, actualEnd)
            )
        )
        val transport = FakeTransport()
        val report = engine(backend, store, transport, ids()).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals(1, report.counts["partial"])
        val body = JsonParser.parseString(transport.sent.single()).asJsonObject
        assertEquals("partial", body.get("state").asString)
        assertEquals("2026-09-12T01:00:00Z", body.get("actual_start").asString)
        assertEquals("2026-09-12T07:00:00Z", body.get("actual_end").asString)
        assertEquals("2026-09-12T00:00:00Z", body.get("start").asString)
        assertNull(store.windows.values.firstOrNull()?.lastGoodDigest)
    }

    @Test
    fun largeWindowIsPagedWithPersistedPagesAndFinalDigest() = runBlocking {
        val store = MemoryStore()
        val records = (1..1001).map { index ->
            JsonParser.parseString("""{"metadata":{"id":"r$index","clientRecordVersion":1,"dataOrigin":{"packageName":"test.writer"}},"count":$index,"startTime":"2026-09-12T01:00:00Z","endTime":"2026-09-12T01:01:00Z"}""")
        }
        val backend = FakeBackend(
            granted = setOf("android.permission.health.READ_STEPS"),
            reads = mutableMapOf("StepsRecord" to TypeRead.Complete(records)),
        )
        val pendingAtFirstSend = mutableListOf<Int>()
        val expectedDigest = listOf(
            CanonicalJson.windowDigest(records.take(1000)),
            CanonicalJson.windowDigest(records.drop(1000)),
        )
        val transport = FakeTransport()
        transport.script = { obj, _ ->
            pendingAtFirstSend.add(store.pending.size)
            val page = obj.getAsJsonObject("page")
            val number = page.get("number").asInt
            val total = page.get("total").asInt
            val digest = if (number == total) {
                com.example.watchdogbridge.data.hc2.CanonicalJson.sha256Hex(
                    CanonicalJson.canonical(
                        com.google.gson.JsonArray().apply {
                            add(expectedDigest[0]); add(expectedDigest[1])
                        }
                    )
                )
            } else null
            SendResult.Accepted(
                receipt = UUID.randomUUID().toString(),
                state = "page",
                digest = digest,
                counts = mapOf("stored" to obj.getAsJsonArray("records").size()),
                projection = "capture_only",
            )
        }
        val report = engine(backend, store, transport, ids()).sync(window, listOf("StepsRecord"), emptyList())
        assertEquals(2, transport.sent.size)
        val pages = transport.sent.map { JsonParser.parseString(it).asJsonObject }
        assertEquals(1, pages[0].getAsJsonObject("page").get("number").asInt)
        assertEquals(2, pages[1].getAsJsonObject("page").get("number").asInt)
        assertEquals(2, pages[1].getAsJsonObject("page").get("total").asInt)
        assertEquals(
            pages[0].getAsJsonObject("page").get("scan").asString,
            pages[1].getAsJsonObject("page").get("scan").asString,
        )
        assertNotEquals(pages[0].get("request_id").asString, pages[1].get("request_id").asString)
        assertEquals(1000, pages[0].getAsJsonArray("records").size())
        assertEquals(1, pages[1].getAsJsonArray("records").size())
        assertEquals("all pages spooled before first send", 2, pendingAtFirstSend.first())
        assertEquals(2, report.counts["complete"])
        assertNotNull(store.windows.values.first().lastGoodDigest)
        assertTrue(store.pending.isEmpty())
    }

    @Test
    fun stepsAggregateIsSeparateAndNeverTurnsFailureIntoZero() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(
            granted = setOf("android.permission.health.READ_STEPS"),
            aggregates = mutableMapOf(
                day2.start.toString() to AggregateRead.NoData("unavailable"),
            ),
        )
        backend.aggregates[window.start.toString()] = AggregateRead.Value(8050)
        val transport = FakeTransport()
        val report = engine(backend, store, transport, ids()).sync(window, listOf("StepsRecord"), listOf(window, day2))
        val bodies = transport.sent.map { JsonParser.parseString(it).asJsonObject }
        val aggregate = bodies.first { it.get("type").asString == "StepsAggregate" && it.has("records") }
        val row = aggregate.getAsJsonArray("records").single().asJsonObject
        assertEquals("all", row.get("origins").asString)
        assertEquals(8050, row.get("count").asInt)
        assertEquals("2026-09-12T00:00:00Z", row.get("startTime").asString)
        assertEquals("2026-09-13T00:00:00Z", row.get("endTime").asString)
        val unavailable = bodies.first { it.get("type").asString == "StepsAggregate" && it.get("state").asString == "unavailable" }
        assertFalse(unavailable.has("records"))
        assertEquals(1, report.units.count { it.type == "StepsAggregate" && it.state == "complete" })
        assertEquals(1, report.units.count { it.type == "StepsAggregate" && it.state == "unavailable" })
        assertTrue(bodies.none { it.has("records") && it.getAsJsonArray("records").any { row -> row.asJsonObject.get("count")?.asInt == 0 } })
        // A second run confirms the unchanged aggregate independently of intervals.
        val second = engine(backend, store, transport, ids()).sync(window, listOf("StepsRecord"), listOf(window, day2))
        val confirms = second.units.count { it.type == "StepsAggregate" && it.unchanged }
        assertEquals(1, confirms)
    }

    @Test
    fun changesFeedsOnlyForCoreTypes() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(
            granted = setOf("android.permission.health.READ_BLOOD_GLUCOSE"),
            reads = mutableMapOf("BloodGlucoseRecord" to TypeRead.Complete(listOf(sleepRecord))),
            tokenValue = "t-1",
        )
        val transport = FakeTransport()
        engine(backend, store, transport, ids()).sync(window, listOf("BloodGlucoseRecord"), emptyList())
        assertTrue(store.tokens.isEmpty())
        val coreStore = MemoryStore()
        val coreBackend = FakeBackend(
            reads = mutableMapOf("SleepSessionRecord" to TypeRead.Complete(listOf(sleepRecord))),
            tokenValue = "t-1",
        )
        val coreTransport = FakeTransport()
        engine(coreBackend, coreStore, coreTransport, ids()).sync(
            window, listOf("SleepSessionRecord"), emptyList()
        )
        assertTrue(coreStore.tokens.containsKey("SleepSessionRecord"))
        assertEquals("t-1-next", coreStore.tokens["SleepSessionRecord"])
    }

    @Test
    fun changesTokenIsAcquiredBeforeBoundedReadAndDrainedAfterAcceptance() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(
            reads = mutableMapOf("SleepSessionRecord" to TypeRead.Complete(listOf(sleepRecord))),
            tokenValue = "t-1",
        )
        val transport = FakeTransport()
        engine(backend, store, transport, ids()).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals(listOf("token:SleepSessionRecord", "read:SleepSessionRecord", "drain:SleepSessionRecord"), backend.events)
    }

    @Test
    fun failedUploadReplaysIdenticalRequestAfterRestart() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(reads = mutableMapOf("SleepSessionRecord" to TypeRead.Complete(listOf(sleepRecord))))
        val transport = FakeTransport()
        transport.script = { _, _ -> SendResult.Retryable(503, "retry") }
        engine(backend, store, transport, ids()).sync(window, listOf("SleepSessionRecord"), emptyList())
        val pending = store.pending.values.single()
        val firstBody = transport.sent.last()

        transport.script = null
        val nextIds = ids()
        val report = engine(backend, store, transport, nextIds).sync(window, listOf("SleepSessionRecord"), emptyList())
        assertEquals("succeeded", report.overallStatus())
        assertEquals(firstBody, transport.sent.last())
        assertEquals(pending.requestId, JsonParser.parseString(transport.sent.last()).asJsonObject.get("request_id").asString)
        assertTrue(store.pending.isEmpty())
    }

    private inner class StreamingHeartRateBackend(
        private val store: MemoryStore,
        private val totalRecords: Int = 40_000,
        private val pageSize: Int = 1000,
    ) : Hc2Backend {
        override val deviceId = "phone-1"
        override val epoch = "store-A"
        var maxRecordsPerCallback = 0
        var pagesEmitted = 0
        var readCalls = 0
        var spooledBeforeNextRead = true
        override suspend fun grantedPermissions(): Set<String> =
            setOf("android.permission.health.READ_HEART_RATE")
        override suspend fun readRecordsBounded(
            type: String,
            start: Instant,
            end: Instant,
            onPage: suspend (List<JsonElement>) -> Unit,
        ): TypeRead {
            require(type == "HeartRateRecord")
            readCalls++
            var emitted = 0
            while (emitted < totalRecords) {
                if (pagesEmitted > 0 && store.spool.size < pagesEmitted) {
                    // Every earlier page must already be durably spooled before the next read.
                    spooledBeforeNextRead = false
                }
                val size = minOf(pageSize, totalRecords - emitted)
                val page = ArrayList<JsonElement>(size)
                for (index in emitted until emitted + size) {
                    page.add(heartRateRecord(index))
                }
                maxRecordsPerCallback = maxOf(maxRecordsPerCallback, page.size)
                pagesEmitted++
                onPage(page)
                if (store.spool.size < pagesEmitted) spooledBeforeNextRead = false
                emitted += size
            }
            return TypeRead.Streamed(recordCount = totalRecords, pageCount = pagesEmitted)
        }
        override suspend fun aggregateSteps(start: Instant, end: Instant): AggregateRead = AggregateRead.Value(0)
        override suspend fun changesToken(type: String): String? = null
        override suspend fun drainChanges(type: String, token: String): ChangesDrain =
            ChangesDrain(emptyList(), emptyList(), token, false)
    }

    private fun heartRateRecord(index: Int): JsonElement = JsonObject().apply {
        add("metadata", JsonObject().apply { addProperty("id", "hr-%05d".format(index)) })
        addProperty("bpm", 60 + (index % 40))
    }

    @Test
    fun denseThirtyOneDayHeartRateWindowIsReadStoredAndSentInBoundedMemory() = runBlocking {
        val store = MemoryStore()
        val backend = StreamingHeartRateBackend(store)
        val longWindow = Window(
            Instant.parse("2026-11-07T00:00:00Z"),
            Instant.parse("2026-12-08T00:00:00Z"),
        )
        val windowKey = "HeartRateRecord|${longWindow.startIso}|${longWindow.endIso}"
        val pageSummaries = mutableListOf<Triple<Int, Int, Int>>() // number, total, recordCount
        val scans = mutableSetOf<String>()
        val requestIds = mutableSetOf<String>()
        var pendingAtFirstSend = -1
        var maxRecordsInSentPage = 0
        var sends = 0
        val recordHashes = mutableListOf<String>()
        val recordIds = mutableSetOf<String>()
        val replayEvents = mutableListOf<String>()
        var failAllSends = true
        var recordReplayEvents = false

        val transport = object : Hc2Transport {
            override suspend fun sendUnit(canonicalBody: String): SendResult {
                if (pendingAtFirstSend < 0) pendingAtFirstSend = store.pending.size
                if (recordReplayEvents) replayEvents.add("send")
                sends++
                val obj = JsonParser.parseString(canonicalBody).asJsonObject
                assertEquals("HeartRateRecord", obj.get("type").asString)
                val page = obj.getAsJsonObject("page")
                val number = page.get("number").asInt
                val total = page.get("total").asInt
                if (failAllSends) return SendResult.Retryable(503, "busy")
                scans.add(page.get("scan").asString)
                requestIds.add(obj.get("request_id").asString)
                val records = obj.getAsJsonArray("records")
                maxRecordsInSentPage = maxOf(maxRecordsInSentPage, records.size())
                pageSummaries.add(Triple(number, total, records.size()))
                records.forEach { record ->
                    recordIds.add(Hc2Json.recordId(record))
                    recordHashes.add(CanonicalJson.sha256Hex(CanonicalJson.canonical(record)))
                }
                val digest = if (number == total) {
                    val array = JsonArray()
                    recordHashes.sorted().forEach { array.add(it) }
                    CanonicalJson.sha256Hex(CanonicalJson.canonical(array))
                } else {
                    null
                }
                return SendResult.Accepted(
                    receipt = "hr-receipt-$number",
                    state = "page",
                    digest = digest,
                    counts = mapOf("stored" to records.size()),
                    projection = "capture_only",
                )
            }
        }

        // First run persists all 40 page units before sending; the first upload is
        // retryable so the run stops with all 40 page units pending.
        val first = engine(backend, store, transport, ids()).sync(
            longWindow, listOf("HeartRateRecord"), emptyList()
        )
        assertEquals("upload_retry_pending", first.blockingReason)
        assertEquals(40, pendingAtFirstSend)
        assertEquals(40, store.pending.size)
        assertEquals(0, first.counts["complete"] ?: 0)
        assertEquals(1000, backend.maxRecordsPerCallback)
        assertEquals(40, backend.pagesEmitted)
        assertEquals(1, backend.readCalls)
        assertTrue("each page must be spooled before the next read", backend.spooledBeforeNextRead)
        assertEquals(0, store.allPendingCalls)

        // Spool page bodies were materialised strictly one at a time: each get is
        // followed by its delete before the next get.
        val readsAndDeletes = store.spoolEvents.filter { it.startsWith("get:") || it.startsWith("delete:") }
        assertEquals(80, readsAndDeletes.size)
        for (index in readsAndDeletes.indices step 2) {
            val get = readsAndDeletes[index]
            val delete = readsAndDeletes[index + 1]
            assertEquals("get:", get.take(4))
            assertEquals("delete:" + get.removePrefix("get:"), delete)
        }

        // Second run replays the persisted 40-page scan one body at a time, without
        // re-reading the provider and without ever calling allPending().
        failAllSends = false
        recordReplayEvents = true
        store.pendingLoadListener = { replayEvents.add("load") }
        store.pendingLoads.clear()
        sends = 0
        val replayReport = engine(backend, store, transport, ids()).sync(
            longWindow, listOf("HeartRateRecord"), emptyList()
        )

        assertEquals(0, store.allPendingCalls)
        assertEquals("complete pending scan must replay without re-reading", 1, backend.readCalls)
        assertEquals(40, store.pendingLoads.size)
        assertEquals(80, replayEvents.size)
        for (index in replayEvents.indices step 2) {
            assertEquals("load", replayEvents[index])
            assertEquals("send", replayEvents[index + 1])
        }
        assertEquals(40, sends)
        assertEquals(40, pageSummaries.size)
        assertEquals(1000, maxRecordsInSentPage)
        assertEquals((1..40).toList(), pageSummaries.map { it.first })
        assertTrue(pageSummaries.all { it.second == 40 })
        assertEquals(40_000, pageSummaries.sumOf { it.third })
        assertEquals(1, scans.size)
        assertEquals(40, requestIds.size)
        assertEquals(40_000, recordIds.size)
        assertEquals(40_000, recordHashes.size)

        // Digest behaviour unchanged: the server digest from the last page is the
        // window-digest of all 40,000 records and is stored on the window state.
        val expectedDigest = CanonicalJson.sha256Hex(
            CanonicalJson.canonical(
                JsonArray().apply { recordHashes.sorted().forEach { add(it) } }
            )
        )
        assertEquals(expectedDigest, store.windows[windowKey]?.lastGoodDigest)
        assertEquals("succeeded", replayReport.overallStatus())
        assertEquals(40, replayReport.counts["complete"])
        assertEquals(40, replayReport.receipts.size)
        assertTrue(store.pending.isEmpty())
        assertTrue(store.spool.isEmpty())
    }

    @Test
    fun unreadableTypeIsReportedFailedWhileOtherTypesComplete() = runBlocking {
        val modes = listOf("throw", "failed", "permission_denied")
        for (mode in modes) {
            val store = MemoryStore()
            val backend = FakeBackend(
                granted = setOf(
                    "android.permission.health.READ_SLEEP",
                    "android.permission.health.READ_NUTRITION",
                ),
                reads = mutableMapOf(
                    "SleepSessionRecord" to TypeRead.Complete(listOf(sleepRecord)),
                    "NutritionRecord" to TypeRead.NoData(
                        if (mode == "permission_denied") "permission_denied" else "failed"
                    ),
                ),
                throwType = if (mode == "throw") "NutritionRecord" else null,
                throwError = OutOfMemoryError("oom"),
            )
            val transport = FakeTransport()
            val report = engine(backend, store, transport, ids()).sync(
                window, listOf("SleepSessionRecord", "NutritionRecord"), emptyList()
            )

            assertTrue(
                "$mode: the other requested type must still finish",
                report.units.any { it.type == "SleepSessionRecord" && it.state == "complete" },
            )
            assertTrue(
                "$mode: failing type must be reported failed",
                report.units.any {
                    it.type == "NutritionRecord" &&
                        it.state == if (mode == "permission_denied") "permission_denied" else "failed"
                },
            )
            assertEquals("failed_types=NutritionRecord:1", report.failedTypesReason())
            assertEquals("partial", report.overallStatus())
            assertNull(
                "$mode: a failed read must never advance the last-good digest",
                store.windows["NutritionRecord|${window.startIso}|${window.endIso}"]?.lastGoodDigest,
            )
            val nutritionBody = transport.sent
                .map { JsonParser.parseString(it).asJsonObject }
                .first { it.get("type").asString == "NutritionRecord" }
            assertFalse("$mode: failure must not carry records/zero/deletes", nutritionBody.has("records"))
            assertNotEquals("complete", nutritionBody.get("state").asString)
            assertTrue("$mode: no pending work must remain", store.pending.isEmpty())
            assertEquals("$mode: no spool must remain", 0, store.spool.size)
        }
    }

    private suspend fun seedIncompletePageScan(store: MemoryStore, windowKey: String, window: Window) {
        store.putWindow(
            Hc2WindowState(
                key = windowKey,
                type = "HeartRateRecord",
                startIso = window.startIso,
                endIso = window.endIso,
                lastGoodDigest = "stale-digest",
                lastGoodAt = 5,
                lastState = "complete",
            )
        )
        for (number in 1..4) {
            store.putPending(
                Hc2PendingUnit(
                    requestId = "stale-page-$number",
                    type = "HeartRateRecord",
                    kind = "page",
                    windowKey = windowKey,
                    bodyJson = "{}",
                    recordCount = 1000,
                    scan = "partial-scan",
                    pageNo = number,
                    pageTotal = 6,
                    createdAt = number.toLong(),
                )
            )
        }
    }

    private fun fixedDigestTransport(digest: String): Hc2Transport = object : Hc2Transport {
        override suspend fun sendUnit(canonicalBody: String): SendResult {
            val obj = JsonParser.parseString(canonicalBody).asJsonObject
            val page = obj.getAsJsonObject("page")
            val number = page.get("number").asInt
            val total = page.get("total").asInt
            val records = obj.getAsJsonArray("records")
            return SendResult.Accepted(
                receipt = "receipt-$number",
                state = "page",
                digest = if (number == total) digest else null,
                counts = mapOf("stored" to records.size()),
                projection = "capture_only",
            )
        }
    }

    @Test
    fun interruptedStreamedPagePersistCleansPartialPagesAndRereadsWindow() = runBlocking {
        val store = MemoryStore()
        val window = Window(
            Instant.parse("2026-11-07T00:00:00Z"),
            Instant.parse("2026-11-08T00:00:00Z"),
        )
        val windowKey = "HeartRateRecord|${window.startIso}|${window.endIso}"
        val backend = StreamingHeartRateBackend(store, totalRecords = 6_000)
        // Cancellation (the 10-minute Worker cancel this PR targets) mid page-body persist.
        store.failPendingPageNo = 5
        store.failPendingError = CancellationException("cancelled mid-persist")
        var thrown: Throwable? = null
        try {
            engine(backend, store, FakeTransport(), ids()).sync(
                window, listOf("HeartRateRecord"), emptyList()
            )
        } catch (error: Throwable) {
            thrown = error
        }
        assertTrue(thrown is CancellationException)
        assertEquals("no partial page units may remain", 0, store.pending.size)
        assertTrue("raw spool must be dropped", store.spool.isEmpty())
        assertNull("no window state may be marked complete", store.windows[windowKey])

        // The next sync re-reads the whole window and stores all 6 pages before acking complete.
        store.failPendingPageNo = null
        val freshBackend = StreamingHeartRateBackend(store, totalRecords = 6_000)
        val report = engine(freshBackend, store, fixedDigestTransport("window-digest-6-pages"), ids()).sync(
            window, listOf("HeartRateRecord"), emptyList()
        )
        assertEquals(1, freshBackend.readCalls)
        assertEquals(6, freshBackend.pagesEmitted)
        assertEquals("succeeded", report.overallStatus())
        assertEquals(6, report.counts["complete"])
        assertEquals(6, report.units.count { it.type == "HeartRateRecord" && it.state == "complete" })
        assertTrue(store.pending.isEmpty())
        assertEquals("window-digest-6-pages", store.windows[windowKey]?.lastGoodDigest)
    }

    @Test
    fun incompletePersistedPageScanIsNeverReplayedAsComplete() = runBlocking {
        val window = Window(
            Instant.parse("2026-11-07T00:00:00Z"),
            Instant.parse("2026-11-08T00:00:00Z"),
        )
        val windowKey = "HeartRateRecord|${window.startIso}|${window.endIso}"

        // A crash can leave k < N page units with no cleanup; replay must not treat them as the window.
        val store = MemoryStore()
        seedIncompletePageScan(store, windowKey, window)
        val reuseTransport = FakeTransport()
        val failingBackend = FakeBackend(
            granted = setOf("android.permission.health.READ_HEART_RATE"),
            reads = mutableMapOf("HeartRateRecord" to TypeRead.NoData("failed")),
        )
        val failed = engine(failingBackend, store, reuseTransport, ids()).sync(
            window, listOf("HeartRateRecord"), emptyList()
        )
        assertEquals(
            "incomplete scan must be dropped and re-read instead of replayed as complete",
            listOf("read:HeartRateRecord"),
            failingBackend.events,
        )
        assertTrue("stale page bodies must never be sent", reuseTransport.sent.none { it == "{}" })
        assertEquals(0, failed.counts["complete"] ?: 0)
        assertEquals(1, failed.units.count { it.type == "HeartRateRecord" && it.state == "failed" })
        assertEquals("failed", failed.overallStatus())
        assertEquals("failed_types=HeartRateRecord:1", failed.failedTypesReason())
        assertTrue(store.pending.isEmpty())
        assertNull("stale baseline of an incomplete scan must be cleared", store.windows[windowKey]?.lastGoodDigest)
        assertNotEquals("complete", store.windows[windowKey]?.lastState)

        // When the re-read succeeds, all N pages are stored and the window becomes complete.
        val store2 = MemoryStore()
        seedIncompletePageScan(store2, windowKey, window)
        val backend = StreamingHeartRateBackend(store2, totalRecords = 6_000)
        val report = engine(backend, store2, fixedDigestTransport("window-digest-6-pages"), ids()).sync(
            window, listOf("HeartRateRecord"), emptyList()
        )
        assertEquals(1, backend.readCalls)
        assertEquals(6, backend.pagesEmitted)
        assertEquals("succeeded", report.overallStatus())
        assertEquals(6, report.counts["complete"])
        assertTrue(store2.pending.isEmpty())
        assertEquals("window-digest-6-pages", store2.windows[windowKey]?.lastGoodDigest)
    }

    @Test
    fun ownExportedNutritionDeletionIsFilteredFromHc2DeleteUpload() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(
            granted = setOf("android.permission.health.READ_NUTRITION"),
            reads = mutableMapOf("NutritionRecord" to TypeRead.Complete(emptyList())),
            drain = { _, token -> ChangesDrain(emptyList(), listOf("hc-own", "hc-foreign"), "$token-next", false) },
        )
        val transport = FakeTransport()
        val report = engine(
            backend, store, transport, ids(),
            ownedRecordFilter = { ids -> ids.filter { it == "hc-own" }.toSet() },
        ).sync(window, listOf("NutritionRecord"), emptyList())
        assertEquals("succeeded", report.overallStatus())
        assertEquals(2, transport.sent.size)
        val deleteBody = JsonParser.parseString(transport.sent.last()).asJsonObject
        val deleted = deleteBody.getAsJsonArray("records").map {
            it.asJsonObject.get("delete").asString
        }
        assertEquals(
            "a phone deletion of our own exported record must not be uploaded as a ContextKernel withdrawal",
            listOf("hc-foreign"),
            deleted,
        )
        assertEquals("t-1-next", store.tokens["NutritionRecord"])
    }

    @Test
    fun ownOnlyNutritionDeletionsAdvanceCursorWithoutUploadingDeletes() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(
            granted = setOf("android.permission.health.READ_NUTRITION"),
            reads = mutableMapOf("NutritionRecord" to TypeRead.Complete(emptyList())),
            drain = { _, token -> ChangesDrain(emptyList(), listOf("hc-own-1", "hc-own-2"), "$token-next", false) },
        )
        val transport = FakeTransport()
        val report = engine(
            backend, store, transport, ids(),
            ownedRecordFilter = { ids -> ids.toSet() },
        ).sync(window, listOf("NutritionRecord"), emptyList())
        assertEquals("succeeded", report.overallStatus())
        assertEquals("no delete unit for own records", 1, transport.sent.size)
        // Cursor still advances once only own deletions were drained.
        assertEquals("t-1-next", store.tokens["NutritionRecord"])
    }

    @Test
    fun ownedFilterFailureFailsClosedAndKeepsChangesPlace() = runBlocking {
        val store = MemoryStore()
        val backend = FakeBackend(
            granted = setOf("android.permission.health.READ_NUTRITION"),
            reads = mutableMapOf("NutritionRecord" to TypeRead.Complete(emptyList())),
            drain = { _, token -> ChangesDrain(emptyList(), listOf("hc-own"), "$token-next", false) },
        )
        val transport = FakeTransport()
        val report = engine(
            backend, store, transport, ids(),
            ownedRecordFilter = { throw IllegalStateException("lookup unavailable") },
        ).sync(window, listOf("NutritionRecord"), emptyList())
        assertEquals("succeeded", report.overallStatus())
        assertEquals("no delete upload when own-record lookup fails", 1, transport.sent.size)
        // Token stays at the pre-drain position so the deletion is reconsidered next run.
        assertEquals("t-1", store.tokens["NutritionRecord"])
    }
}
