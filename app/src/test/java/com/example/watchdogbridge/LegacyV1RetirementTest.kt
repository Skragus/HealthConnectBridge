package com.example.watchdogbridge

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.SyncStatus
import com.example.watchdogbridge.data.hc2.Hc2SyncRunner
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.data.local.DailySyncState
import com.example.watchdogbridge.worker.HealthConnectDailyWorker
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File

/** Permanent regression tests for the retired v1 upload path and missing hc/2 credential handling. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LegacyV1RetirementTest {
    private val prefsName = "watchdog_bridge_prefs"

    private fun resetWorkerSeams() {
        HealthConnectDailyWorker.databaseProvider = { AppDatabase.getDatabase(it) }
        HealthConnectDailyWorker.hc2RunnerFactory = { ctx, prefs, db -> Hc2SyncRunner(ctx, prefs, db) }
    }

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (!File(dir, "settings.gradle.kts").exists()) {
            dir = dir.parentFile ?: error("Repository root not found from ${System.getProperty("user.dir")}")
        }
        return dir
    }

    @Test
    fun missingHc2KeyStopsWithoutLegacyUploadOrRetry() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .clear()
            .putString("device_id", "legacy-device")
            .putString("api_key", "legacy-v1-key")
            .putInt("lookback_days", 7)
            .commit()
        var databaseRequested = false
        var runnerCreated = false
        HealthConnectDailyWorker.databaseProvider = {
            databaseRequested = true
            throw AssertionError("missing hc/2 key must stop before opening the database")
        }
        HealthConnectDailyWorker.hc2RunnerFactory = { _, _, _ ->
            runnerCreated = true
            throw AssertionError("missing hc/2 key must not run the hc/2 runner")
        }
        try {
            ShadowLog.clear()
            val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context).build()
            val result = worker.doWork()
            assertTrue("missing hc/2 key must return a non-retry failure", result is ListenableWorker.Result.Failure)
            assertFalse("missing hc/2 key must not schedule a retry loop", result is ListenableWorker.Result.Retry)
            assertFalse("no database work should start without hc/2", databaseRequested)
            assertFalse("no hc/2 runner should start without hc/2", runnerCreated)
            // CONTRACT C2: the worker logs the missing hc/2 key reason, not a legacy v1 error.
            val logs = ShadowLog.getLogs()
            assertTrue(
                "missing hc/2 key must log SyncStatus.MISSING_HC2_KEY_REASON under Hc2Sync",
                logs.any {
                    it.tag == "Hc2Sync" &&
                        it.msg == SyncStatus.MISSING_HC2_KEY_REASON &&
                        it.type == Log.WARN
                },
            )
            // The stored legacy key alone never enables upload.
            assertFalse(PreferencesRepository(context).isHc2Configured())
        } finally {
            resetWorkerSeams()
        }
    }

    @Test
    fun legacyV1UploadImplementationIsRemoved() {
        val root = repoRoot()
        val gone = listOf(
            "app/src/main/java/com/example/watchdogbridge/network/IngestApi.kt",
            "app/src/main/java/com/example/watchdogbridge/network/NetworkClient.kt",
            "app/src/main/java/com/example/watchdogbridge/data/model/Models.kt",
            "app/src/main/java/com/example/watchdogbridge/util/DataHasher.kt",
            "app/src/main/java/com/example/watchdogbridge/data/SamsungHealthRepository.kt",
            "app/src/main/java/com/example/watchdogbridge/worker/SamsungHealthDailyWorker.kt",
            "app/libs/samsung-health-data-api-1.0.0.aar",
            "app/src/main/new.sh",
            "app/src/main/new2.sh",
            "app/src/main/new3.sh",
            "app/src/main/new4.sh",
        )
        for (path in gone) {
            assertFalse("v1-only file must be removed: $path", File(root, path).exists())
        }
        val forbidden = listOf("/v1/ingest", "IngestApi", "NetworkClient", "DailyIngestRequest", "DataHasher", "SamsungHealth")
        val sources = File(root, "app/src/main").walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .toList()
        for (file in sources) {
            val text = file.readText()
            for (needle in forbidden) {
                assertFalse(
                    "retired v1 reference '$needle' remains in ${file.relativeTo(root)}",
                    text.contains(needle),
                )
            }
        }
        assertFalse(
            "build.gradle.kts must not define the retired v1 API_KEY build config",
            File(root, "app/build.gradle.kts").readText().contains("API_KEY"),
        )
    }

    @Test
    fun appStatusReportsMissingHc2KeyNotLegacyApiKey() {
        assertTrue(SyncStatus.MISSING_HC2_KEY.contains("hc/2"))
        assertTrue(SyncStatus.MISSING_HC2_KEY.contains("missing", ignoreCase = true))
        assertEquals(SyncStatus.MISSING_HC2_KEY, SyncStatus.initialStatus(hc2Configured = false))
        assertEquals("Historical sync runs every 6 hours", SyncStatus.initialStatus(hc2Configured = true))
        assertTrue(SyncStatus.transport(hc2Configured = false).contains("hc/2 sync credential missing"))
        assertFalse(SyncStatus.transport(hc2Configured = false).contains("legacy daily snapshot"))
        assertEquals("hc/2 per-type receipts", SyncStatus.transport(hc2Configured = true))

        val main = File(
            repoRoot(),
            "app/src/main/java/com/example/watchdogbridge/MainActivity.kt",
        ).readText()
        // Wiring guard only: MainActivity is a Compose activity whose status is not reachable in
        // unit tests without Compose test deps, so behaviour is asserted through SyncStatus above
        // and the worker/preferences tests; these source assertions just keep the wiring intact.
        assertTrue("MainActivity must report the missing hc/2 key on launch", main.contains("SyncStatus.initialStatus"))
        assertTrue("sync precondition must be the hc/2 credential", main.contains("if (!prefs.isHc2Configured())"))
        assertTrue("sync status must use the hc/2 transport label", main.contains("SyncStatus.transport"))
        assertFalse("old API-key prerequisite must be gone", main.contains("Save your API key before syncing"))
    }

    @Test
    fun storedPreferencesAndSyncHistorySurviveMissingCredentialRun() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .clear()
            .putString("device_id", "preserved-device")
            .putString("api_key", "preserved-legacy-key")
            .putInt("lookback_days", 14)
            .commit()
        val prefs = PreferencesRepository(context)
        val database = AppDatabase.testInstance(context)
        HealthConnectDailyWorker.databaseProvider = { database }
        HealthConnectDailyWorker.hc2RunnerFactory = { _, _, _ ->
            throw AssertionError("missing hc/2 key must not run the hc/2 runner")
        }
        try {
            database.dailySyncStateDao().insertOrUpdate(
                DailySyncState(
                    date = "2026-12-25",
                    dataHash = "surviving-hash",
                    lastSyncedAt = 4242,
                )
            )
            val worker = TestListenableWorkerBuilder<HealthConnectDailyWorker>(context).build()
            val result = worker.doWork()
            assertTrue(result is ListenableWorker.Result.Failure)

            assertEquals("preserved-device", prefs.getDeviceId())
            assertEquals("store-preserved-device", prefs.getEpoch())
            assertEquals("preserved-legacy-key", prefs.getApiKey())
            assertEquals(14, prefs.getLookbackDays())
            assertFalse(prefs.isHc2Configured())

            val row = database.dailySyncStateDao().getSyncState("2026-12-25")
            assertEquals("surviving-hash", row?.dataHash)
            assertEquals(4242L, row?.lastSyncedAt)

            // Adding the hc/2 credential preserves every existing preference and sync row.
            prefs.setV2ApiKey("hc2-key")
            assertTrue(prefs.isHc2Configured())
            assertEquals("preserved-device", prefs.getDeviceId())
            assertEquals("preserved-legacy-key", prefs.getApiKey())
            assertEquals(14, prefs.getLookbackDays())
            assertEquals("surviving-hash", database.dailySyncStateDao().getSyncState("2026-12-25")?.dataHash)
        } finally {
            resetWorkerSeams()
            database.close()
        }
    }
}
