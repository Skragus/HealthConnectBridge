package com.example.watchdogbridge.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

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
        ActivitySpoolBatch::class,
        ActivityWindowStateRow::class,
        ActivityExcludedPackage::class,
        ActivitySuppressedWindow::class,
        ActivityRuntimeState::class,
    ],
    version = 5,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun dailySyncStateDao(): DailySyncStateDao
    abstract fun hc2Dao(): Hc2Dao
    abstract fun exportDao(): ExportDao
    abstract fun activityDao(): ActivityDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        /** Non-destructive upgrade: existing legacy ACK history and prefs stay intact. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `hc2_pending_unit` (" +
                        "`requestId` TEXT NOT NULL, `type` TEXT NOT NULL, `kind` TEXT NOT NULL, " +
                        "`windowKey` TEXT NOT NULL, `bodyJson` TEXT NOT NULL, " +
                        "`recordCount` INTEGER NOT NULL, `scan` TEXT, `pageNo` INTEGER, " +
                        "`pageTotal` INTEGER, `createdAt` INTEGER NOT NULL, " +
                        "`attempts` INTEGER NOT NULL, `lastError` TEXT, PRIMARY KEY(`requestId`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `hc2_window_state` (" +
                        "`key` TEXT NOT NULL, `type` TEXT NOT NULL, `startIso` TEXT NOT NULL, " +
                        "`endIso` TEXT NOT NULL, `lastGoodDigest` TEXT, `lastGoodAt` INTEGER, " +
                        "`lastState` TEXT, `lastAttemptAt` INTEGER NOT NULL, " +
                        "`failureCount` INTEGER NOT NULL, `nextAttemptAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`key`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `hc2_change_token` (" +
                        "`type` TEXT NOT NULL, `token` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`type`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `hc2_pending_ack` (" +
                        "`requestId` TEXT NOT NULL, `claimToken` TEXT NOT NULL, " +
                        "`bodyJson` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
                        "`attempts` INTEGER NOT NULL, PRIMARY KEY(`requestId`))"
                )
            }
        }

        /** Additive v2 -> v3: transient bounded read spool; no existing table touched. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `hc2_read_spool` (" +
                        "`id` TEXT NOT NULL, `scan` TEXT NOT NULL, `pageNo` INTEGER NOT NULL, " +
                        "`type` TEXT NOT NULL, `recordsJson` TEXT NOT NULL, " +
                        "`recordCount` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
            }
        }

        /** Additive v3 -> v4: opt-in export queue and written-record index; no existing table touched. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `hc2_export_queue` (" +
                        "`clientRecordId` TEXT NOT NULL, `entryId` TEXT NOT NULL, " +
                        "`wanted` TEXT NOT NULL, `version` INTEGER NOT NULL, " +
                        "`contentHash` TEXT, `hcRecordId` TEXT, `recordJson` TEXT, " +
                        "`state` TEXT NOT NULL, `lastError` TEXT, `attempts` INTEGER NOT NULL, " +
                        "`receiptPending` INTEGER NOT NULL, `fetchedAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`clientRecordId`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `hc2_exported_record` (" +
                        "`hcRecordId` TEXT NOT NULL, `clientRecordId` TEXT NOT NULL, " +
                        "`version` INTEGER NOT NULL, `contentHash` TEXT, " +
                        "`writtenAt` INTEGER NOT NULL, PRIMARY KEY(`hcRecordId`))"
                )
            }
        }

        /**
         * Additive v4 -> v5: opt-in Android activity spool, window state, exclusion list and
         * cursor state; no existing table or row is touched.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `activity_spool` (" +
                        "`batchId` TEXT NOT NULL, `runId` TEXT NOT NULL, " +
                        "`chunkIndex` INTEGER NOT NULL, `chunkTotal` INTEGER NOT NULL, " +
                        "`bodyJson` TEXT NOT NULL, `bodyDigest` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, `attempts` INTEGER NOT NULL, " +
                        "`lastError` TEXT, `state` TEXT NOT NULL, `coveredEndMs` INTEGER NOT NULL, " +
                        "`nextAttemptAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`batchId`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `activity_window` (" +
                        "`windowKey` TEXT NOT NULL, `state` TEXT NOT NULL, " +
                        "`eventCount` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`windowKey`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `activity_excluded_package` (" +
                        "`packageName` TEXT NOT NULL, `addedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`packageName`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `activity_suppressed_window` (" +
                        "`windowKey` TEXT NOT NULL, `suppressedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`windowKey`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `activity_state` (" +
                        "`id` INTEGER NOT NULL, `cursorMs` INTEGER NOT NULL, " +
                        "`firstRunDone` INTEGER NOT NULL, `lastRunAt` INTEGER NOT NULL, " +
                        "`lastStatus` TEXT NOT NULL, `lastWindows` INTEGER NOT NULL, " +
                        "`lastEvents` INTEGER NOT NULL, `lastBatches` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
            }
        }

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "watchdog_bridge_db"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5).build()
                INSTANCE = instance
                instance
            }
        }

        /** Test hook: an isolated in-memory database without destructive fallback. */
        fun testInstance(context: Context): AppDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, AppDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }
}
