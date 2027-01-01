package com.example.watchdogbridge

import com.example.healthconnectbridge.BuildConfig
import com.example.watchdogbridge.data.hc2.AGGREGATE_TYPE
import com.example.watchdogbridge.data.hc2.CanonicalJson
import com.example.watchdogbridge.data.hc2.HC2_CONTRACT
import com.example.watchdogbridge.data.hc2.HC2_RECORD_TYPES
import com.example.watchdogbridge.data.hc2.Hc2Json
import com.example.watchdogbridge.data.hc2.Hc2SyncEngine
import com.example.watchdogbridge.data.hc2.Window
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * Permanent guards for enduring clauses in CONTRACT.md. These are static or
 * pure JVM checks of contract wiring that is otherwise only exercised against
 * a real Health Connect provider or GitHub Actions; change the contract and
 * this test together when a clause is intentionally revised.
 */
class ContractInvariantsTest {
    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (!File(dir, "settings.gradle.kts").exists()) {
            dir = dir.parentFile ?: error("Repository root not found from ${System.getProperty("user.dir")}")
        }
        return dir
    }

    private fun repoFile(path: String): String = File(repoRoot(), path).readText()

    private fun workflowSteps(): List<String> {
        val text = repoFile(".github/workflows/android.yml")
        return text.split(Regex("(?m)^      - ")).drop(1)
    }

    @Test
    fun hc2DeclaresTwentySevenTypesIncludingStepsAggregate() {
        assertEquals("hc/2", HC2_CONTRACT)
        assertEquals("StepsAggregate", AGGREGATE_TYPE)
        assertEquals(26, HC2_RECORD_TYPES.size)
        assertEquals(HC2_RECORD_TYPES.size, HC2_RECORD_TYPES.toSet().size)
        assertFalse(AGGREGATE_TYPE in HC2_RECORD_TYPES)
        for (type in HC2_RECORD_TYPES) {
            assertTrue("missing read permission for $type", Hc2SyncEngine.readPermission(type) != null)
        }
        assertTrue("permission list must cover every declared record type",
            HC2_RECORD_TYPES.all { Hc2SyncEngine.readPermission(it)?.startsWith("android.permission.health.READ_") == true })
    }

    @Test
    fun hc2RequestEnvelopeCarriesProducerBindingAndDeclaredType() {
        val window = Window(Instant.parse("2026-09-12T00:00:00Z"), Instant.parse("2026-09-13T00:00:00Z"))
        val recordsUnit = JsonParser.parseString(
            Hc2Json.recordsUnit(
                "SleepSessionRecord", "req-1", "store-A", "phone-1",
                Instant.parse("2026-09-13T03:00:00Z"), window, "complete",
                listOf(JsonParser.parseString("""{"metadata":{"id":"night"}}""")),
            )
        ).asJsonObject
        assertEquals("hc/2", recordsUnit.get("contract").asString)
        assertEquals("store-A", recordsUnit.get("epoch").asString)
        assertEquals("phone-1", recordsUnit.get("device").asString)
        assertEquals("SleepSessionRecord", recordsUnit.get("type").asString)
        assertEquals("req-1", recordsUnit.get("request_id").asString)
        assertEquals("2026-09-12T00:00:00Z", recordsUnit.get("start").asString)
        assertEquals("2026-09-13T00:00:00Z", recordsUnit.get("end").asString)
        assertEquals(1, recordsUnit.getAsJsonArray("records").size())

        val delete = JsonParser.parseString(
            Hc2Json.deleteUnit(
                "SleepSessionRecord", "req-2", "store-A", "phone-1",
                Instant.parse("2026-09-13T03:00:00Z"), window, listOf("gone-1"),
            )
        ).asJsonObject
        assertEquals("gone-1", delete.getAsJsonArray("records").single().asJsonObject.get("delete").asString)

        val aggregate = Hc2Json.aggregateRecord(8050, window)
        assertEquals("all", aggregate.get("origins").asString)
        assertEquals(8050, aggregate.get("count").asInt)
        assertEquals("2026-09-12T00:00:00Z", aggregate.get("startTime").asString)
        assertEquals("2026-09-13T00:00:00Z", aggregate.get("endTime").asString)

        val emitted = Hc2Json.confirmUnit(
            "SleepSessionRecord", "req-3", "store-A", "phone-1",
            Instant.parse("2026-09-13T03:00:00Z"), window, "digest",
        )
        assertEquals(emitted, CanonicalJson.canonical(JsonParser.parseString(emitted)))
    }

    @Test
    fun changesFeedsAreScopedToFourCoreTypes() {
        assertEquals(
            setOf("StepsRecord", "SleepSessionRecord", "WeightRecord", "NutritionRecord"),
            Hc2SyncEngine.CHANGES_TYPES,
        )
    }

    @Test
    fun providerBackendPagesPacesAndRetriesQuotaOnce() {
        val source = repoFile(
            "app/src/main/java/com/example/watchdogbridge/data/hc2/HealthConnectHc2Backend.kt"
        )
        assertTrue("readRecords must pass pageToken on every page",
            Regex("""pageToken\s*=\s*token""").containsMatchIn(source))
        assertTrue("records page pacing missing", source.contains("pace(800)"))
        assertTrue("aggregate pacing missing", source.contains("pace(300)"))
        assertTrue("changes pacing missing", source.contains("pace(200)"))
        assertTrue("quota retry delay missing", source.contains("delay(40_000)"))
        assertTrue("quota retry must be bounded to one retry", source.contains("attempt == 1 && isQuota(error)"))
        assertTrue("permission cache missing", source.contains("20_000"))
    }

    @Test
    fun apiBindsProducerHeadersAndKeepsCredentialsOutOfLogs() {
        val source = repoFile(
            "app/src/main/java/com/example/watchdogbridge/network/Hc2Api.kt"
        )
        assertTrue(source.contains("X-API-Key"))
        assertTrue(source.contains("X-Source-ID"))
        assertTrue(source.contains("\"watchdogbridge\""))
        assertTrue(source.contains("v2/ingest/health-connect"))
        assertTrue(source.contains("v2/bridge/sync-requests/next"))
        assertTrue(source.contains("/result"))
        assertFalse("Hc2Api must not log payloads or credentials", source.contains("Log."))
    }

    @Test
    fun upgradeAndLegacySwitchHaveNoDestructiveFallback() {
        val database = repoFile("app/src/main/java/com/example/watchdogbridge/data/local/AppDatabase.kt")
        assertFalse(database.contains("fallbackToDestructiveMigration"))
        assertTrue(database.contains("MIGRATION_1_2"))
        assertTrue(database.contains("MIGRATION_2_3"))
        assertTrue(database.contains("MIGRATION_3_4"))
        assertTrue(database.contains("MIGRATION_4_5"))
        assertTrue("database builder must wire additive migrations 1->2, 2->3, 3->4 and 4->5",
            database.contains(".addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)"))
        assertTrue("v2->v3 must only add the bounded read spool table",
            database.contains("hc2_read_spool"))
        assertTrue("v3->v4 must only add the opt-in export queue tables",
            database.contains("hc2_export_queue") && database.contains("hc2_exported_record"))
        assertTrue("v4->v5 must only add the opt-in activity tables",
            database.contains("activity_spool") && database.contains("activity_window") &&
                database.contains("activity_excluded_package") && database.contains("activity_state") &&
                database.contains("activity_suppressed_window"))
        val worker = repoFile("app/src/main/java/com/example/watchdogbridge/worker/HealthConnectDailyWorker.kt")
        assertTrue(worker.contains("if (prefs.isHc2Configured())"))
        assertTrue(worker.contains("runHc2("))
    }

    @Test
    fun backendRecordTypeMapCoversEveryDeclaredType() {
        val source = repoFile(
            "app/src/main/java/com/example/watchdogbridge/data/hc2/HealthConnectHc2Backend.kt"
        )
        for (type in HC2_RECORD_TYPES) {
            assertTrue(
                "HealthConnectHc2Backend.recordTypes is missing $type",
                Regex("""\b${Regex.escape(type)}::class\b""").containsMatchIn(source),
            )
        }
    }

    @Test
    fun exportOutboundIsOptInHeaderBoundAndEchoSafe() {
        val api = repoFile("app/src/main/java/com/example/watchdogbridge/data/export/ExportApi.kt")
        assertTrue(api.contains("X-API-Key"))
        assertTrue(api.contains("X-Source-ID"))
        assertTrue(api.contains("\"watchdogbridge\""))
        assertTrue(api.contains("api/hc-export/pending"))
        assertTrue(api.contains("api/hc-export/receipts"))
        assertTrue(api.contains("EXPORT_RECEIPT_LIMIT"))
        assertTrue(api.contains("EXPORT_RECEIPT_MAX_BYTES"))
        assertFalse("export transport must not log payloads or food names", api.contains("Log."))

        val prefs = repoFile("app/src/main/java/com/example/watchdogbridge/data/PreferencesRepository.kt")
        assertTrue("export switch must default OFF", prefs.contains("getBoolean(KEY_EXPORT_ENABLED, false)"))

        val worker = repoFile("app/src/main/java/com/example/watchdogbridge/worker/HealthConnectDailyWorker.kt")
        assertTrue(worker.contains("runExportPass("))
        assertTrue(worker.contains("if (!prefs.isExportEnabled())"))
        assertFalse("export logs must not include record JSON", worker.contains("status.recordJson"))

        val manifest = repoFile("app/src/main/AndroidManifest.xml")
        assertTrue(manifest.contains("android.permission.health.WRITE_NUTRITION"))
        val repository = repoFile("app/src/main/java/com/example/watchdogbridge/data/HealthConnectRepository.kt")
        assertTrue(repository.contains("getWritePermission(NutritionRecord::class)"))

        val backend = repoFile("app/src/main/java/com/example/watchdogbridge/data/hc2/HealthConnectHc2Backend.kt")
        assertTrue("inbound nutrition read must skip own records", backend.contains("isOwnNutritionRecord"))
        assertTrue(backend.contains("EXPORT_CLIENT_PREFIX"))
        assertTrue(backend.contains("kclass == NutritionRecord::class"))
        val engine = repoFile("app/src/main/java/com/example/watchdogbridge/data/hc2/Hc2SyncEngine.kt")
        assertTrue("hc/2 delete drain must filter own exported record ids", engine.contains("ownedRecordFilter"))
    }

    @Test
    fun activityCollectionIsOptInPrivacyFilteredAndIndependentOfHealthSync() {
        val prefs = repoFile("app/src/main/java/com/example/watchdogbridge/data/PreferencesRepository.kt")
        assertTrue("activity switch must default OFF (owner consent)",
            prefs.contains("getBoolean(KEY_ACTIVITY_ENABLED, false)"))
        assertTrue("dedicated activity credential must be stored separately from api_key_v2",
            prefs.contains("KEY_ACTIVITY_API_KEY = \"api_key_activity\""))
        assertTrue("activity status line must stay counts/state only",
            prefs.contains("pending batches:") && prefs.contains("stalled:"))

        val api = repoFile("app/src/main/java/com/example/watchdogbridge/data/activity/ActivityApi.kt")
        assertTrue(api.contains("X-API-Key"))
        assertTrue(api.contains("v1/ingest/device-activity"))
        assertTrue("parser must treat suppressed batches as terminal",
            api.contains("ActivityPostResult.Suppressed"))
        assertFalse("activity transport must not log payloads or credentials", api.contains("Log."))

        val runner = repoFile("app/src/main/java/com/example/watchdogbridge/data/activity/ActivityCollectRunner.kt")
        assertTrue("cursor advances only when every spooled batch was acknowledged",
            runner.contains("spooledIds.all { it in drain.ackedIds }"))
        assertTrue("cursor advance requires stored/replay acknowledgement",
            runner.contains("drain.status == \"ok\""))
        assertTrue("48-hour overlap is re-read", runner.contains("OVERLAP_MS"))
        assertTrue("suppressed batches are dropped terminally", runner.contains("ActivityPostResult.Suppressed"))
        assertTrue("only complete and expired windows are cursor-eligible; denied/unavailable/partial never advance",
            runner.contains("it.state == \"complete\" || it.state == \"expired\""))
        assertTrue("totals read failure must not be swallowed into an empty list",
            runner.contains("rawTotals == null") && runner.contains("readState = \"unavailable\""))
        assertTrue("expired check must consider any overlapping completed total period",
            runner.contains("total.ms > 0 && total.startMs < window.endMs && total.endMs > window.startMs"))
        assertTrue("stalled batches retry after a bounded cooldown",
            runner.contains("STALLED_RETRY_MS") && runner.contains("store.releaseStalled(nowMs)"))
        assertTrue("suppressed batches fence their windows durably",
            runner.contains("putSuppressedWindows") && runner.contains("store.suppressedWindows()"))
        assertTrue("off switch makes no store/provider/network call first", runner.contains("if (!enabled) return ActivityRunStatus(status = \"disabled\")"))

        val source = repoFile("app/src/main/java/com/example/watchdogbridge/data/activity/ActivitySource.kt")
        assertTrue("totals lookbacks cover Android aggregate retention beyond the collection range",
            source.contains("TotalsBuckets") && source.contains("WEEKLY_LOOKBACK_MS") &&
                source.contains("MONTHLY_LOOKBACK_MS") && source.contains("YEARLY_LOOKBACK_MS"))
        assertTrue("production aggregate read must return null on provider failure, never an empty list",
            source.contains("override fun readTotals(fromMs: Long, nowMs: Long): List<RawAppTotal>?"))
        assertTrue("a missing UsageStatsManager is an explicit aggregate read failure",
            source.contains("val manager = usage ?: return null"))
        assertTrue("any bucket failure must fail the whole aggregate read",
            source.contains("if (!collect(") && source.contains("): Boolean") && source.contains("?: return false"))
        assertTrue("an out-of-range aggregate fails closed instead of being skipped",
            source.contains("if (ms < 0 || ms > span) return false"))
        assertFalse("collect must not swallow a failed aggregate query into an empty skip",
            source.contains("} ?: return\n") || source.contains("} ?: return\r\n"))

        val worker = repoFile("app/src/main/java/com/example/watchdogbridge/worker/ActivityCollectWorker.kt")
        assertTrue(worker.contains("if (!prefs.isActivityCollectionEnabled())"))
        assertTrue(worker.contains("prefs.getActivityApiKey().isBlank()"))
        assertFalse("activity worker must not share the health sync mutex/code path",
            worker.contains("syncMutex") || worker.contains("runHc2(") || worker.contains("Hc2SyncRunner"))

        val healthWorker = repoFile("app/src/main/java/com/example/watchdogbridge/worker/HealthConnectDailyWorker.kt")
        assertFalse("health sync must never reference activity collection",
            healthWorker.contains("ActivityCollect") || healthWorker.contains("data.activity"))

        val workerUtil = repoFile("app/src/main/java/com/example/watchdogbridge/worker/WorkerUtil.kt")
        assertTrue(workerUtil.contains("ACTIVITY_PERIODIC_NAME = \"ActivityCollect\""))
        assertTrue("activity job is a separate six-hour periodic job",
            workerUtil.contains("PeriodicWorkRequestBuilder<ActivityCollectWorker>(6, TimeUnit.HOURS"))
        assertTrue("reboot/upgrade reconciliation keeps one activity job",
            workerUtil.contains("enqueueUniquePeriodicWork(ACTIVITY_PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)"))
        assertTrue(workerUtil.contains("setRequiresBatteryNotLow(true)"))
        assertTrue(workerUtil.contains("BackoffPolicy.EXPONENTIAL"))
        assertTrue("activity scheduling never goes through the health mutex",
            workerUtil.contains("fun scheduleActivityCollection(") && workerUtil.contains("fun enqueueActivityNow("))

        val ui = repoFile("app/src/main/java/com/example/watchdogbridge/MainActivity.kt")
        assertTrue(ui.contains("Android Activity History"))
        assertTrue(ui.contains("Settings.ACTION_USAGE_ACCESS_SETTINGS"))
        assertTrue(ui.contains("isActivityCollectionEnabled()"))
        assertTrue(ui.contains("normalizeApp("))
        assertTrue("UI offers an explicit stalled-batch recovery action", ui.contains("Retry Stalled Batches") && ui.contains("ActivityRecovery.retryStalled("))
        val recovery = repoFile("app/src/main/java/com/example/watchdogbridge/data/activity/ActivityRecovery.kt")
        assertTrue("owner retry resets stalled rows and enqueues an immediate one-time run",
            recovery.contains("dao.resetStalled()") && recovery.contains("WorkerUtil.enqueueActivityNow(context)"))

        val manifest = repoFile("app/src/main/AndroidManifest.xml")
        assertTrue("Android requires PACKAGE_USAGE_STATS for the app to be listed under Usage access and for AppOps GET_USAGE_STATS to return MODE_ALLOWED",
            manifest.contains("android.permission.PACKAGE_USAGE_STATS"))
        assertTrue("PACKAGE_USAGE_STATS is a protected permission and must carry the lint ignore",
            manifest.contains("tools:ignore=\"ProtectedPermissions\""))
        assertFalse("no AccessibilityService may be declared",
            manifest.contains("AccessibilityService") || manifest.contains("BIND_ACCESSIBILITY_SERVICE") ||
                manifest.contains("accessibilityservice"))
        assertFalse("no notification-listener or content permissions may be declared",
            manifest.contains("BIND_NOTIFICATION_LISTENER_SERVICE") || manifest.contains("READ_SMS") ||
                manifest.contains("READ_CONTACTS") || manifest.contains("READ_CALL_LOG") ||
                manifest.contains("RECORD_AUDIO"))

        val readme = repoFile("docs/ACTIVITY_COLLECTION.md")
        assertTrue(readme.contains("device.activity/1"))
        assertTrue(readme.contains("48"))
        assertTrue(readme.contains("expired"))
        assertTrue(readme.contains("Accessibility"))
    }

    @Test
    fun weeklyComparisonIsReadOnlyOptInAndHonestAboutIncompleteReads() {
        val prefs = repoFile("app/src/main/java/com/example/watchdogbridge/data/PreferencesRepository.kt")
        assertTrue("weekly comparison gate must be persisted", prefs.contains("KEY_COMPARISON_LAST_AT"))
        assertTrue(prefs.contains("isComparisonDue"))
        assertTrue("status line must show last export, waiting, failed and both permissions",
            prefs.contains("last export:") && prefs.contains("write permission:") && prefs.contains("read permission:"))
        assertTrue("comparison status line must show last comparison and completeness",
            prefs.contains("comparisonStatusLine()") && prefs.contains("last comparison:") && prefs.contains("incomplete"))

        val worker = repoFile("app/src/main/java/com/example/watchdogbridge/worker/HealthConnectDailyWorker.kt")
        assertTrue(worker.contains("runComparisonPass("))
        assertTrue("comparison is off unless export is opted in", worker.contains("if (!prefs.isExportEnabled())"))
        assertTrue("comparison is gated to at most once per 7 days", worker.contains("if (!prefs.isComparisonDue(now))"))
        assertTrue("comparison runs after the export pass", worker.indexOf("runExportPass(prefs, database)") < worker.indexOf("runComparisonPass(prefs, database)"))
        assertFalse("comparison logs must not include record JSON", worker.contains("status.recordJson"))

        val provider = repoFile("app/src/main/java/com/example/watchdogbridge/data/comparison/ComparisonProvider.kt")
        assertTrue("readback must filter to own nutrition records", provider.contains("isOwnNutritionRecord"))
        assertTrue("readback must page with pageToken", Regex("""pageToken\s*=\s*token""").containsMatchIn(provider))
        assertFalse("comparison provider must be read-only toward Health Connect",
            Regex("""\b(insertRecords|updateRecord|deleteRecords)\b""").containsMatchIn(provider))
        val models = repoFile("app/src/main/java/com/example/watchdogbridge/data/comparison/ComparisonModels.kt")
        assertTrue(models.contains("EXPORT_CLIENT_PREFIX"))
        assertFalse("own record model must not carry a food name", models.contains("val name"))

        val report = repoFile("app/src/main/java/com/example/watchdogbridge/data/comparison/ComparisonReport.kt")
        assertTrue(report.contains("COMPARISON_MAX_RECORDS_PER_DAY") && report.contains("COMPARISON_MAX_RECORDS_TOTAL"))
        assertTrue(report.contains("\"client_record_id\"") && report.contains("\"hc_record_id\"") &&
            report.contains("\"version\"") && report.contains("\"calories_kcal\"") && report.contains("\"complete\""))
        assertFalse("comparison report must never include a food name field", report.contains("\"name\""))
        val runner = repoFile("app/src/main/java/com/example/watchdogbridge/data/comparison/ComparisonRunner.kt")
        assertTrue("comparison covers the 30-day inclusive UTC window", runner.contains("COMPARISON_RANGE_DAYS - 1L") && runner.contains("rangeEnd.plusDays(1)"))
        assertTrue("comparison never retries in a tight loop: one send per run", Regex("""sendComparison\(body\)""").containsMatchIn(runner))

        val api = repoFile("app/src/main/java/com/example/watchdogbridge/data/export/ExportApi.kt")
        assertTrue(api.contains("api/hc-export/comparison"))
        assertTrue(api.contains("COMPARISON_MAX_BYTES"))
        assertFalse("export transport must not log payloads or food names", api.contains("Log."))

        val ui = repoFile("app/src/main/java/com/example/watchdogbridge/MainActivity.kt")
        assertTrue("Settings shows export and comparison state", ui.contains("exportStatusLine()") && ui.contains("comparisonStatusLine()"))
        val contractDoc = repoFile("docs/NUTRITION_EXPORT.md")
        assertTrue(contractDoc.contains("api/hc-export/comparison"))
        assertTrue(contractDoc.contains("incomplete"))
        assertTrue(contractDoc.contains("No food names"))
    }

    @Test
    fun workflowGatesSigningSecretsBehindVersionTagPush() {
        val steps = workflowSteps()
        val secretSteps = steps.filter { it.contains("secrets.ANDROID_") }
        assertTrue("expected signing-secret steps", secretSteps.isNotEmpty())
        for (step in secretSteps) {
            assertTrue(
                "step using Android signing secrets is not gated to a v* tag push: ${step.take(80)}",
                step.contains("if: github.event_name == 'push' && startsWith(github.ref, 'refs/tags/v')"),
            )
        }
        val unitTest = steps.first { it.contains("testProdDebugUnitTest") }
        assertFalse(unitTest.contains("secrets."))
        val publish = steps.first { it.contains("gh release create") }
        assertTrue(publish.contains("if: startsWith(github.ref, 'refs/tags/v')"))
        assertTrue(publish.contains("test \"\$GITHUB_REF_NAME\" = \"v\${{ steps.package.outputs.version_name }}\""))
        val prepare = steps.first { it.contains("ANDROID_KEYSTORE_BASE64") }
        assertTrue(prepare.contains("secrets.ANDROID_KEYSTORE_BASE64"))
    }

    @Test
    fun localCheckMatchesCiUnitTestStepAndNeedsNoSecrets() {
        val check = repoFile("scripts/check.sh")
        assertTrue(check.contains("./gradlew --no-daemon testProdDebugUnitTest"))
        assertFalse(check.contains("assembleProdRelease"))
        assertFalse(check.contains("secrets."))
        val workflow = repoFile(".github/workflows/android.yml")
        assertTrue(workflow.contains("./gradlew --no-daemon testProdDebugUnitTest"))
    }

    @Test
    fun releaseSignerAndPackageIdentityArePinnedEverywhere() {
        val expectedSigner = "9ce556dcb4be44470da0f5f6399c1d858e8ba1d4b4c690158efb381ef1471575"
        assertEquals("com.example.watchdogbridge", BuildConfig.APPLICATION_ID)
        assertEquals(expectedSigner, BuildConfig.EXPECTED_SIGNER_SHA256)
        val workflow = repoFile(".github/workflows/android.yml")
        assertTrue(workflow.contains(expectedSigner))
        assertTrue(workflow.contains("package: name='com.example.watchdogbridge'"))
        val gradle = repoFile("app/build.gradle.kts")
        assertNotNull(Regex("""applicationId\s*=.*com\.example\.watchdogbridge""").find(gradle))
    }
}
