package com.example.watchdogbridge

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.watchdogbridge.data.hc2.AGGREGATE_TYPE
import com.example.watchdogbridge.data.hc2.AckWindow
import com.example.watchdogbridge.data.hc2.DayWindow
import com.example.watchdogbridge.data.hc2.HC2_RECORD_TYPES
import com.example.watchdogbridge.data.hc2.Hc2Json
import com.example.watchdogbridge.data.hc2.RemoteProgress
import com.example.watchdogbridge.data.hc2.RemoteProgressStore
import com.example.watchdogbridge.data.hc2.RemoteRangeOrchestrator
import com.example.watchdogbridge.data.hc2.SyncReport
import com.example.watchdogbridge.data.hc2.UnitSummary
import com.example.watchdogbridge.data.hc2.firstUnfinishedWindowIndex
import com.example.watchdogbridge.data.hc2.planDayWindows
import com.example.watchdogbridge.data.hc2.resolveRequestedTypes
import com.example.watchdogbridge.network.RemoteSyncInput
import com.example.watchdogbridge.network.RemoteSyncRequest
import com.example.watchdogbridge.worker.WorkerUtil
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.URLDecoder
import java.time.Instant
import java.time.LocalDate

/** Guards dated/typed/full remote sync reporting, forwarding, resume and ack shape. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteSyncTest {
    private class MemoryProgressStore : RemoteProgressStore {
        var raw: String? = null
        override fun load(): RemoteProgress = RemoteProgress.parse(raw)
        override fun save(progress: RemoteProgress) {
            raw = progress.toJson()
        }
        override fun clear() {
            raw = null
        }
    }

    private fun report(
        receipts: List<String> = listOf("00000000-0000-0000-0000-000000000001"),
        count: Int = 3,
        type: String = "NutritionRecord",
        blocking: String? = null,
        counts: Map<String, Int> = mapOf("complete" to 1, "units" to 1),
        authRejected: Boolean = false,
    ): SyncReport {
        val at = Instant.parse("2026-03-06T03:00:00Z")
        val units = if (blocking != null) emptyList() else listOf(
            UnitSummary(type, "complete", count, receipts.firstOrNull(), false)
        )
        return SyncReport(at, at, units, counts, authRejected, blocking, receipts)
    }

    @Test
    fun pollUrlReportsDatedTypesAndFullCapabilities() {
        val url = RemoteSyncRequest.pollUrl("https://kernel.example/", "phone-1")
        assertTrue(url.contains("v2/bridge/sync-requests/next"))
        assertTrue(url.contains("device=phone-1"))
        assertTrue(url.contains("capabilities="))
        val decoded = URLDecoder.decode(url, "UTF-8")
        assertTrue("capabilities tokens must be reported", decoded.contains("capabilities=date_range,record_types,full_read"))
        assertEquals(listOf("date_range", "record_types", "full_read"), RemoteSyncRequest.CAPABILITIES)
    }

    @Test
    fun parsesDatedRequestAndForwardsEveryFieldIntoWorkerInput() {
        val body = """
            {"request":{"id":"req-1","kind":"sync","claim_token":"tok-1",
            "lookback":"requested","start_date":"2026-03-05","end_date":"2026-03-06",
            "types":["NutritionRecord"],"full":true,"claim_attempt":2,"resumed":true}}
        """.trimIndent()
        val request = RemoteSyncRequest.parsePoll(body)
        assertNotNull(request)
        request!!
        assertEquals("req-1", request.id)
        assertEquals("tok-1", request.claimToken)
        assertEquals("requested", request.lookback)
        assertEquals("2026-03-05", request.startDate)
        assertEquals("2026-03-06", request.endDate)
        assertEquals(listOf("NutritionRecord"), request.types)
        assertTrue(request.full)
        assertEquals(2, request.claimAttempt)
        assertTrue(request.resumed)

        val context = ApplicationProvider.getApplicationContext<Application>()
        val data = WorkerUtil.remoteInput(request)
        val input = RemoteSyncInput.fromMap(data.keyValueMap)
        assertEquals("req-1", input.requestId)
        assertEquals("tok-1", input.claimToken)
        assertEquals("requested", input.lookback)
        assertEquals("2026-03-05", input.startDate)
        assertEquals("2026-03-06", input.endDate)
        assertEquals(listOf("NutritionRecord"), input.types)
        assertTrue(input.full)
        assertEquals(2, input.claimAttempt)
        assertTrue(input.resumed)
        assertEquals(listOf("NutritionRecord"), resolveRequestedTypes(input.types))
        assertNotNull(context)
    }

    @Test
    fun configuredLookbackRequestKeepsDefaultsAndFullConfiguredTypes() {
        val parsed = RemoteSyncRequest.parsePoll(
            """
            {"request":{"id":"req-2","kind":"sync","claim_token":"tok-2",
            "lookback":"configured","start_date":null,"end_date":null,
            "types":null,"full":false,"claim_attempt":1,"resumed":false}}
            """.trimIndent()
        )
        assertNotNull(parsed)
        parsed!!
        assertEquals("configured", parsed.lookback)
        assertNull(parsed.startDate)
        assertNull(parsed.endDate)
        assertNull(parsed.types)
        assertFalse(parsed.full)
        assertEquals(1, parsed.claimAttempt)
        assertFalse(parsed.resumed)
        val input = RemoteSyncInput.fromMap(WorkerUtil.remoteInput(parsed).keyValueMap)
        assertEquals("configured", input.lookback)
        assertNull(input.startDate)
        assertNull(input.endDate)
        assertNull(input.types)
        assertFalse(input.full)
        assertEquals(1, input.claimAttempt)
        assertFalse(input.resumed)
        assertEquals(HC2_RECORD_TYPES, resolveRequestedTypes(input.types))
        assertNull(RemoteSyncRequest.parsePoll("""{"request":null}"""))
    }

    @Test
    fun requestedTypesAreRestrictedToKnownRecordTypes() {
        assertEquals(
            listOf("NutritionRecord"),
            resolveRequestedTypes(listOf("NutritionRecord", "NotARecordType", "NutritionRecord")),
        )
        assertEquals(
            listOf("WeightRecord", "NutritionRecord"),
            resolveRequestedTypes(listOf("WeightRecord", "NutritionRecord")),
        )
        assertTrue(resolveRequestedTypes(listOf("DoesNotExist")).isEmpty())
        assertEquals(HC2_RECORD_TYPES, resolveRequestedTypes(null))
        assertFalse(AGGREGATE_TYPE in resolveRequestedTypes(listOf("NutritionRecord")))
    }

    @Test
    fun dateRangePlansAscendingInclusiveWindows() {
        val windows = planDayWindows(LocalDate.parse("2026-03-05"), LocalDate.parse("2026-03-06"))
        assertEquals(listOf(DayWindow(LocalDate.parse("2026-03-05"), LocalDate.parse("2026-03-06"))), windows)
        val longRange = planDayWindows(LocalDate.parse("2026-01-01"), LocalDate.parse("2026-03-15"))
        assertTrue(longRange.size > 2)
        assertEquals("2026-01-01", longRange.first().startDate)
        assertEquals("2026-03-15", longRange.last().endDate)
        for (index in 1 until longRange.size) {
            assertTrue(longRange[index].start.isAfter(longRange[index - 1].end))
        }
        assertTrue(longRange.all { java.time.temporal.ChronoUnit.DAYS.between(it.start, it.end) + 1 <= 31 })
    }

    @Test
    fun resumedRangeContinuesFromFirstUnfinishedWindowWithPersistedProgress() = runBlocking {
        val store = MemoryProgressStore()
        val orchestrator = RemoteRangeOrchestrator(store)
        val start = LocalDate.parse("2026-01-01")
        val end = LocalDate.parse("2026-03-15")
        val planned = planDayWindows(start, end)
        val firstCalls = mutableListOf<String>()
        // First attempt completes window 1, then is interrupted on window 2.
        val first = orchestrator.run("req-resume", start, end, resumed = false) { window ->
            firstCalls.add(window.startDate)
            if (firstCalls.size == 1) {
                report(count = 5)
            } else {
                report(blocking = "upload_retry_pending", counts = mapOf("failed" to 0))
            }
        }
        assertEquals(planned.take(2).map { it.startDate }, firstCalls)
        assertFalse(first.complete)
        assertEquals(1, first.windows.size)
        assertEquals(
            listOf(AckWindow(planned.first().startDate, planned.first().endDate, 5)),
            first.windows,
        )
        assertEquals("2026-01-01", first.readStartDate)
        assertEquals(planned.first().endDate, first.readEndDate)
        // Persisted progress survives as JSON and names the first unfinished index.
        val persisted = RemoteProgress.parse(store.raw)
        assertEquals("req-resume", persisted.requestId)
        assertEquals(1, firstUnfinishedWindowIndex(planned, persisted.windows))

        val resumedCalls = mutableListOf<String>()
        val resumed = orchestrator.run("req-resume", start, end, resumed = true) { window ->
            resumedCalls.add(window.startDate)
            report(count = 2)
        }
        assertEquals(planned.drop(1).map { it.startDate }, resumedCalls)
        assertTrue(resumed.complete)
        assertEquals(planned.size, resumed.windows.size)
        assertEquals(planned.map { it.startDate }, resumed.windows.map { it.startDate })
        assertEquals("2026-01-01", resumed.readStartDate)
        assertEquals("2026-03-15", resumed.readEndDate)
        assertEquals(5 + (planned.size - 1) * 2, resumed.windows.sumOf { it.count })
        assertTrue(resumed.windows.zipWithNext().all { (a, b) -> a.endDate < b.startDate })
    }

    @Test
    fun resultAckCarriesReadRangeAndExactWindowShape() {
        val outcome = Hc2Json.outcome(
            report = report(),
            unchanged = false,
            blockingReason = null,
            readStartDate = "2026-03-05",
            readEndDate = "2026-03-06",
            windows = listOf(
                AckWindow("2026-03-05", "2026-03-05", 2),
                AckWindow("2026-03-06", "2026-03-06", 3),
            ),
        )
        assertEquals("2026-03-05", outcome.get("read_start_date").asString)
        assertEquals("2026-03-06", outcome.get("read_end_date").asString)
        val windows = outcome.getAsJsonArray("windows")
        assertEquals(2, windows.size())
        for (element in windows) {
            val window = element.asJsonObject
            assertEquals(setOf("start_date", "end_date", "count"), window.keySet())
        }
        assertEquals("2026-03-05", windows[0].asJsonObject.get("start_date").asString)
        assertEquals("2026-03-05", windows[0].asJsonObject.get("end_date").asString)
        assertEquals(2, windows[0].asJsonObject.get("count").asInt)
        assertEquals(3, windows[1].asJsonObject.get("count").asInt)

        val configured = Hc2Json.outcome(report(), false, null)
        assertFalse(configured.has("read_start_date"))
        assertFalse(configured.has("read_end_date"))
        assertFalse(configured.has("windows"))
    }

    @Test
    fun persistedProgressRoundTripsWindowsAndReceipts() {
        val progress = RemoteProgress(
            requestId = "req-9",
            windows = listOf(AckWindow("2026-03-05", "2026-03-05", 4)),
            receipts = listOf("00000000-0000-0000-0000-000000000009"),
        )
        val parsed = RemoteProgress.parse(progress.toJson())
        assertEquals(progress, parsed)
        val json = JsonParser.parseString(progress.toJson()).asJsonObject
        val window = json.getAsJsonArray("windows").single().asJsonObject
        assertEquals(setOf("start_date", "end_date", "count"), window.keySet())
    }
}
