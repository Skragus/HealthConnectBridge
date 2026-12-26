package com.example.watchdogbridge

import android.app.Application
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.data.local.DailySyncState
import com.example.watchdogbridge.data.local.DailySyncStateDao
import com.example.watchdogbridge.data.local.Hc2ChangeToken
import com.example.watchdogbridge.data.local.Hc2PendingAck
import com.example.watchdogbridge.data.local.Hc2PendingUnit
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
            .addMigrations(AppDatabase.MIGRATION_1_2)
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
        assertEquals("r-1", dao.pendingForType("SleepSessionRecord").single().requestId)
        assertEquals("digest", dao.window("k")?.lastGoodDigest)
        assertEquals("opaque-token", dao.token("SleepSessionRecord"))
        assertEquals("claim", dao.allAcks().single().claimToken)
        dao.deletePending("r-1")
        assertNull(dao.pendingForType("SleepSessionRecord").firstOrNull())
        upgraded.close()
    }
}
