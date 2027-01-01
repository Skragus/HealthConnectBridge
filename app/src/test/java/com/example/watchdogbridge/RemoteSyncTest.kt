package com.example.watchdogbridge

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.watchdogbridge.data.hc2.AGGREGATE_TYPE
import com.example.watchdogbridge.data.hc2.AckWindow
import com.example.watchdogbridge.data.hc2.DayWindow
import com.example.watchdogbridge.data.hc2.HC2_RECORD_TYPES
import com.example.watchdogbridge.data.hc2.Hc2Json
import com.example.watchdogbridge.data.hc2.Hc2SyncRunner
import com.example.watchdogbridge.data.hc2.RemoteProgress
import com.example.watchdogbridge.data.hc2.RemoteProgressStore
import com.example.watchdogbridge.data.hc2.RemoteRangeOrchestrator
import com.example.watchdogbridge.data.hc2.SyncReport
import com.example.watchdogbridge.data.hc2.UnitSummary
import com.example.watchdogbridge.data.hc2.firstUnfinishedWindowIndex
import com.example.watchdogbridge.data.hc2.planDayWindows
import com.example.watchdogbridge.data.hc2.resolveRequestedTypes
import com.example.watchdogbridge.network.RemoteDateRange
import com.example.watchdogbridge.network.RemoteSyncInput
import com.example.watchdogbridge.network.RemoteSyncRequest
import com.example.watchdogbridge.worker.WorkerUtil
import com.google.gson.JsonParser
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
        // First attempt completes window 1, is interrupted on window 2, and
        // still reads the remaining windows like the legacy loop.
        val first = orchestrator.run("req-resume", start, end, resumed = false) { window ->
            firstCalls.add(window.startDate)
            if (firstCalls.size == 2) {
                report(blocking = "upload_retry_pending", counts = mapOf("failed" to 0))
            } else {
                report(count = 5)
            }
        }
        assertEquals(planned.map { it.startDate }, firstCalls)
        assertFalse(first.complete)
        assertEquals(planned.size - 1, first.windows.size)
        assertEquals(planned.first().startDate, first.windows.first().startDate)
        assertEquals(planned.first().endDate, first.windows.first().endDate)
        assertTrue(first.windows.none { it.startDate == planned[1].startDate })
        assertEquals("2026-01-01", first.readStartDate)
        assertEquals("2026-03-15", first.readEndDate)
        // Persisted progress survives as JSON and names the first unfinished index.
        val persisted = RemoteProgress.parse(store.raw)
        assertEquals("req-resume", persisted.requestId)
        assertEquals(1, firstUnfinishedWindowIndex(planned, persisted.windows))

        val resumedCalls = mutableListOf<String>()
        val resumed = orchestrator.run("req-resume", start, end, resumed = true) { window ->
            resumedCalls.add(window.startDate)
            report(count = 2)
        }
        assertEquals(listOf(planned[1].startDate), resumedCalls)
        assertTrue(resumed.complete)
        assertEquals(planned.size, resumed.windows.size)
        assertEquals(planned.map { it.startDate }, resumed.windows.map { it.startDate })
        assertEquals("2026-01-01", resumed.readStartDate)
        assertEquals("2026-03-15", resumed.readEndDate)
        assertEquals(5 + 2 + (planned.size - 2) * 5, resumed.windows.sumOf { it.count })
        assertEquals(2, resumed.windows.first { it.startDate == planned[1].startDate }.count)
        assertTrue(resumed.windows.zipWithNext().all { (a, b) -> a.endDate < b.startDate })
    }

    @Test
    fun configuredLookbackRemoteRequestUsesLegacyAckWithoutDatedFields() {
        val parsed = RemoteSyncRequest.parsePoll(
            """
            {"request":{"id":"req-cfg","kind":"sync","claim_token":"tok-cfg",
            "lookback":"configured","start_date":null,"end_date":null,
            "types":["NutritionRecord"],"full":false,"claim_attempt":1,"resumed":false}}
            """.trimIndent()
        )
        assertNotNull(parsed)
        parsed!!
        val input = RemoteSyncInput.fromMap(WorkerUtil.remoteInput(parsed).keyValueMap)
        assertFalse("configured lookback must not use the dated range path", input.isDated())
        assertEquals("configured", input.lookback)

        val ack = Hc2SyncRunner.buildRemoteAck("phone-1", "tok-cfg", report(), range = null)
        assertEquals("succeeded", ack.status)
        assertNull(ack.blockingReason)
        val body = JsonParser.parseString(ack.bodyJson).asJsonObject
        assertEquals("phone-1", body.get("device").asString)
        assertEquals("tok-cfg", body.get("claim_token").asString)
        assertEquals("succeeded", body.get("status").asString)
        val outcome = body.getAsJsonObject("outcome")
        assertFalse(outcome.has("read_start_date"))
        assertFalse(outcome.has("read_end_date"))
        assertFalse(outcome.has("windows"))
        assertFalse(outcome.has("blocking_reason"))

        val failedReport = report(blocking = "upload_retry_pending", counts = mapOf("units" to 0))
        val failedAck = Hc2SyncRunner.buildRemoteAck("phone-1", "tok-cfg", failedReport, range = null)
        assertEquals(failedReport.overallStatus(), failedAck.status)
        assertEquals("upload_retry_pending", failedAck.blockingReason)
        val failedOutcome = JsonParser.parseString(failedAck.bodyJson).asJsonObject.getAsJsonObject("outcome")
        assertFalse(failedOutcome.has("read_start_date"))
        assertFalse(failedOutcome.has("windows"))
        assertEquals("upload_retry_pending", failedOutcome.get("blocking_reason").asString)
    }

    @Test
    fun datedRemoteAckAssemblesStatusAndReadRange() {
        val completeRange = Hc2SyncRunner.RemoteRangeOutcome(
            requestedStartDate = "2026-03-05",
            requestedEndDate = "2026-03-06",
            readStartDate = "2026-03-05",
            readEndDate = "2026-03-06",
            windows = listOf(AckWindow("2026-03-05", "2026-03-06", 3)),
            complete = true,
            receipts = listOf("00000000-0000-0000-0000-000000000001"),
        )
        val success = Hc2SyncRunner.buildRemoteAck("phone-1", "claim-1", report(), completeRange)
        assertEquals("succeeded", success.status)
        assertNull(success.blockingReason)
        val successOutcome = JsonParser.parseString(success.bodyJson).asJsonObject.getAsJsonObject("outcome")
        assertEquals("2026-03-05", successOutcome.get("read_start_date").asString)
        assertEquals("2026-03-06", successOutcome.get("read_end_date").asString)
        assertEquals(1, successOutcome.getAsJsonArray("windows").size())

        val partialRange = completeRange.copy(
            readEndDate = "2026-03-05",
            windows = listOf(AckWindow("2026-03-05", "2026-03-05", 3)),
            complete = false,
        )
        val partial = Hc2SyncRunner.buildRemoteAck("phone-1", "claim-1", report(), partialRange)
        assertEquals("partial", partial.status)
        assertEquals("sync_incomplete", partial.blockingReason)
        val partialOutcome = JsonParser.parseString(partial.bodyJson).asJsonObject.getAsJsonObject("outcome")
        assertEquals("2026-03-05", partialOutcome.get("read_end_date").asString)
        assertEquals("sync_incomplete", partialOutcome.get("blocking_reason").asString)

        val failedRange = partialRange.copy(
            readStartDate = null,
            readEndDate = null,
            windows = emptyList(),
            receipts = emptyList(),
        )
        val failed = Hc2SyncRunner.buildRemoteAck(
            "phone-1", "claim-1", report(receipts = emptyList()), failedRange
        )
        assertEquals("failed", failed.status)
        assertEquals("sync_incomplete", failed.blockingReason)
        val failedOutcome = JsonParser.parseString(failed.bodyJson).asJsonObject.getAsJsonObject("outcome")
        assertFalse(failedOutcome.has("read_start_date"))
        assertFalse(failedOutcome.has("read_end_date"))
        assertFalse(failedOutcome.has("windows"))
        assertEquals("sync_incomplete", failedOutcome.get("blocking_reason").asString)
    }

    @Test
    fun retryableBlockingDefersRemoteAck() = runBlocking {
        val planned = planDayWindows(LocalDate.parse("2026-01-01"), LocalDate.parse("2026-02-15"))
        for (reason in listOf("upload_retry_pending", "too_many_records")) {
            val orchestrator = RemoteRangeOrchestrator(MemoryProgressStore())
            val outcome = orchestrator.run("req-retry-$reason", LocalDate.parse("2026-01-01"), LocalDate.parse("2026-02-15"), false) {
                report(blocking = reason, counts = mapOf("failed" to 0))
            }
            assertTrue(outcome.needsRetry)
            assertFalse(outcome.complete)
            assertEquals(planned.size, outcome.reports.size)
            assertTrue(outcome.windows.isEmpty())
            val run = Hc2SyncRunner.RunResult(outcome.reports, outcome.needsRetry, outcome.authRejected, null)
            assertFalse("retryable blocking must defer the terminal ack", Hc2SyncRunner.shouldReportRemote(run))
        }
        val done = Hc2SyncRunner.RunResult(listOf(report()), false, false, null)
        assertTrue(Hc2SyncRunner.shouldReportRemote(done))
    }

    @Test
    fun remoteDatesCapAtUtcTodayAndEnforceRangeBound() {
        val todayUtc = LocalDate.parse("2026-03-06")
        assertEquals(
            RemoteDateRange.Ok(LocalDate.parse("2026-03-05"), LocalDate.parse("2026-03-06")),
            RemoteDateRange.resolve("2026-03-05", "2026-03-10", todayUtc),
        )
        assertEquals(
            RemoteDateRange.Ok(LocalDate.parse("2026-03-05"), LocalDate.parse("2026-03-06")),
            RemoteDateRange.resolve("2026-03-05", "2026-03-06", todayUtc),
        )
        assertEquals(RemoteDateRange.Invalid, RemoteDateRange.resolve(null, "2026-03-06", todayUtc))
        assertEquals(RemoteDateRange.Invalid, RemoteDateRange.resolve("2026-03-06", null, todayUtc))
        assertEquals(RemoteDateRange.Invalid, RemoteDateRange.resolve("not-a-date", "2026-03-06", todayUtc))
        assertEquals(RemoteDateRange.Invalid, RemoteDateRange.resolve("2026-03-07", "2026-03-06", todayUtc))
        val start = LocalDate.parse("2016-01-01")
        val maxEnd = start.plusDays(RemoteDateRange.MAX_RANGE_DAYS - 1)
        assertTrue(RemoteDateRange.resolve(start.toString(), maxEnd.toString(), maxEnd) is RemoteDateRange.Ok)
        assertEquals(
            RemoteDateRange.Invalid,
            RemoteDateRange.resolve(
                start.toString(),
                start.plusDays(RemoteDateRange.MAX_RANGE_DAYS).toString(),
                start.plusDays(RemoteDateRange.MAX_RANGE_DAYS),
            ),
        )
    }

    @Test
    fun unsupportedRequestedTypesProduceClearBlockingReason() {
        assertTrue(resolveRequestedTypes(listOf("StepsAggregate")).isEmpty())
        val report = Hc2SyncRunner.unsupportedTypesReport(Instant.parse("2026-03-06T03:00:00Z"))
        assertEquals("unsupported_types", report.blockingReason)
        assertEquals("failed", report.overallStatus())
        val datedRun = Hc2SyncRunner.unsupportedTypesResult(
            LocalDate.parse("2026-03-05"),
            LocalDate.parse("2026-03-06"),
            dated = true,
        )
        assertNotNull(datedRun.range)
        assertEquals("unsupported_types", datedRun.merged().blockingReason)
        assertTrue(Hc2SyncRunner.shouldReportRemote(datedRun))
        val configuredRun = Hc2SyncRunner.unsupportedTypesResult(
            LocalDate.parse("2026-03-05"),
            LocalDate.parse("2026-03-06"),
            dated = false,
        )
        assertNull(configuredRun.range)
        assertTrue(Hc2SyncRunner.shouldReportRemote(configuredRun))
        val datedRange = Hc2SyncRunner.RemoteRangeOutcome(
            requestedStartDate = "2026-03-05",
            requestedEndDate = "2026-03-06",
            readStartDate = null,
            readEndDate = null,
            windows = emptyList(),
            complete = false,
            receipts = emptyList(),
        )
        val ack = Hc2SyncRunner.buildRemoteAck("phone-1", "claim-1", report, datedRange)
        assertEquals("failed", ack.status)
        assertEquals("unsupported_types", ack.blockingReason)
        val outcome = JsonParser.parseString(ack.bodyJson).asJsonObject.getAsJsonObject("outcome")
        assertEquals("unsupported_types", outcome.get("blocking_reason").asString)
        assertFalse(outcome.has("read_start_date"))
        assertFalse(outcome.has("windows"))

        val legacy = Hc2SyncRunner.buildRemoteAck("phone-1", "claim-1", report, null)
        assertEquals("failed", legacy.status)
        assertEquals("unsupported_types", legacy.blockingReason)
        val legacyOutcome = JsonParser.parseString(legacy.bodyJson).asJsonObject.getAsJsonObject("outcome")
        assertEquals("unsupported_types", legacyOutcome.get("blocking_reason").asString)
        assertFalse(legacyOutcome.has("windows"))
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

    @Test
    fun datedWindowWithStopStateFailureStaysUnfinishedAndResumedClaimDoesNotSucceed() = runBlocking {
        val start = LocalDate.parse("2026-01-01")
        val end = LocalDate.parse("2026-02-10")
        val planned = planDayWindows(start, end)
        assertEquals(2, planned.size)
        for (state in listOf("permission_denied", "history_limited")) {
            val store = MemoryProgressStore()
            val orchestrator = RemoteRangeOrchestrator(store)
            val at = Instant.parse("2026-03-06T03:00:00Z")
            fun stopReport(): SyncReport = SyncReport(
                startedAt = at,
                completedAt = at,
                units = listOf(UnitSummary("SleepSessionRecord", state, 0, "stop-receipt-$state", false)),
                counts = sortedMapOf("units" to 1, state to 1, "records_stored" to 0, "records_unchanged" to 0),
                authRejected = false,
                blockingReason = null,
                receipts = listOf("stop-receipt-$state"),
            )
            val firstCalls = mutableListOf<String>()
            val first = orchestrator.run("req-stop-$state", start, end, resumed = false) { window ->
                firstCalls.add(window.startDate)
                if (window.startDate == planned[0].startDate) stopReport() else report(count = 4)
            }
            assertEquals(planned.map { it.startDate }, firstCalls)
            assertFalse(first.complete)
            assertEquals(1, first.windows.size)
            assertEquals(planned[1].startDate, first.windows.single().startDate)
            val persisted = RemoteProgress.parse(store.raw)
            assertEquals(1, persisted.windows.size)
            assertEquals(planned[1].startDate, persisted.windows.single().startDate)
            assertEquals(
                "a $state window must stay unfinished, not be marked complete",
                0,
                firstUnfinishedWindowIndex(planned, persisted.windows),
            )

            val firstRun = Hc2SyncRunner.RunResult(
                reports = first.reports,
                needsRetry = first.needsRetry,
                authRejected = first.authRejected,
                range = Hc2SyncRunner.RemoteRangeOutcome(
                    requestedStartDate = first.requestedStartDate,
                    requestedEndDate = first.requestedEndDate,
                    readStartDate = first.readStartDate,
                    readEndDate = first.readEndDate,
                    windows = first.windows,
                    complete = first.complete,
                    receipts = first.receipts,
                ),
            )
            val firstAck = Hc2SyncRunner.buildRemoteAck("phone-1", "tok-1", firstRun.merged(), firstRun.range)
            assertEquals("partial", firstAck.status)
            assertEquals("failed_types=SleepSessionRecord:1", firstAck.blockingReason)

            // A resumed claim must re-read the unfinished stop-state window, never
            // skip it as "completed" and ack succeeded.
            val resumedCalls = mutableListOf<String>()
            val resumed = orchestrator.run("req-stop-$state", start, end, resumed = true) { window ->
                resumedCalls.add(window.startDate)
                stopReport()
            }
            assertEquals(listOf(planned[0].startDate), resumedCalls)
            assertFalse(resumed.complete)
            assertEquals(1, resumed.windows.size)
            val resumedRun = Hc2SyncRunner.RunResult(
                reports = resumed.reports,
                needsRetry = resumed.needsRetry,
                authRejected = resumed.authRejected,
                range = Hc2SyncRunner.RemoteRangeOutcome(
                    requestedStartDate = resumed.requestedStartDate,
                    requestedEndDate = resumed.requestedEndDate,
                    readStartDate = resumed.readStartDate,
                    readEndDate = resumed.readEndDate,
                    windows = resumed.windows,
                    complete = resumed.complete,
                    receipts = resumed.receipts,
                ),
            )
            val resumedAck = Hc2SyncRunner.buildRemoteAck("phone-1", "tok-2", resumedRun.merged(), resumedRun.range)
            assertNotEquals("succeeded", resumedAck.status)
            assertEquals("failed_types=SleepSessionRecord:1", resumedAck.blockingReason)
        }
    }
}
