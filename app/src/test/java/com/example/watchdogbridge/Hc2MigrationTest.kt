package com.example.watchdogbridge

import android.app.Application
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.data.local.DailySyncState
import com.example.watchdogbridge.data.local.DailySyncStateDao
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
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Hc2MigrationTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Database(entities = [DailySyncState::class], version = 1, exportSchema = false)
    abstract class LegacyDatabase : RoomDatabase() {
        abstract fun dailySyncStateDao(): DailySyncStateDao
    }

    @Dao
    interface V2Hc2Dao {
        @Query("SELECT * FROM hc2_pending_unit WHERE type = :type ORDER BY createdAt, requestId")
        suspend fun pendingForType(type: String): List<Hc2PendingUnit>

        @Insert(onConflict = OnConflictStrategy.REPLACE)
        suspend fun putPending(unit: Hc2PendingUnit)

        @Query("SELECT * FROM hc2_window_state WHERE `key` = :key")
        suspend fun window(key: String): Hc2WindowState?

        @Insert(onConflict = OnConflictStrategy.REPLACE)
        suspend fun putWindow(state: Hc2WindowState)

        @Query("SELECT token FROM hc2_change_token WHERE type = :type")
        suspend fun token(type: String): String?

        @Insert(onConflict = OnConflictStrategy.REPLACE)
        suspend fun putToken(token: Hc2ChangeToken)

        @Query("SELECT * FROM hc2_pending_ack ORDER BY createdAt, requestId")
        suspend fun allAcks(): List<Hc2PendingAck>

        @Insert(onConflict = OnConflictStrategy.REPLACE)
        suspend fun putAck(ack: Hc2PendingAck)
    }

    @Database(
        entities = [
            DailySyncState::class,
            Hc2PendingUnit::class,
            Hc2WindowState::class,
            Hc2ChangeToken::class,
            Hc2PendingAck::class,
        ],
        version = 2,
        exportSchema = false,
    )
    abstract class V2Database : RoomDatabase() {
        abstract fun dailySyncStateDao(): DailySyncStateDao
        abstract fun hc2Dao(): V2Hc2Dao
    }

    @Database(
        entities = [
            DailySyncState::class,
            Hc2PendingUnit::class,
            Hc2WindowState::class,
            Hc2ChangeToken::class,
            Hc2PendingAck::class,
            Hc2SpoolPage::class,
        ],
        version = 3,
        exportSchema = false,
    )
    abstract class V3Database : RoomDatabase() {
        abstract fun dailySyncStateDao(): DailySyncStateDao
        abstract fun hc2Dao(): Hc2Dao
    }

    private fun openFile(context: Application, name: String) =
        context.getDatabasePath(name).also { it.parentFile?.mkdirs() }

    @Test
    fun upgradesRoomWithoutDestructiveFallbackAndKeepsLegacyAckHistory() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "migration-hc2-test.db"
        val path = openFile(context, name)
        path.delete()

        val legacy = Room.databaseBuilder(context, LegacyDatabase::class.java, name).build()
        legacy.dailySyncStateDao().insertOrUpdate(
            DailySyncState(date = "2026-12-25", dataHash = "legacy-hash", lastSyncedAt = 42)
        )
        legacy.close()

        val upgraded = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5)
            .build()
        val kept = upgraded.dailySyncStateDao().getSyncState("2026-12-25")
        assertEquals("legacy-hash", kept?.dataHash)
        assertEquals(42L, kept?.lastSyncedAt)

        val dao = upgraded.hc2Dao()
        dao.putPending(
            Hc2PendingUnit(
                requestId = "r-1", type = "SleepSessionRecord", kind = "window",
                windowKey = "k", bodyJson = "{}", recordCount = 1, createdAt = 1,
            )
        )
        dao.putWindow(
            Hc2WindowState(
                key = "k", type = "SleepSessionRecord",
                startIso = "a", endIso = "b", lastGoodDigest = "digest",
            )
        )
        dao.putToken(Hc2ChangeToken("SleepSessionRecord", "opaque-token", 3))
        dao.putAck(Hc2PendingAck("req", "claim", "{}", 4))
        dao.putSpoolPage(Hc2SpoolPage("scan:1", "scan", 1, "HeartRateRecord", "[]", 0, 5))
        assertEquals("r-1", dao.pendingForType("SleepSessionRecord").single().requestId)
        assertEquals("digest", dao.window("k")?.lastGoodDigest)
        assertEquals("opaque-token", dao.token("SleepSessionRecord"))
        assertEquals("claim", dao.allAcks().single().claimToken)
        assertEquals("[]", dao.spoolPage("scan", 1)?.recordsJson)
        assertEquals(1, dao.spoolPageCount("scan"))
        dao.deleteSpoolPage("scan", 1)
        assertNull(dao.spoolPage("scan", 1))
        dao.deletePending("r-1")
        assertNull(dao.pendingForType("SleepSessionRecord").firstOrNull())
        upgraded.close()
    }

    @Test
    fun upgradesV3ToV4AdditivelyKeepingHc2ExportAndLegacyRows() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "migration-v3-v4-test.db"
        val path = openFile(context, name)
        path.delete()

        val v3 = Room.databaseBuilder(context, V3Database::class.java, name).build()
        v3.dailySyncStateDao().insertOrUpdate(
            DailySyncState(date = "2026-12-24", dataHash = "v3-hash", lastSyncedAt = 77)
        )
        v3.hc2Dao().putPending(
            Hc2PendingUnit(
                requestId = "keep-v3", type = "WeightRecord", kind = "window",
                windowKey = "weight-key", bodyJson = "{}", recordCount = 1, createdAt = 11,
            )
        )
        v3.hc2Dao().putWindow(
            Hc2WindowState(
                key = "weight-key", type = "WeightRecord",
                startIso = "a", endIso = "b", lastGoodDigest = "weight-digest",
            )
        )
        v3.hc2Dao().putToken(Hc2ChangeToken("WeightRecord", "weight-token", 12))
        v3.hc2Dao().putAck(Hc2PendingAck("req-v3", "claim-v3", "{}", 13))
        v3.hc2Dao().putSpoolPage(Hc2SpoolPage("scan-v3:1", "scan-v3", 1, "WeightRecord", "[]", 0, 14))
        v3.close()

        val upgraded = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5)
            .build()
        try {
            val hc2 = upgraded.hc2Dao()
            assertEquals("v3-hash", upgraded.dailySyncStateDao().getSyncState("2026-12-24")?.dataHash)
            assertEquals("keep-v3", hc2.pendingForType("WeightRecord").single().requestId)
            assertEquals("weight-digest", hc2.window("weight-key")?.lastGoodDigest)
            assertEquals("weight-token", hc2.token("WeightRecord"))
            assertEquals("claim-v3", hc2.allAcks().single().claimToken)
            assertEquals(1, hc2.spoolPageCount("scan-v3"))

            val export = upgraded.exportDao()
            export.putQueueRow(
                Hc2ExportQueueRow(
                    clientRecordId = "contextkernel:entry-1",
                    entryId = "entry-1",
                    wanted = "present",
                    version = 2,
                    contentHash = "hash-2",
                    recordJson = "{}",
                    state = "queued",
                    attempts = 0,
                    receiptPending = false,
                    fetchedAt = 21,
                    updatedAt = 21,
                )
            )
            export.putExportedRecord(
                Hc2ExportedRecord(
                    hcRecordId = "hc-1",
                    clientRecordId = "contextkernel:entry-1",
                    version = 2,
                    contentHash = "hash-2",
                    writtenAt = 22,
                )
            )
            assertEquals("entry-1", export.queueRow("contextkernel:entry-1")?.entryId)
            assertEquals(1, export.queuedRows(100).size)
            assertEquals(1, export.waitingCount())
            assertEquals("contextkernel:entry-1", export.writtenRecordForClient("contextkernel:entry-1")?.clientRecordId)
            assertEquals(listOf("hc-1"), export.ownedRecordIds(listOf("hc-1", "other")))
            // Rows untouched by the additive migration.
            assertEquals("keep-v3", hc2.pendingForType("WeightRecord").single().requestId)
            assertEquals("v3-hash", upgraded.dailySyncStateDao().getSyncState("2026-12-24")?.dataHash)
        } finally {
            upgraded.close()
        }
    }

    @Test
    fun upgradesV2ToV3AdditivelyKeepingHc2Rows() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val name = "migration-v2-v3-test.db"
        val path = openFile(context, name)
        path.delete()

        val v2 = Room.databaseBuilder(context, V2Database::class.java, name).build()
        v2.hc2Dao().putPending(
            Hc2PendingUnit(
                requestId = "keep-pending", type = "StepsRecord", kind = "window",
                windowKey = "steps-key", bodyJson = "{}", recordCount = 2, createdAt = 7,
            )
        )
        v2.hc2Dao().putWindow(
            Hc2WindowState(
                key = "steps-key", type = "StepsRecord",
                startIso = "a", endIso = "b", lastGoodDigest = "steps-digest",
            )
        )
        v2.hc2Dao().putToken(Hc2ChangeToken("StepsRecord", "keep-token", 8))
        v2.hc2Dao().putAck(Hc2PendingAck("req-keep", "claim-keep", "{}", 9))
        v2.close()

        val upgraded = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5)
            .build()
        try {
            val dao = upgraded.hc2Dao()
            assertEquals("keep-pending", dao.pendingForType("StepsRecord").single().requestId)
            assertEquals("steps-digest", dao.window("steps-key")?.lastGoodDigest)
            assertEquals("keep-token", dao.token("StepsRecord"))
            assertEquals("claim-keep", dao.allAcks().single().claimToken)
            dao.putSpoolPage(Hc2SpoolPage("scan-2:1", "scan-2", 1, "HeartRateRecord", "[]", 0, 10))
            assertEquals(1, dao.spoolPageCount("scan-2"))
            assertEquals("keep-pending", dao.pendingForType("StepsRecord").single().requestId)
        } finally {
            upgraded.close()
        }
    }
}
