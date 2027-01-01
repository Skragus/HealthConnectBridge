package com.example.watchdogbridge

import android.app.usage.UsageEvents
import com.example.watchdogbridge.data.activity.ActivityBatchBuilder
import com.example.watchdogbridge.data.activity.ActivityContract
import com.example.watchdogbridge.data.activity.ActivityCoverage
import com.example.watchdogbridge.data.activity.ActivityEvent
import com.example.watchdogbridge.data.activity.ActivityPostResult
import com.example.watchdogbridge.data.activity.ActivityResponseParser
import com.example.watchdogbridge.data.activity.ActivityTotal
import com.example.watchdogbridge.data.activity.TotalsBuckets
import com.example.watchdogbridge.data.activity.UsageEventMapping
import com.example.watchdogbridge.data.hc2.CanonicalJson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * Pure device.activity/1 wire-contract tests (T-502 / CONTRACT C14). Synthetic
 * package names and timestamps only; no device, network or secrets.
 */
class ActivityContractTest {
    private val device = "11111111-1111-4111-8111-111111111111"
    private val now = Instant.parse("2027-01-04T21:15:00Z").toEpochMilli()
    private val batchId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

    private val allowedKeys = setOf(
        "format", "batch_id", "sent_at", "device", "id", "platform", "collector", "version",
        "coverage", "events", "totals", "start", "end", "state", "count", "type", "at",
        "app", "component", "twin", "period", "ms", "launches",
    )
    private val forbiddenKeys = setOf("key", "title", "url", "text", "content", "note", "notification")

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (!File(dir, "settings.gradle.kts").exists()) {
            dir = dir.parentFile ?: error("Repository root not found")
        }
        return dir
    }

    private fun allKeys(element: com.google.gson.JsonElement, out: MutableSet<String>) {
        when {
            element.isJsonObject -> {
                for ((key, value) in element.asJsonObject.entrySet()) {
                    out.add(key)
                    allKeys(value, out)
                }
            }
            element.isJsonArray -> element.asJsonArray.forEach { allKeys(it, out) }
        }
    }

    private fun buildOne(
        coverage: List<ActivityCoverage> = emptyList(),
        events: List<ActivityEvent> = emptyList(),
        totals: List<ActivityTotal> = emptyList(),
    ) = ActivityBatchBuilder.build(device, "4.0.9", now, coverage, events, totals, batchIdFactory = { batchId })

    @Test
    fun phoneBatchSerializesCanonicallyWithContractShapeAndNoSensitiveKeys() {
        val start = Instant.parse("2027-01-04T12:00:00Z").toEpochMilli()
        val end = Instant.parse("2027-01-04T18:00:00Z").toEpochMilli()
        val resumedAt = Instant.parse("2027-01-04T12:00:05.200Z").toEpochMilli()
        val screenAt = Instant.parse("2027-01-04T12:10:30Z").toEpochMilli()
        val dayStart = Instant.parse("2027-01-03T00:00:00Z").toEpochMilli()
        val dayEnd = Instant.parse("2027-01-04T00:00:00Z").toEpochMilli()

        val batches = buildOne(
            coverage = listOf(ActivityCoverage(start, end, "complete", 2)),
            events = listOf(
                ActivityEvent.of("app.resumed", resumedAt, "com.google.android.youtube", "com.google.android.youtube/.WatchActivity")!!,
                ActivityEvent.of("screen.on", screenAt, null, null)!!,
            ),
            totals = listOf(ActivityTotal("com.google.android.youtube", "daily", dayStart, dayEnd, 3_600_000, 3)),
        )
        assertEquals(1, batches.size)
        val body = batches.single().canonicalJson()
        assertEquals("canonical JSON must equal its sorted-key serialization", body, CanonicalJson.canonical(JsonParser.parseString(body)))
        val obj = JsonParser.parseString(body).asJsonObject
        assertEquals(
            setOf("format", "batch_id", "sent_at", "device", "coverage", "events", "totals"),
            obj.keySet(),
        )
        assertEquals("device.activity/1", obj.get("format").asString)
        assertEquals(batchId, obj.get("batch_id").asString)
        assertEquals("2027-01-04T21:15:00Z", obj.get("sent_at").asString)
        val dev = obj.getAsJsonObject("device")
        assertEquals(setOf("id", "platform", "collector", "version"), dev.keySet())
        assertEquals(device, dev.get("id").asString)
        assertEquals("android", dev.get("platform").asString)
        assertEquals("bridge", dev.get("collector").asString)
        assertEquals("4.0.9", dev.get("version").asString)

        val cov = obj.getAsJsonArray("coverage").single().asJsonObject
        assertEquals(setOf("start", "end", "state", "count"), cov.keySet())
        assertEquals("2027-01-04T12:00:00Z", cov.get("start").asString)
        assertEquals("2027-01-04T18:00:00Z", cov.get("end").asString)
        assertEquals("complete", cov.get("state").asString)
        assertEquals(2, cov.get("count").asInt)

        val resumed = obj.getAsJsonArray("events")[0].asJsonObject
        assertEquals("app.resumed", resumed.get("type").asString)
        assertEquals("2027-01-04T12:00:05.200Z", resumed.get("at").asString)
        assertEquals("com.google.android.youtube", resumed.get("app").asString)
        assertEquals("com.google.android.youtube/.WatchActivity", resumed.get("component").asString)
        assertFalse("twin 0 is omitted; server default is 0", resumed.has("twin"))
        assertFalse("client never sends a server-derived key", resumed.has("key"))
        val screen = obj.getAsJsonArray("events")[1].asJsonObject
        assertEquals(setOf("type", "at"), screen.keySet())

        val total = obj.getAsJsonArray("totals").single().asJsonObject
        assertEquals("com.google.android.youtube", total.get("app").asString)
        assertEquals("daily", total.get("period").asString)
        assertEquals(3_600_000L, total.get("ms").asLong)
        assertEquals(3, total.get("launches").asInt)

        val keys = mutableSetOf<String>()
        allKeys(obj, keys)
        assertTrue("unexpected wire keys: ${keys - allowedKeys}", allowedKeys.containsAll(keys))
        assertTrue("sensitive keys must never appear: ${keys intersect forbiddenKeys}", (keys intersect forbiddenKeys).isEmpty())
    }

    @Test
    fun identicalEventsGetDeterministicTwinsAndOrdering() {
        val at = Instant.parse("2027-01-04T12:00:05Z").toEpochMilli()
        val events = listOf(
            ActivityEvent("app.resumed", at, "com.example.b", "com.example.b/.B"),
            ActivityEvent("app.resumed", at, "com.example.a", "com.example.a/.A"),
            ActivityEvent("app.resumed", at, "com.example.a", "com.example.a/.A"),
            ActivityEvent("app.resumed", at, "com.example.a", "com.example.a/.A"),
        )
        fun run(): String = buildOne(events = events).single().canonicalJson()
        val first = run()
        assertEquals("repeat build must be byte-identical", first, run())
        val arr = JsonParser.parseString(first).asJsonObject.getAsJsonArray("events")
        val twins = arr.filter { it.asJsonObject.get("app").asString == "com.example.a" }
            .map { it.asJsonObject.get("twin")?.asInt ?: 0 }
        assertEquals(listOf(0, 1, 2), twins)
        // Sorted by instant then type/app/component: com.example.a before com.example.b.
        assertEquals("com.example.a", arr[0].asJsonObject.get("app").asString)
        assertEquals("com.example.b", arr.last().asJsonObject.get("app").asString)
        assertEquals(0, arr.last().asJsonObject.get("twin")?.asInt ?: 0)
    }

    @Test
    fun appAndComponentAreNormalizedAndInvalidValuesAreDropped() {
        val at = now - 1000
        assertNotNull(ActivityEvent.of("app.resumed", at, "com.example.app", "com.example.app/.MainActivity"))
        assertNull(ActivityEvent.of("app.resumed", at, "1bad", null))
        assertNull(ActivityEvent.of("app.resumed", at, "com.example.app/.MainActivity", null))
        assertNull(ActivityEvent.of("app.resumed", at, "bad app", null))
        assertNull(ActivityEvent.of("app.resumed", at, "com.ex ample", null))
        assertNull(ActivityEvent.of("app.resumed", at, "", null))
        assertNull(ActivityEvent.of("app.resumed", at, "a".repeat(129), null))
        assertNotNull(ActivityEvent.of("app.resumed", at, "A" + "a".repeat(127), null))

        // Invalid component is omitted; the app event itself is kept.
        val kept = ActivityEvent.of("app.paused", at, "com.example.app", "has space")
        assertNotNull(kept)
        assertEquals("com.example.app", kept!!.app)
        assertNull(kept.component)
        assertNull(ActivityEvent.of("app.paused", at, "com.example.app", "-leading")!!.component)
        assertEquals("com.foo/.Bar$1", ActivityEvent.of("app.paused", at, "com.foo", "com.foo/.Bar$1")!!.component)

        // Non-app phone events never carry app/component; unknown types are ignored.
        val screen = ActivityEvent.of("screen.on", at, "com.example.app", "com.example.app/.MainActivity")!!
        assertNull(screen.app)
        assertNull(screen.component)
        assertNull(ActivityEvent.of("app.interval", at, "com.example.app", null))
        assertNull(ActivityEvent.of("app.total", at, "com.example.app", null))
        assertNull(ActivityEvent.of("unknown.type", at, null, null))
        assertNull(ActivityEvent.of("app.resumed", 0, "com.example.app", null))

        // Builder drops invalid app events entirely and omits invalid components.
        val batch = buildOne(
            events = listOf(
                ActivityEvent.of("app.resumed", at, "com.example.app", "bad component")!!,
                ActivityEvent.of("app.resumed", at + 1, "1invalid", null) ?: ActivityEvent("app.resumed", at + 1, "1invalid", null),
            )
        ).single()
        val events = JsonParser.parseString(batch.canonicalJson()).asJsonObject.getAsJsonArray("events")
        assertEquals(1, events.size())
        assertFalse(events[0].asJsonObject.has("component"))
    }

    @Test
    fun eventTypeMappingCoversNinePhoneTypesAndIgnoresEverythingElse() {
        val expected = mapOf(
            UsageEvents.Event.ACTIVITY_RESUMED to "app.resumed",
            UsageEvents.Event.ACTIVITY_PAUSED to "app.paused",
            UsageEvents.Event.ACTIVITY_STOPPED to "app.stopped",
            UsageEvents.Event.SCREEN_INTERACTIVE to "screen.on",
            UsageEvents.Event.SCREEN_NON_INTERACTIVE to "screen.off",
            UsageEvents.Event.KEYGUARD_SHOWN to "lock.shown",
            UsageEvents.Event.KEYGUARD_HIDDEN to "lock.hidden",
            UsageEvents.Event.DEVICE_STARTUP to "device.started",
            UsageEvents.Event.DEVICE_SHUTDOWN to "device.stopped",
        )
        assertEquals(ActivityContract.PHONE_EVENT_TYPES, expected.values.toSet())
        for ((raw, wire) in expected) assertEquals(wire, UsageEventMapping.wireType(raw))
        // Everything else is ignored: e.g. notification, configuration, foreground service, none.
        val others = (0..40).filter { it !in expected.keys }
        assertTrue("expected unmapped event types to probe", others.isNotEmpty())
        for (other in others) {
            assertNull("event type $other must be ignored", UsageEventMapping.wireType(other))
        }
    }

    @Test
    fun batchBuildingSplitsUnderEventCoverageTotalAndBodyLimits() {
        val base = Instant.parse("2027-01-01T00:00:00Z").toEpochMilli()
        var counter = 0
        val ids: () -> String = { java.util.UUID.nameUUIDFromBytes("batch-${counter++}".toByteArray()).toString() }

        // >2000 events split into <=2000-event batches.
        val many = (0 until 2500).map { i ->
            ActivityEvent("app.resumed", base + i, "com.example.app${i % 50}", "com.example.app/.Main$i")
        }
        val eventBatches = ActivityBatchBuilder.build(device, "4.0.9", now, emptyList(), many, emptyList(), ids)
        assertTrue(eventBatches.size >= 2)
        assertTrue(eventBatches.all { it.events.size <= ActivityContract.MAX_EVENTS })
        assertEquals(2500, eventBatches.sumOf { it.events.size })
        for (batch in eventBatches) {
            val json = batch.canonicalJson()
            assertTrue(json.toByteArray().size <= ActivityContract.MAX_BODY_BYTES)
        }

        // >128 coverage windows split into <=128-window batches.
        val cov = (0 until 200).map { i ->
            ActivityCoverage(base + i * ActivityContract.WINDOW_MS, base + (i + 1) * ActivityContract.WINDOW_MS, "complete", 0)
        }
        val covBatches = ActivityBatchBuilder.build(device, "4.0.9", now, cov, emptyList(), emptyList(), ids)
        assertEquals(2, covBatches.size)
        assertEquals(listOf(128, 72), covBatches.map { it.coverage.size })

        // Combined max-length events + totals exceed 1 MiB and are split by the body bound.
        val longApp = "A" + "b".repeat(127)
        val longComponent = "c" + "d".repeat(127)
        val longEvents = (0 until 2000).map { i ->
            ActivityEvent("app.resumed", base + i, longApp, longComponent)
        }
        val longTotals = (0 until 2000).map { i ->
            val totalStart = Instant.parse("2020-01-01T00:00:00Z").toEpochMilli() + i * ActivityContract.DAY_MS
            ActivityTotal(
                longApp, "daily",
                totalStart,
                totalStart + ActivityContract.DAY_MS,
                1000L + i,
            )
        }
        val mixed = ActivityBatchBuilder.build(device, "4.0.9", now, emptyList(), longEvents, longTotals, ids)
        assertTrue("body cap must split the oversized run", mixed.size >= 2)
        assertEquals(2000, mixed.sumOf { it.events.size })
        assertEquals(2000, mixed.sumOf { it.totals.size })
        for (batch in mixed) {
            val obj = JsonParser.parseString(batch.canonicalJson()).asJsonObject
            assertTrue(obj.getAsJsonArray("coverage").size() <= ActivityContract.MAX_COVERAGE)
            assertTrue(obj.getAsJsonArray("events").size() <= ActivityContract.MAX_EVENTS)
            assertTrue(obj.getAsJsonArray("totals").size() <= ActivityContract.MAX_TOTALS)
            assertTrue(batch.canonicalJson().toByteArray(Charsets.UTF_8).size <= ActivityContract.MAX_BODY_BYTES)
        }

        // Maximum-length identifiers still fit the per-entry caps.
        val worstEvent = longEvents.first()
        val worstEventJson = JsonParser.parseString(
            ActivityBatchBuilder.build(device, "4.0.9", now, emptyList(), listOf(worstEvent), emptyList(), ids).single().canonicalJson()
        ).asJsonObject.getAsJsonArray("events")[0].toString()
        assertTrue(worstEventJson.toByteArray().size <= ActivityContract.MAX_EVENT_BYTES)
        val worstTotal = longTotals.first()
        val worstTotalJson = JsonParser.parseString(
            ActivityBatchBuilder.build(device, "4.0.9", now, emptyList(), emptyList(), listOf(worstTotal), ids).single().canonicalJson()
        ).asJsonObject.getAsJsonArray("totals")[0].toString()
        assertTrue(worstTotalJson.toByteArray().size <= ActivityContract.MAX_TOTAL_BYTES)
    }

    @Test
    fun totalsOnlyCompletedBucketsWithinServerBounds() {
        val day = ActivityContract.DAY_MS
        val completedStart = Instant.parse("2027-01-03T00:00:00Z").toEpochMilli()
        val completedEnd = completedStart + day
        val inProgressStart = Instant.parse("2027-01-04T00:00:00Z").toEpochMilli()
        val inProgressEnd = inProgressStart + day // after `now`
        val totals = listOf(
            ActivityTotal("com.example.ok", "daily", completedStart, completedEnd, 3_600_000, 2),
            ActivityTotal("com.example.inprogress", "daily", inProgressStart, inProgressEnd, 1000, null),
            ActivityTotal("com.example.tooLong", "daily", completedStart, completedEnd, 90_000_000, null),
            ActivityTotal("com.example.weeklyLarge", "weekly", completedStart, completedStart + 9 * day, 1000, null),
            ActivityTotal("com.example.unknown", "hourly", completedStart, completedStart + 3_600_000, 0, null),
            ActivityTotal("com.example.zero", "daily", completedStart, completedEnd, 0, null),
            ActivityTotal("com.example.launchOnly", "daily", completedStart, completedEnd, 0, 2),
            ActivityTotal("com.example.negative", "daily", completedStart, completedEnd, -1, null),
        )
        val batches = ActivityBatchBuilder.build(device, "4.0.9", now, emptyList(), emptyList(), totals, batchIdFactory = { batchId })
        val kept = JsonParser.parseString(batches.single().canonicalJson()).asJsonObject.getAsJsonArray("totals")
            .map { it.asJsonObject.get("app").asString }.toSet()
        assertEquals(setOf("com.example.ok", "com.example.launchOnly"), kept)

        // Completed weekly/monthly/yearly buckets within their bounds are preserved as separate periods.
        val weekStart = Instant.parse("2026-12-28T00:00:00Z").toEpochMilli()
        val monthStart = Instant.parse("2026-12-01T00:00:00Z").toEpochMilli()
        val yearStart = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
        val periods = listOf(
            ActivityTotal("com.example.app", "daily", completedStart, completedEnd, 1000, null),
            ActivityTotal("com.example.app", "weekly", weekStart, weekStart + 7 * day, 2000, null),
            ActivityTotal("com.example.app", "monthly", monthStart, Instant.parse("2027-01-01T00:00:00Z").toEpochMilli(), 3000, null),
            ActivityTotal("com.example.app", "yearly", yearStart, Instant.parse("2027-01-01T00:00:00Z").toEpochMilli(), 4000, null),
        )
        val periodBatch = ActivityBatchBuilder.build(device, "4.0.9", now, emptyList(), emptyList(), periods, batchIdFactory = { batchId }).single()
        val byPeriod = JsonParser.parseString(periodBatch.canonicalJson()).asJsonObject.getAsJsonArray("totals")
            .associate { it.asJsonObject.get("period").asString to it.asJsonObject.get("ms").asLong }
        assertEquals(mapOf("daily" to 1000L, "weekly" to 2000L, "monthly" to 3000L, "yearly" to 4000L), byPeriod)
    }

    @Test
    fun coverageValidationDropsUnreadableNonZeroAndOversizedWindows() {
        val start = Instant.parse("2026-12-20T00:00:00Z").toEpochMilli()
        val end = start + ActivityContract.WINDOW_MS
        val coverage = listOf(
            ActivityCoverage(start, end, "complete", 0),
            ActivityCoverage(start, end, "partial", 5),
            ActivityCoverage(start + 10 * ActivityContract.WINDOW_MS, end + 10 * ActivityContract.WINDOW_MS, "denied", 3),
            ActivityCoverage(start + 20 * ActivityContract.WINDOW_MS, end + 20 * ActivityContract.WINDOW_MS, "unavailable", 1),
            ActivityCoverage(start + 30 * ActivityContract.WINDOW_MS, end + 30 * ActivityContract.WINDOW_MS, "expired", 1),
            ActivityCoverage(start + 40 * ActivityContract.WINDOW_MS, end + 40 * ActivityContract.WINDOW_MS, "unknown", 0),
            ActivityCoverage(end + 50 * ActivityContract.WINDOW_MS, start + 50 * ActivityContract.WINDOW_MS, "complete", 0),
            ActivityCoverage(start + 60 * ActivityContract.WINDOW_MS, start + 60 * ActivityContract.WINDOW_MS + ActivityContract.MAX_WINDOW_SPAN_MS + 1, "complete", 0),
            // Duplicate identity keeps the first count.
            ActivityCoverage(start, end, "complete", 9),
            // Read-only states with count 0 are valid.
            ActivityCoverage(start + 70 * ActivityContract.WINDOW_MS, end + 70 * ActivityContract.WINDOW_MS, "denied", 0),
            ActivityCoverage(start + 80 * ActivityContract.WINDOW_MS, end + 80 * ActivityContract.WINDOW_MS, "unavailable", 0),
            ActivityCoverage(start + 90 * ActivityContract.WINDOW_MS, end + 90 * ActivityContract.WINDOW_MS, "expired", 0),
        )
        val batch = ActivityBatchBuilder.build(device, "4.0.9", now, coverage, emptyList(), emptyList(), batchIdFactory = { batchId }).single()
        val arr = JsonParser.parseString(batch.canonicalJson()).asJsonObject.getAsJsonArray("coverage")
        val pairs = arr.map { it.asJsonObject.get("state").asString to it.asJsonObject.get("count").asInt }
        assertEquals(
            listOf(
                "complete" to 0,
                "partial" to 5,
                "denied" to 0,
                "unavailable" to 0,
                "expired" to 0,
            ),
            pairs,
        )
        assertFalse("read-only states must never carry a non-zero count", pairs.any { (s, c) ->
            s in ActivityContract.READ_ONLY_STATES && c != 0
        })
    }

    @Test
    fun timestampsAndWindowAlignmentAreDeterministicUtc() {
        assertEquals("1970-01-01T00:00:00Z", ActivityContract.ts(0))
        assertEquals("2027-01-04T12:00:05.200Z", ActivityContract.ts(Instant.parse("2027-01-04T12:00:05.200Z").toEpochMilli()))
        assertEquals("2027-01-04T12:00:00Z", ActivityContract.ts(Instant.parse("2027-01-04T12:00:00Z").toEpochMilli()))
        val six = ActivityContract.WINDOW_MS
        val noon = Instant.parse("2027-01-04T12:00:00Z").toEpochMilli()
        assertEquals(noon, ActivityContract.floorSixHour(noon))
        assertEquals(noon, ActivityContract.floorSixHour(noon + six - 1))
        assertEquals(noon - six, ActivityContract.floorSixHour(noon - 1))
    }

    @Test
    fun responseClassificationCoversContractStatuses() {
        val stored = ActivityResponseParser.classify(
            200,
            """{"batch_id":"b","batch_status":"stored","counts":{"coverage":{"stored":1}},"coverage":[{"index":0,"start":"s","end":"e","state":"complete","count":1,"status":"stored","code":"stored"}],"totals":[{"index":0,"key":"k","status":"duplicate","code":"duplicate"}],"events":[{"index":0,"key":"k","twin":0,"status":"conflict","code":"content_conflict"},{"index":1,"key":"k2","twin":0,"status":"refused","code":"suppressed"}]}""",
        )
        assertTrue(stored is ActivityPostResult.Ack)
        val ack = stored as ActivityPostResult.Ack
        assertEquals("stored", ack.batchStatus)
        assertEquals(setOf("stored", "duplicate", "conflict", "refused"), ack.entries.map { it.status }.toSet())

        val replay = ActivityResponseParser.classify(200, """{"batch_status":"replay","coverage":[],"events":[],"totals":[]}""")
        assertEquals("replay", (replay as ActivityPostResult.Ack).batchStatus)

        val suppressed = ActivityResponseParser.classify(
            200,
            """{"batch_status":"suppressed","coverage":[{"index":0,"status":"refused","code":"suppressed"}],"events":[],"totals":[]}""",
        )
        assertTrue(suppressed is ActivityPostResult.Suppressed)

        assertEquals(
            ActivityPostResult.BatchConflict(409, "batch_id_conflict"),
            ActivityResponseParser.classify(409, """{"detail":"batch_id_conflict"}"""),
        )
        assertEquals(
            ActivityPostResult.BatchConflict(409, "device_identity_conflict"),
            ActivityResponseParser.classify(409, """{"detail":"device_identity_conflict"}"""),
        )
        assertEquals(
            ActivityPostResult.StorageConflict(409, "storage_conflict"),
            ActivityResponseParser.classify(409, """{"detail":"storage_conflict"}"""),
        )
        assertEquals(
            ActivityPostResult.Disabled(503, "device_activity_disabled"),
            ActivityResponseParser.classify(503, """{"detail":"device_activity_disabled"}"""),
        )
        assertTrue(ActivityResponseParser.classify(429, "") is ActivityPostResult.Retryable)
        assertTrue(ActivityResponseParser.classify(500, "") is ActivityPostResult.Retryable)
        assertTrue(ActivityResponseParser.classify(502, "") is ActivityPostResult.Retryable)
        assertEquals(
            ActivityPostResult.AuthFailure(401, "unauthorized"),
            ActivityResponseParser.classify(401, """{"detail":"unknown key"}"""),
        )
        assertEquals(
            ActivityPostResult.AuthFailure(403, "domain_not_permitted"),
            ActivityResponseParser.classify(403, """{"detail":"domain_not_permitted"}"""),
        )
        assertEquals(
            ActivityPostResult.AuthFailure(403, "device_not_permitted"),
            ActivityResponseParser.classify(403, """{"detail":"device_not_permitted"}"""),
        )
        for (status in listOf(400, 413, 422)) {
            assertTrue(ActivityResponseParser.classify(status, """{"detail":"invalid_batch"}""") is ActivityPostResult.Permanent)
        }
        // A malformed or unknown 200 is retryable, never treated as an acknowledgement.
        assertTrue(ActivityResponseParser.classify(200, "not json") is ActivityPostResult.Retryable)
        assertTrue(ActivityResponseParser.classify(200, """{"batch_status":"weird"}""") is ActivityPostResult.Retryable)
        // An unmounted/not-yet-proxied route (404/405) keeps the spool instead of dropping data.
        assertTrue(ActivityResponseParser.classify(404, "") is ActivityPostResult.Retryable)
        assertTrue(ActivityResponseParser.classify(405, "") is ActivityPostResult.Retryable)
    }

    @Test
    fun wireSourceUsesOnlyAllowedPropertyNamesAndNoSensitiveFieldsOrAccessibilityApis() {
        val wire = File(repoRoot(), "app/src/main/java/com/example/watchdogbridge/data/activity/ActivityWire.kt").readText()
        val added = Regex("addProperty\\(\"([^\"]+)\"").findAll(wire).map { it.groupValues[1] }.toSet()
        assertTrue("unexpected addProperty names: ${added - allowedKeys}", allowedKeys.containsAll(added))
        for (forbidden in forbiddenKeys) {
            assertFalse("wire model must never serialize \"$forbidden\"", added.contains(forbidden))
        }
        // No free-text/notification/content getters anywhere in the activity package.
        val dir = File(repoRoot(), "app/src/main/java/com/example/watchdogbridge/data/activity")
        val sources = dir.listFiles { f -> f.name.endsWith(".kt") }!!.joinToString("\n") { it.readText() }
        for (banned in listOf(
            "\"title\"", "\"url\"", "\"text\"", "\"content\"", "\"note\"", "\"notification\"",
            "getContentDescription", "AccessibilityService", "BIND_ACCESSIBILITY_SERVICE",
            "android.accessibilityservice", "NotificationManager", "NotificationCompat", "getText(",
        )) {
            assertFalse("activity package must not use $banned", sources.contains(banned))
        }
        // UsageEvents reads only eventType/timeStamp/packageName/className.
        val source = File(dir, "ActivitySource.kt").readText()
        val eventReads = Regex("\\bevent\\.(\\w+)").findAll(source).map { it.groupValues[1] }.toSet()
        assertTrue("unexpected UsageEvents.Event field reads: $eventReads", eventReads.containsAll(setOf("eventType", "timeStamp", "packageName", "className")))
        assertTrue(eventReads.all { it in setOf("eventType", "timeStamp", "packageName", "className") })
    }

    @Test
    fun totalsBucketsCoverAndroidAggregateRetentionWithCompletedBucketsOnly() {
        val zone = java.time.ZoneOffset.UTC
        val now = Instant.parse("2027-07-15T12:00:00Z").toEpochMilli()
        val from = now - ActivityContract.MAX_LOOKBACK_MS // first-run 31-day lookback
        val buckets = TotalsBuckets.completed(now, from, zone)
        val byPeriod = buckets.groupBy { it.period }

        // Daily covers the collection range (~31 completed days).
        assertTrue(byPeriod.getValue("daily").size in 30..32)
        // Weekly extends beyond the 31-day range to Android's ~4-week retention.
        assertTrue("weekly buckets: ${byPeriod["weekly"]?.size}", byPeriod.getValue("weekly").size >= 4)
        assertTrue(byPeriod.getValue("weekly").size <= TotalsBuckets.MAX_WEEKLY)
        // Monthly reaches back ~6 months even on a mid-year first run.
        assertTrue("monthly buckets: ${byPeriod["monthly"]?.size}", byPeriod.getValue("monthly").size >= 6)
        assertTrue(byPeriod.getValue("monthly").size <= TotalsBuckets.MAX_MONTHLY)
        // Yearly includes the completed previous calendar year (2026), never the in-progress one.
        val years = byPeriod.getValue("yearly").map { Instant.ofEpochMilli(it.startMs).atZone(zone).year }
        assertEquals(listOf(2026), years)

        // Every bucket is completed (end <= now), non-empty, within the server's period bound,
        // overlaps the lookback/retention floor, and no bucket is duplicated.
        for (bucket in buckets) {
            assertTrue("${bucket.period} bucket must be completed", bucket.endMs <= now)
            assertTrue(bucket.endMs > bucket.startMs)
            assertTrue(
                "${bucket.period} span ${bucket.endMs - bucket.startMs}",
                bucket.endMs - bucket.startMs <= ActivityContract.PERIOD_MAX_SPAN_MS.getValue(bucket.period),
            )
            val floor = when (bucket.period) {
                "daily" -> from
                "weekly" -> minOf(from, now - TotalsBuckets.WEEKLY_LOOKBACK_MS)
                "monthly" -> minOf(from, now - TotalsBuckets.MONTHLY_LOOKBACK_MS)
                else -> minOf(from, now - TotalsBuckets.YEARLY_LOOKBACK_MS)
            }
            assertTrue("${bucket.period} bucket must overlap its retention floor", bucket.endMs > floor)
            assertTrue("unexpected period ${bucket.period}", bucket.period in ActivityContract.TOTAL_PERIODS)
        }
        assertEquals(buckets.size, buckets.map { Triple(it.period, it.startMs, it.endMs) }.toSet().size)
        assertEquals("bucket enumeration is deterministic", buckets, TotalsBuckets.completed(now, from, zone))

        // Mid-year and January clocks both include the completed previous calendar year.
        val jan = Instant.parse("2027-01-02T03:00:00Z").toEpochMilli()
        val janBuckets = TotalsBuckets.completed(jan, jan - ActivityContract.MAX_LOOKBACK_MS, zone)
        assertEquals(
            listOf(2026),
            janBuckets.filter { it.period == "yearly" }.map { Instant.ofEpochMilli(it.startMs).atZone(zone).year },
        )
        assertTrue(janBuckets.all { it.endMs <= jan })
        val jan2026 = Instant.parse("2026-01-02T03:00:00Z").toEpochMilli()
        val jan2026Buckets = TotalsBuckets.completed(jan2026, jan2026 - ActivityContract.MAX_LOOKBACK_MS, zone)
        assertEquals(
            listOf(2025),
            jan2026Buckets.filter { it.period == "yearly" }.map { Instant.ofEpochMilli(it.startMs).atZone(zone).year },
        )

        // An arbitrarily old collection range is bounded by the per-period caps.
        val huge = TotalsBuckets.completed(now, 0L, zone).groupBy { it.period }
        assertTrue(huge.getValue("daily").size <= TotalsBuckets.MAX_DAILY)
        assertTrue(huge.getValue("weekly").size <= TotalsBuckets.MAX_WEEKLY)
        assertTrue(huge.getValue("monthly").size <= TotalsBuckets.MAX_MONTHLY)
        assertTrue(huge.getValue("yearly").size <= TotalsBuckets.MAX_YEARLY)
        assertTrue(huge.values.flatten().all { it.endMs <= now })
    }
}
