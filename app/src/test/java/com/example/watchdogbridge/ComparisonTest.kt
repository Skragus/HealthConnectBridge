package com.example.watchdogbridge

import android.app.Application
import android.content.Context
import androidx.health.connect.client.records.MealType
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.test.core.app.ApplicationProvider
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.comparison.COMPARISON_INTERVAL_MS
import com.example.watchdogbridge.data.comparison.COMPARISON_MAX_BYTES
import com.example.watchdogbridge.data.comparison.COMPARISON_MAX_RECORDS_PER_DAY
import com.example.watchdogbridge.data.comparison.COMPARISON_MAX_RECORDS_TOTAL
import com.example.watchdogbridge.data.comparison.COMPARISON_READ_PERMISSION
import com.example.watchdogbridge.data.comparison.ComparisonHttpClassifier
import com.example.watchdogbridge.data.comparison.ComparisonProvider
import com.example.watchdogbridge.data.comparison.ComparisonRunStatus
import com.example.watchdogbridge.data.comparison.ComparisonSendResult
import com.example.watchdogbridge.data.comparison.ComparisonStore
import com.example.watchdogbridge.data.comparison.ComparisonTransport
import com.example.watchdogbridge.data.comparison.HealthConnectComparisonBackend
import com.example.watchdogbridge.data.comparison.NutritionComparisonRunner
import com.example.watchdogbridge.data.comparison.OwnNutritionFilter
import com.example.watchdogbridge.data.comparison.OwnNutritionRead
import com.example.watchdogbridge.data.comparison.OwnNutritionRecord
import com.example.watchdogbridge.data.comparison.RoomComparisonStore
import com.example.watchdogbridge.data.export.ExportDeleteOutcome
import com.example.watchdogbridge.data.export.ExportPendingItem
import com.example.watchdogbridge.data.export.ExportPendingPage
import com.example.watchdogbridge.data.export.ExportProvider
import com.example.watchdogbridge.data.export.ExportRecordSpec
import com.example.watchdogbridge.data.export.ExportReceiptItem
import com.example.watchdogbridge.data.export.ExportStore
import com.example.watchdogbridge.data.export.ExportTransport
import com.example.watchdogbridge.data.export.ExportWriteOutcome
import com.example.watchdogbridge.data.export.NutritionExportRunner
import com.example.watchdogbridge.data.export.PendingFetch
import com.example.watchdogbridge.data.export.ReceiptSendResult
import com.example.watchdogbridge.data.export.RoomExportStore
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.data.local.Hc2ExportedRecord
import com.google.gson.JsonObject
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
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Weekly own-record readback comparison: own-only filter, bounded paging/incomplete
 * honesty, server-contract report shape, transport classification, weekly gate,
 * reinstall index rebuild (read-only toward Health Connect) and status text.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ComparisonTest {

    private class FakeProvider : ComparisonProvider {
        var permission = true
        var result = OwnNutritionRead(emptyList(), complete = true)
        var throwOnPermission: Exception? = null
        var throwOnRead: Exception? = null
        var permissionCalls = 0
        var readCalls = 0
        var lastStart: Instant? = null
        var lastEnd: Instant? = null
        override suspend fun hasReadPermission(): Boolean {
            permissionCalls++
            throwOnPermission?.let { throw it }
            return permission
        }
        override suspend fun readOwnNutrition(start: Instant, end: Instant): OwnNutritionRead {
            readCalls++
            lastStart = start
            lastEnd = end
            throwOnRead?.let { throw it }
            return result
        }
    }

    private class FakeTransport : ComparisonTransport {
        val bodies = mutableListOf<String>()
        var script: suspend (String) -> ComparisonSendResult = { ComparisonSendResult.Accepted }
        override suspend fun sendComparison(body: String): ComparisonSendResult {
            bodies.add(body)
            return script(body)
        }
    }

    private class FakeStore : ComparisonStore {
        val calls = mutableListOf<Pair<List<OwnNutritionRecord>, Long>>()
        override suspend fun rebuildIndex(records: List<OwnNutritionRecord>, now: Long): Int {
            calls.add(records to now)
            return records.size
        }
    }

    private class FakeExportTransport(private val items: List<ExportPendingItem>) : ExportTransport {
        val receipts = mutableListOf<List<ExportReceiptItem>>()
        override suspend fun fetchPending(cursor: String?, limit: Int): PendingFetch =
            PendingFetch.Ok(ExportPendingPage(items, null, false))
        override suspend fun sendReceipts(items: List<ExportReceiptItem>): ReceiptSendResult {
            receipts.add(items)
            return ReceiptSendResult.Accepted
        }
    }

    private class FakeExportProvider : ExportProvider {
        var writes = 0
        override suspend fun hasWritePermission(): Boolean = true
        override suspend fun write(spec: ExportRecordSpec, version: Long): ExportWriteOutcome {
            writes++
            return ExportWriteOutcome.Written("hc-new-write")
        }
        override suspend fun delete(clientRecordId: String): ExportDeleteOutcome = ExportDeleteOutcome.Deleted
    }

    private fun clientId(index: Int): String =
        "contextkernel:" + String.format("%08d-0000-4000-8000-%012d", index, index)

    private fun own(
        index: Int,
        day: LocalDate,
        kcal: Double?,
        version: Long = 1,
        hcRecordId: String? = "hc-$index",
    ): OwnNutritionRecord = OwnNutritionRecord(
        clientRecordId = clientId(index),
        hcRecordId = hcRecordId,
        version = version,
        caloriesKcal = kcal,
        startTime = day.atTime(12, 0).toInstant(ZoneOffset.UTC),
    )

    private fun runner(
        provider: ComparisonProvider,
        transport: ComparisonTransport,
        store: ComparisonStore = FakeStore(),
        now: Long = 1_000L,
        today: LocalDate = LocalDate.of(2027, 1, 1),
    ): NutritionComparisonRunner = NutritionComparisonRunner(
        transport = transport,
        provider = provider,
        store = store,
        now = { now },
        today = { today },
    )

    private fun nutritionRecord(
        clientId: String?,
        kcal: Double?,
        start: Instant = Instant.parse("2026-12-31T12:00:00Z"),
    ): NutritionRecord = NutritionRecord(
        startTime = start,
        startZoneOffset = ZoneOffset.UTC,
        endTime = start.plusSeconds(60),
        endZoneOffset = ZoneOffset.UTC,
        metadata = Metadata.manualEntry(clientId ?: "client-null", 2L),
        energy = kcal?.let { Energy.kilocalories(it) },
        name = "Synthetic Oat Bowl",
        mealType = MealType.MEAL_TYPE_LUNCH,
    )

    @Test
    fun ownRecordsFilterExcludesForeignClientIdsAndForeignPackageOrigins() = runBlocking {
        val app = "com.example.watchdogbridge"
        assertTrue(OwnNutritionFilter.isOwn(clientId(1), "com.loseit", app))
        assertTrue(OwnNutritionFilter.isOwn("client-x", app, app))
        assertFalse(OwnNutritionFilter.isOwn("client-other", "com.loseit", app))
        assertFalse(OwnNutritionFilter.isOwn(null, null, app))
        assertNotNull(OwnNutritionFilter.reportableClientRecordId(clientId(1)))
        assertNull(OwnNutritionFilter.reportableClientRecordId("client-other"))
        assertNull(OwnNutritionFilter.reportableClientRecordId("contextkernel:not-a-uuid"))
        // Java's lenient UUID.fromString accepts these, Python's uuid.UUID (server) rejects them.
        assertNull(OwnNutritionFilter.reportableClientRecordId("contextkernel:1-1-1-1-1"))
        assertNull(OwnNutritionFilter.reportableClientRecordId("contextkernel:12345678901234567890123456789012"))

        // Provider own-filter excludes foreign client ids and foreign package origins
        // (package-origin own rule is guarded by OwnNutritionFilter above).
        val ownByPrefix = nutritionRecord(clientId(1), 100.0)
        val foreign = nutritionRecord("client-other", 70.0)
        val backend = HealthConnectComparisonBackend.forTesting(
            appPackage = app,
            granted = { setOf(COMPARISON_READ_PERMISSION) },
            fetchPage = { _, _, token ->
                if (token == null) {
                    HealthConnectComparisonBackend.NutritionPage(listOf(ownByPrefix, foreign), "p2")
                } else {
                    HealthConnectComparisonBackend.NutritionPage(emptyList(), null)
                }
            },
        )
        val read = backend.readOwnNutrition(
            Instant.parse("2026-12-03T00:00:00Z"),
            Instant.parse("2027-01-02T00:00:00Z"),
        )
        assertTrue(read.complete)
        assertEquals(listOf(clientId(1)), read.records.map { it.clientRecordId })
        assertEquals(listOf(ownByPrefix.metadata.id), read.records.map { it.hcRecordId })
        assertEquals(listOf(100.0), read.records.map { it.caloriesKcal })
        assertEquals(listOf(2L), read.records.map { it.version })
    }

    @Test
    fun providerPagingDetectsRepeatedTokenPartialFailureAndMissingPermission() = runBlocking {
        val app = "com.example.watchdogbridge"
        val start = Instant.parse("2026-12-03T00:00:00Z")
        val end = Instant.parse("2027-01-02T00:00:00Z")
        val ownRecord = nutritionRecord(clientId(1), 100.0)

        // Repeated page token is an incomplete read, not a silent loop or empty complete.
        val repeated = HealthConnectComparisonBackend.forTesting(
            app, { setOf(COMPARISON_READ_PERMISSION) },
            { _, _, _ -> HealthConnectComparisonBackend.NutritionPage(listOf(ownRecord), "same-token") },
        )
        val repeatedRead = repeated.readOwnNutrition(start, end)
        assertFalse(repeatedRead.complete)
        assertEquals("repeated_page_token", repeatedRead.failure)
        assertTrue(repeatedRead.records.isNotEmpty())
        assertTrue(repeatedRead.records.all { it.clientRecordId == clientId(1) })

        // Failure mid-paging keeps the records already read and reports incomplete.
        var page = 0
        val partial = HealthConnectComparisonBackend.forTesting(
            app, { setOf(COMPARISON_READ_PERMISSION) },
            { _, _, _ ->
                page++
                if (page == 1) {
                    HealthConnectComparisonBackend.NutritionPage(listOf(ownRecord), "p2")
                } else {
                    throw IOException("Synthetic Oat Bowl provider failed")
                }
            },
        )
        val partialRead = partial.readOwnNutrition(start, end)
        assertFalse(partialRead.complete)
        assertFalse(partialRead.permissionMissing)
        assertEquals(listOf(clientId(1)), partialRead.records.map { it.clientRecordId })
        assertTrue(partialRead.failure!!.startsWith("provider_"))
        assertFalse("provider failure must not carry a food name", partialRead.failure!!.contains("Synthetic"))

        // Missing READ_NUTRITION permission is an explicit denied incomplete read, no pages read.
        var fetched = 0
        val denied = HealthConnectComparisonBackend.forTesting(
            app, { emptySet() },
            { _, _, _ -> fetched++; HealthConnectComparisonBackend.NutritionPage(emptyList(), null) },
        )
        val deniedRead = denied.readOwnNutrition(start, end)
        assertFalse(deniedRead.complete)
        assertTrue(deniedRead.permissionMissing)
        assertTrue(deniedRead.records.isEmpty())
        assertEquals(0, fetched)
    }

    @Test
    fun completeReadBuildsReportMatchingServerContract() = runBlocking {
        val provider = FakeProvider()
        val transport = FakeTransport()
        val today = LocalDate.of(2027, 1, 1)
        provider.result = OwnNutritionRead(
            records = listOf(
                own(1, LocalDate.of(2026, 12, 31), 650.0, version = 3, hcRecordId = "hc-1"),
                own(2, LocalDate.of(2026, 12, 31), 120.5, version = 1, hcRecordId = null),
                own(3, today, null, version = 2, hcRecordId = "hc-3"),
            ),
            complete = true,
        )
        val status = runner(provider, transport, today = today).run()
        assertEquals("ok", status.status)
        assertTrue(status.complete)
        assertEquals("granted", status.readPermission)
        assertEquals(30, status.days)
        assertEquals(3, status.records)
        assertEquals(1, transport.bodies.size)
        assertEquals(Instant.parse("2026-12-03T00:00:00Z"), provider.lastStart)
        assertEquals(Instant.parse("2027-01-02T00:00:00Z"), provider.lastEnd)

        val bodyText = transport.bodies.single()
        assertTrue(bodyText.toByteArray(Charsets.UTF_8).size <= COMPARISON_MAX_BYTES)
        val json = JsonParser.parseString(bodyText).asJsonObject
        assertEquals(setOf("range_start", "range_end", "complete", "days"), json.keySet())
        assertEquals("2026-12-03", json.get("range_start").asString)
        assertEquals("2027-01-01", json.get("range_end").asString)
        assertTrue(json.get("complete").asBoolean)
        val days = json.getAsJsonArray("days")
        assertEquals(30, days.size())
        val uuidPattern = Regex("^contextkernel:[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        val seenDays = mutableSetOf<String>()
        for (element in days) {
            val day = element.asJsonObject
            assertTrue(seenDays.add(day.get("day").asString))
            assertTrue(day.get("complete").asBoolean)
            val records = day.getAsJsonArray("records")
            assertEquals(records.size(), day.get("count").asInt)
            for (recordElement in records) {
                val record = recordElement.asJsonObject
                assertTrue(uuidPattern.matches(record.get("client_record_id").asString))
                assertTrue(record.get("version").asLong > 0)
                if (record.has("hc_record_id")) {
                    val hcId = record.get("hc_record_id").asString
                    assertTrue(hcId.length in 1..255)
                }
                if (record.has("calories_kcal")) {
                    val kcal = record.get("calories_kcal").asDouble
                    assertTrue(kcal.isFinite() && kcal >= 0.0)
                }
                assertFalse("report must never carry food names", bodyText.contains("Synthetic Oat Bowl"))
                assertFalse("report must never carry record names", record.keySet().contains("name"))
            }
        }
        val dec31 = days.map { it.asJsonObject }.first { it.get("day").asString == "2026-12-31" }
        assertEquals(2, dec31.get("count").asInt)
        assertEquals(770.5, dec31.get("calories_kcal").asDouble, 0.0001)
        val dec31Records = dec31.getAsJsonArray("records").map { it.asJsonObject }
        assertTrue(dec31Records.any { it.get("client_record_id").asString == clientId(1) && it.get("version").asLong == 3L && it.get("calories_kcal").asDouble == 650.0 && it.get("hc_record_id").asString == "hc-1" })
        assertTrue(dec31Records.any { it.get("client_record_id").asString == clientId(2) && !it.has("hc_record_id") && it.get("calories_kcal").asDouble == 120.5 })
        val jan1 = days.map { it.asJsonObject }.first { it.get("day").asString == "2027-01-01" }
        assertEquals(1, jan1.get("count").asInt)
        assertFalse("unknown calories must be omitted, never zero", jan1.has("calories_kcal"))
        val jan1Record = jan1.getAsJsonArray("records").single().asJsonObject
        assertFalse("unknown record calories must be omitted, never zero", jan1Record.has("calories_kcal"))
        val emptyDay = days.map { it.asJsonObject }.first { it.get("day").asString == "2026-12-03" }
        assertEquals(0, emptyDay.get("count").asInt)
        assertEquals(0.0, emptyDay.get("calories_kcal").asDouble, 0.0)
    }

    @Test
    fun incompleteReadIsReportedAsIncompleteNeverZero() = runBlocking {
        val provider = FakeProvider()
        val transport = FakeTransport()
        provider.result = OwnNutritionRead(
            records = listOf(own(1, LocalDate.of(2026, 12, 31), 650.0)),
            complete = false,
            failure = "provider_IOException",
        )
        val status = runner(provider, transport).run()
        assertEquals("read_failed", status.status)
        assertFalse(status.complete)
        assertEquals("granted", status.readPermission)
        val json = JsonParser.parseString(transport.bodies.single()).asJsonObject
        assertFalse("top-level complete must be false for an incomplete read", json.get("complete").asBoolean)
        val days = json.getAsJsonArray("days")
        assertEquals(30, days.size())
        for (element in days) {
            val day = element.asJsonObject
            assertFalse("every affected day must be incomplete", day.get("complete").asBoolean)
            assertEquals(day.getAsJsonArray("records").size(), day.get("count").asInt)
        }
        val dec31 = days.map { it.asJsonObject }.first { it.get("day").asString == "2026-12-31" }
        assertEquals(1, dec31.get("count").asInt)
        assertFalse("incomplete day calories are unknown, not zero", dec31.has("calories_kcal"))
    }

    @Test
    fun permissionMissingReportsIncompleteAndNeverCallsProviderRead() = runBlocking {
        val provider = FakeProvider().apply { permission = false }
        val transport = FakeTransport()
        val status = runner(provider, transport).run()
        assertEquals("permission_missing", status.status)
        assertFalse(status.complete)
        assertEquals("missing", status.readPermission)
        assertEquals(0, provider.readCalls)
        assertTrue(provider.permissionCalls > 0)
        assertEquals(1, transport.bodies.size)
        val json = JsonParser.parseString(transport.bodies.single()).asJsonObject
        assertFalse(json.get("complete").asBoolean)
        val days = json.getAsJsonArray("days")
        assertEquals(30, days.size())
        for (element in days) {
            val day = element.asJsonObject
            assertFalse(day.get("complete").asBoolean)
            assertEquals(0, day.get("count").asInt)
            assertTrue(day.getAsJsonArray("records").isEmpty)
        }
    }

    @Test
    fun providerExceptionIsIsolatedAndReportedIncomplete() = runBlocking {
        val provider = FakeProvider().apply { throwOnRead = IOException("Synthetic Oat Bowl") }
        val transport = FakeTransport()
        val status = runner(provider, transport).run()
        assertEquals("read_failed", status.status)
        assertFalse(status.complete)
        assertEquals("granted", status.readPermission)
        assertEquals(1, provider.readCalls)
        val json = JsonParser.parseString(transport.bodies.single()).asJsonObject
        assertFalse(json.get("complete").asBoolean)
        assertFalse("status/log text must never carry food names", status.toString().contains("Synthetic"))
    }

    @Test
    fun reportBoundsCapOversizedDayAndTotalAndMarkIncomplete() = runBlocking {
        val today = LocalDate.of(2027, 1, 1)
        val start = today.minusDays(29)

        // One unusually large day: cap at 200 records, mark day + report incomplete.
        val bigDay = today.minusDays(2)
        val bigRecords = (1..250).map { own(it, bigDay, 100.0) }
        val provider = FakeProvider().apply { result = OwnNutritionRead(bigRecords, complete = true) }
        val transport = FakeTransport()
        val bigStatus = runner(provider, transport, today = today).run()
        assertEquals("incomplete", bigStatus.status)
        assertFalse(bigStatus.complete)
        val bigJson = JsonParser.parseString(transport.bodies.single()).asJsonObject
        assertFalse(bigJson.get("complete").asBoolean)
        val bigDayJson = bigJson.getAsJsonArray("days").map { it.asJsonObject }
            .first { it.get("day").asString == bigDay.toString() }
        assertEquals(COMPARISON_MAX_RECORDS_PER_DAY, bigDayJson.get("count").asInt)
        assertEquals(COMPARISON_MAX_RECORDS_PER_DAY, bigDayJson.getAsJsonArray("records").size())
        assertFalse(bigDayJson.get("complete").asBoolean)
        assertFalse(bigDayJson.has("calories_kcal"))

        // Total cap across 11 full days (2200 > 2000): body stays valid and incomplete.
        val many = mutableListOf<OwnNutritionRecord>()
        var index = 1
        for (offset in 0 until 11) {
            val day = start.plusDays(offset.toLong())
            repeat(COMPARISON_MAX_RECORDS_PER_DAY) {
                many.add(own(index, day, 10.0))
                index++
            }
        }
        val manyProvider = FakeProvider().apply { result = OwnNutritionRead(many, complete = true) }
        val manyTransport = FakeTransport()
        val manyStatus = runner(manyProvider, manyTransport, today = today).run()
        assertEquals("incomplete", manyStatus.status)
        assertFalse(manyStatus.complete)
        val manyJson = JsonParser.parseString(manyTransport.bodies.single()).asJsonObject
        val manyDays = manyJson.getAsJsonArray("days").map { it.asJsonObject }
        val total = manyDays.sumOf { it.get("count").asInt }
        assertEquals(COMPARISON_MAX_RECORDS_TOTAL, total)
        assertTrue(manyDays.all { it.getAsJsonArray("records").size() <= COMPARISON_MAX_RECORDS_PER_DAY })
        assertTrue(manyDays.all { it.get("count").asInt == it.getAsJsonArray("records").size() })
        assertTrue(manyDays.any { !it.get("complete").asBoolean })
        assertFalse(manyJson.get("complete").asBoolean)
        assertTrue(manyTransport.bodies.single().toByteArray(Charsets.UTF_8).size <= COMPARISON_MAX_BYTES)
    }

    @Test
    fun invalidOwnIdsOrVersionsMarkTheAffectedDayIncompleteInsteadOfInvalidBody() = runBlocking {
        val today = LocalDate.of(2027, 1, 1)
        val badDay = today.minusDays(1)
        val goodStart = Instant.parse("2026-12-31T12:00:00Z")
        val provider = FakeProvider().apply {
            result = OwnNutritionRead(
                records = listOf(
                    OwnNutritionRecord(
                        clientRecordId = "contextkernel:not-a-uuid",
                        hcRecordId = "hc-bad-id",
                        version = 1,
                        caloriesKcal = 100.0,
                        startTime = goodStart,
                    ),
                    OwnNutritionRecord(
                        clientRecordId = "contextkernel:1-1-1-1-1",
                        hcRecordId = "hc-lenient-uuid",
                        version = 1,
                        caloriesKcal = 100.0,
                        startTime = goodStart,
                    ),
                    OwnNutritionRecord(
                        clientRecordId = clientId(10),
                        hcRecordId = "hc-zero-version",
                        version = 0,
                        caloriesKcal = 100.0,
                        startTime = goodStart,
                    ),
                    own(11, goodStart.atOffset(ZoneOffset.UTC).toLocalDate(), 200.0, version = 1),
                ),
                complete = true,
            )
        }
        val transport = FakeTransport()
        val status = runner(provider, transport, today = today).run()
        assertEquals("incomplete", status.status)
        assertFalse(status.complete)
        val json = JsonParser.parseString(transport.bodies.single()).asJsonObject
        assertFalse(json.get("complete").asBoolean)
        val badDayJson = json.getAsJsonArray("days").map { it.asJsonObject }
            .first { it.get("day").asString == badDay.toString() }
        assertFalse(badDayJson.get("complete").asBoolean)
        val valid = badDayJson.getAsJsonArray("records").single().asJsonObject
        assertEquals(clientId(11), valid.get("client_record_id").asString)
        assertEquals(200.0, valid.get("calories_kcal").asDouble, 0.0)
    }

    @Test
    fun transportClassificationMirrorsExportAndFailureStopsWithoutRetryLoop() = runBlocking {
        assertEquals(ComparisonSendResult.Accepted, ComparisonHttpClassifier.classify(200))
        assertEquals(ComparisonSendResult.AuthFailure(401), ComparisonHttpClassifier.classify(401))
        assertEquals(ComparisonSendResult.PermissionMissing, ComparisonHttpClassifier.classify(403))
        assertEquals(ComparisonSendResult.RateLimited, ComparisonHttpClassifier.classify(429))
        assertEquals(ComparisonSendResult.Permanent(422), ComparisonHttpClassifier.classify(422))
        assertEquals(ComparisonSendResult.Permanent(413), ComparisonHttpClassifier.classify(413))
        assertEquals(ComparisonSendResult.Retry, ComparisonHttpClassifier.classify(500))
        assertEquals(ComparisonSendResult.Retry, ComparisonHttpClassifier.classify(503))
        assertEquals(ComparisonSendResult.Permanent(404), ComparisonHttpClassifier.classify(404))

        val scripts: List<suspend (String) -> ComparisonSendResult> = listOf(
            { _ -> ComparisonSendResult.AuthFailure(401) },
            { _ -> ComparisonSendResult.PermissionMissing },
            { _ -> ComparisonSendResult.RateLimited },
            { _ -> ComparisonSendResult.Retry },
            { _ -> ComparisonSendResult.Permanent(400) },
            { _ -> throw IOException("Synthetic Oat Bowl network") },
        )
        val expectedStatuses = listOf(
            "auth_failed_401",
            "permission_denied_http",
            "rate_limited",
            "retry",
            "request_rejected_400",
            "retry",
        )
        for (index in scripts.indices) {
            val provider = FakeProvider().apply {
                result = OwnNutritionRead(listOf(own(1, LocalDate.of(2026, 12, 31), 100.0)), complete = true)
            }
            val transport = FakeTransport().apply { this.script = scripts[index] }
            val status: ComparisonRunStatus = runner(provider, transport).run()
            assertEquals(expectedStatuses[index], status.status)
            assertEquals("one report per weekly run, never a tight retry loop", 1, transport.bodies.size)
            assertFalse(status.toString().contains("Synthetic"))
        }
    }

    @Test
    fun weeklyGateAndStatusLinesArePersistedCountsOnly() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("watchdog_bridge_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = PreferencesRepository(context)
        assertTrue(prefs.isComparisonDue(1_000_000L))
        prefs.setComparisonLastAt(1_000_000L)
        assertFalse(prefs.isComparisonDue(1_000_000L + 6L * 24 * 3600 * 1000))
        assertFalse(prefs.isComparisonDue(1_000_000L + COMPARISON_INTERVAL_MS - 1))
        assertTrue(prefs.isComparisonDue(1_000_000L + COMPARISON_INTERVAL_MS))
        assertEquals("Export to Health Connect: off", prefs.exportStatusLine())

        prefs.setExportEnabled(true)
        prefs.setExportStatus(2_000_000L, "ok", waiting = 2, failed = 1, permission = "missing")
        prefs.setExportSuccess(2_000_500L)
        prefs.setComparisonStatus(2_000_000L, "incomplete", complete = false, readPermission = "missing")
        val exportLine = prefs.exportStatusLine()
        assertTrue(exportLine.contains("ok"))
        assertTrue(exportLine.contains("last export:"))
        assertTrue(exportLine.contains("waiting: 2"))
        assertTrue(exportLine.contains("failed: 1"))
        assertTrue(exportLine.contains("write permission: missing"))
        assertTrue(exportLine.contains("read permission: missing"))
        val comparisonLine = prefs.comparisonStatusLine()
        assertTrue(comparisonLine.contains("Comparison: incomplete"))
        assertTrue(comparisonLine.contains("last comparison:"))
        assertTrue(comparisonLine.contains("incomplete"))
        assertTrue(comparisonLine.contains("read permission: missing"))
        assertFalse(exportLine.contains("Synthetic Oat Bowl"))
        assertFalse(comparisonLine.contains("Synthetic Oat Bowl"))

        prefs.setComparisonStatus(3_000_000L, "ok", complete = true, readPermission = "granted")
        assertTrue(prefs.comparisonStatusLine().contains("complete"))
        assertTrue(prefs.comparisonStatusLine().contains("read permission: granted"))
    }

    @Test
    fun reinstallRebuildsIndexWithoutHealthConnectWritesAndPreservesDedupe() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val database = AppDatabase.testInstance(context)
        try {
            val dao = database.exportDao()
            val unseen = Hc2ExportedRecord(
                hcRecordId = "hc-old-unseen",
                clientRecordId = clientId(90),
                version = 1,
                contentHash = "old-hash",
                writtenAt = 111L,
            )
            val seenSameRow = Hc2ExportedRecord(
                hcRecordId = "hc-1",
                clientRecordId = clientId(1),
                version = 1,
                contentHash = "server-hash",
                writtenAt = 222L,
            )
            dao.putExportedRecord(unseen)
            dao.putExportedRecord(seenSameRow)

            val provider = FakeProvider().apply {
                result = OwnNutritionRead(
                    records = listOf(
                        own(1, LocalDate.of(2026, 12, 31), 650.0, version = 3, hcRecordId = "hc-1"),
                        own(2, LocalDate.of(2026, 12, 31), 300.0, version = 2, hcRecordId = null),
                    ),
                    complete = true,
                )
            }
            val transport = FakeTransport()
            val store = RoomComparisonStore(database)
            val runStatus = runner(provider, transport, store = store, now = 555L).run()
            assertEquals("ok", runStatus.status)
            assertTrue(runStatus.complete)
            assertEquals(2, runStatus.rebuilt)

            val rebuilt = dao.writtenRecordForClient(clientId(1))!!
            assertEquals("hc-1", rebuilt.hcRecordId)
            assertEquals(3L, rebuilt.version)
            assertEquals("same health connect row keeps its content hash", "server-hash", rebuilt.contentHash)
            assertEquals("same health connect row keeps its writtenAt", 222L, rebuilt.writtenAt)

            val fallback = dao.writtenRecordForClient(clientId(2))!!
            assertEquals("no hc id exposed: client id is stored as the key", clientId(2), fallback.hcRecordId)
            assertEquals(2L, fallback.version)
            assertNull(fallback.contentHash)

            // Rows for records not seen in the 30-day readback are never lost.
            val keptUnseen = dao.writtenRecordForClient(clientId(90))!!
            assertEquals("hc-old-unseen", keptUnseen.hcRecordId)
            assertEquals("old-hash", keptUnseen.contentHash)
            assertEquals(111L, keptUnseen.writtenAt)

            // Safe to run on every weekly comparison: idempotent, no duplicates/doubles.
            assertEquals("ok", runner(provider, transport, store = store, now = 777L).run().status)
            assertEquals(3, dao.exportedRecordCount())
            assertEquals("same health connect row still keeps original writtenAt", 222L, dao.writtenRecordForClient(clientId(1))!!.writtenAt)

            // Own-deletion filter recognises rebuilt ids after reinstall (hc id and fallback client id).
            val roomStore = RoomExportStore(database)
            assertEquals(
                setOf("hc-1", clientId(2)),
                roomStore.ownedRecordIds(listOf("hc-1", clientId(2), "hc-foreign")),
            )

            // Dedupe preserved: pending item at the rebuilt version is not written again.
            val pendingStore = RoomExportStore(database)
            val pendingItem = ExportPendingItem(
                entryId = "entry-2",
                clientRecordId = clientId(2),
                wanted = "present",
                version = 2,
                contentHash = "server-hash-2",
                hcRecordId = null,
                confirmedVersion = 1,
                recordJson = JsonObject().apply {
                    addProperty("client_record_id", clientId(2))
                    addProperty("name", "Synthetic Oat Bowl")
                    addProperty("start", "2026-12-31T12:00:00+00:00")
                    addProperty("end", "2026-12-31T12:01:00+00:00")
                    addProperty("zone_offset", "+00:00")
                    addProperty("meal_type", "lunch")
                    addProperty("calories_kcal", 300.0)
                    addProperty("recording_method", "manual_entry")
                }.toString(),
            )
            val exportTransport = FakeExportTransport(listOf(pendingItem))
            val exportProvider = FakeExportProvider()
            val exportStatus = NutritionExportRunner(
                store = pendingStore,
                transport = exportTransport,
                provider = exportProvider,
                now = { 1_000L },
            ).run()
            assertEquals("ok", exportStatus.status)
            assertEquals(
                "a record rebuilt from readback must not be written to Health Connect again",
                0,
                exportProvider.writes,
            )
            assertEquals(1, exportStatus.unchangedWrites)
            val receipt = exportTransport.receipts.single().single()
            assertEquals("written", receipt.state)
            assertEquals(clientId(2), receipt.hcRecordId)
            assertTrue(dao.queuedRows(100).isEmpty())
        } finally {
            database.close()
        }
    }
}
