package com.example.watchdogbridge

import android.app.Application
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.watchdogbridge.data.local.ActivityExcludedPackage
import com.example.watchdogbridge.data.local.ActivityRuntimeState
import com.example.watchdogbridge.data.local.ActivitySpoolBatch
import com.example.watchdogbridge.data.local.ActivitySuppressedWindow
import com.example.watchdogbridge.data.local.ActivityWindowStateRow
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.data.local.DailySyncState
import com.example.watchdogbridge.data.local.DailySyncStateDao
import com.example.watchdogbridge.data.local.ExportDao
import com.example.watchdogbridge.data.local.Hc2ChangeToken
import com.example.watchdogbridge.data.local.Hc2Dao
import com.example.watchdogbridge.data.local.Hc2ExportQueueRow
import com.example.watchdogbridge.data.local.Hc2ExportedRecord
import com.example.watchdogbridge.data.local.Hc2PendingAck
import com.example.watchdogbridge.data.local.Hc2PendingUnit
import com.example.watchdogbridge.data.local.Hc2SpoolPage
import com.example.watchdogbridge.data.local.Hc2WindowState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Room 4 -> 5 is additive: every existing row survives and the new activity tables work. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ActivityMigrationTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Database(
        entities = [
            DailySyncState::class,
            Hc2PendingUnit::class,
            Hc2WindowState::class,
            Hc2ChangeToken::class,
            Hc2PendingAck::class,
            Hc2SpoolPage::class,
            Hc2ExportQueueRow::class,
            Hc2ExportedRecord::class,
        ],
        version = 4,
        exportSchema = false,
    )
    abstract class V4Database : RoomDatabase() {
        abstract fun dailySyncStateDao(): DailySyncStateDao
        abstract fun hc2Dao(): Hc2Dao
        abstract fun exportDao(): ExportDao
    }

    @Test
    fun upgradesV4ToV5AdditivelyKeepingEveryExistingRow() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "migration-v4-v5-test.db"
        val path = context.getDatabasePath(name).also { it.parentFile?.mkdirs() }
        path.delete()

        val v4 = Room.databaseBuilder(context, V4Database::class.java, name).build()
        v4.dailySyncStateDao().insertOrUpdate(
            DailySyncState(date = "2026-12-23", dataHash = "v4-hash", lastSyncedAt = 101)
        )
        v4.hc2Dao().putPending(
            Hc2PendingUnit(
                requestId = "keep-v4", type = "WeightRecord", kind = "window",
                windowKey = "weight-v4", bodyJson = "{}", recordCount = 1, createdAt = 11,
            )
        )
        v4.hc2Dao().putWindow(
            Hc2WindowState(
                key = "weight-v4", type = "WeightRecord",
                startIso = "a", endIso = "b", lastGoodDigest = "v4-digest",
            )
        )
        v4.hc2Dao().putToken(Hc2ChangeToken("WeightRecord", "v4-token", 12))
        v4.hc2Dao().putAck(Hc2PendingAck("req-v4", "claim-v4", "{}", 13))
        v4.hc2Dao().putSpoolPage(Hc2SpoolPage("scan-v4:1", "scan-v4", 1, "WeightRecord", "[]", 0, 14))
        v4.exportDao().putQueueRow(
            Hc2ExportQueueRow(
                clientRecordId = "contextkernel:entry-v4",
                entryId = "entry-v4",
                wanted = "present",
                version = 3,
                contentHash = "hash-v4",
                recordJson = "{}",
                state = "queued",
                attempts = 0,
                receiptPending = false,
                fetchedAt = 15,
                updatedAt = 15,
            )
        )
        v4.exportDao().putExportedRecord(
            Hc2ExportedRecord(
                hcRecordId = "hc-v4",
                clientRecordId = "contextkernel:entry-v4",
                version = 3,
                contentHash = "hash-v4",
                writtenAt = 16,
            )
        )
        v4.close()

        val upgraded = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(
                AppDatabase.MIGRATION_1_2,
                AppDatabase.MIGRATION_2_3,
                AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5,
            )
            .build()
        try {
            // Every existing row survives the additive migration.
            assertEquals("v4-hash", upgraded.dailySyncStateDao().getSyncState("2026-12-23")?.dataHash)
            val hc2 = upgraded.hc2Dao()
            assertEquals("keep-v4", hc2.pendingForType("WeightRecord").single().requestId)
            assertEquals("v4-digest", hc2.window("weight-v4")?.lastGoodDigest)
            assertEquals("v4-token", hc2.token("WeightRecord"))
            assertEquals("claim-v4", hc2.allAcks().single().claimToken)
            assertEquals(1, hc2.spoolPageCount("scan-v4"))
            val export = upgraded.exportDao()
            assertEquals("entry-v4", export.queueRow("contextkernel:entry-v4")?.entryId)
            assertEquals("hc-v4", export.writtenRecordForClient("contextkernel:entry-v4")?.hcRecordId)

            // New activity tables exist empty and are fully usable.
            val activity = upgraded.activityDao()
            assertNull(activity.runtime())
            assertTrue(activity.exclusions().isEmpty())
            assertTrue(activity.allBatches().isEmpty())
            assertTrue(activity.windowStates().isEmpty())

            activity.putRuntime(
                ActivityRuntimeState(
                    id = 1, cursorMs = 1_800_000_000_000, firstRunDone = true,
                    lastRunAt = 1_800_000_100_000, lastStatus = "ok",
                    lastWindows = 9, lastEvents = 3, lastBatches = 1,
                )
            )
            val runtime = activity.runtime()!!
            assertEquals(1_800_000_000_000, runtime.cursorMs)
            assertTrue(runtime.firstRunDone)
            assertEquals("ok", runtime.lastStatus)

            activity.putBatch(
                ActivitySpoolBatch(
                    batchId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    runId = "run-1",
                    chunkIndex = 0,
                    chunkTotal = 1,
                    bodyJson = "{}",
                    bodyDigest = "digest",
                    createdAt = 20,
                    attempts = 0,
                    lastError = null,
                    state = "stalled",
                    coveredEndMs = 1_800_000_000_000,
                    nextAttemptAt = 1_800_000_100_000,
                )
            )
            assertEquals(1, activity.stalledCount())
            assertEquals(1_800_000_100_000, activity.pendingBatches().firstOrNull()?.nextAttemptAt ?: activity.allBatches().single().nextAttemptAt)
            activity.releaseStalled(1_800_000_099_999)
            assertEquals(1, activity.stalledCount())
            activity.releaseStalled(1_800_000_100_000)
            assertEquals(0, activity.stalledCount())
            assertEquals(1, activity.pendingCount())
            assertEquals(0, activity.pendingBatches().single().attempts)
            assertEquals(1_800_000_000_000, activity.pendingBatches().single().coveredEndMs)
            assertEquals("{}", activity.pendingBatches().single().bodyJson)
            activity.deleteBatch("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
            assertEquals(0, activity.pendingCount())

            activity.putSuppressedWindows(
                listOf(
                    ActivitySuppressedWindow("1000:2000", 21),
                    ActivitySuppressedWindow("2000:3000", 21),
                )
            )
            assertEquals(setOf("1000:2000", "2000:3000"), activity.suppressedWindowKeys().toSet())

            activity.putWindowStates(
                listOf(
                    ActivityWindowStateRow("1:2", "complete", 2, 21),
                    ActivityWindowStateRow("2:3", "expired", 0, 21),
                )
            )
            assertEquals(2, activity.windowStates().size)
            assertEquals("expired", activity.windowStates().first { it.windowKey == "2:3" }.state)

            activity.putExclusion(ActivityExcludedPackage("com.example.excluded", 22))
            assertEquals(listOf("com.example.excluded"), activity.exclusions().map { it.packageName })
            activity.deleteExclusion("com.example.excluded")
            assertTrue(activity.exclusions().isEmpty())

            // Existing rows are still untouched after the new tables are written.
            assertEquals("keep-v4", hc2.pendingForType("WeightRecord").single().requestId)
            assertEquals("v4-hash", upgraded.dailySyncStateDao().getSyncState("2026-12-23")?.dataHash)
            assertEquals("hc-v4", export.writtenRecordForClient("contextkernel:entry-v4")?.hcRecordId)
            assertFalse(upgraded.openHelper.readableDatabase.isReadOnly)
        } finally {
            upgraded.close()
        }
    }
}
