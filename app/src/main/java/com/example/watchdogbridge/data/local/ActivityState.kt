package com.example.watchdogbridge.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * One device.activity/1 batch persisted in Room BEFORE its first send and
 * replayed verbatim (same batch_id, same body) until it is acknowledged or
 * terminally disposed. `coveredEndMs` is the end of the last six-hour window
 * this batch covers; the acknowledgement cursor only advances past windows
 * whose batches were all acknowledged.
 */
@Entity(tableName = "activity_spool")
data class ActivitySpoolBatch(
    @PrimaryKey val batchId: String,
    val runId: String,
    val chunkIndex: Int,
    val chunkTotal: Int,
    val bodyJson: String,
    val bodyDigest: String,
    val createdAt: Long,
    val attempts: Int = 0,
    val lastError: String? = null,
    val state: String = "pending",
    val coveredEndMs: Long = 0,
    /** Epoch ms after which a stalled batch is retried automatically (0 = not stalled). */
    val nextAttemptAt: Long = 0,
)

/** Last observed coverage state per six-hour window (counts/state only, never app names). */
@Entity(tableName = "activity_window")
data class ActivityWindowStateRow(
    @PrimaryKey val windowKey: String,
    val state: String,
    val eventCount: Int,
    val updatedAt: Long,
)

/** On-device exclusion list: matching packages are dropped before spooling/storage. */
@Entity(tableName = "activity_excluded_package")
data class ActivityExcludedPackage(
    @PrimaryKey val packageName: String,
    val addedAt: Long,
)

/**
 * Durable terminal-suppression fence: coverage windows of a batch the server answered with
 * `batch_status: suppressed` are never re-read or resent under a new batch id.
 */
@Entity(tableName = "activity_suppressed_window")
data class ActivitySuppressedWindow(
    @PrimaryKey val windowKey: String,
    val suppressedAt: Long,
)

/** Durable collection cursor and first-run completion (single row, id = 1). */
@Entity(tableName = "activity_state")
data class ActivityRuntimeState(
    @PrimaryKey val id: Int = 1,
    val cursorMs: Long = 0,
    val firstRunDone: Boolean = false,
    val lastRunAt: Long = 0,
    val lastStatus: String = "",
    val lastWindows: Int = 0,
    val lastEvents: Int = 0,
    val lastBatches: Int = 0,
)

@Dao
interface ActivityDao {
    @Query("SELECT * FROM activity_excluded_package ORDER BY packageName")
    suspend fun exclusions(): List<ActivityExcludedPackage>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putExclusion(row: ActivityExcludedPackage)

    @Query("DELETE FROM activity_excluded_package WHERE packageName = :packageName")
    suspend fun deleteExclusion(packageName: String)

    @Query("SELECT * FROM activity_state WHERE id = 1")
    suspend fun runtime(): ActivityRuntimeState?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putRuntime(row: ActivityRuntimeState)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putWindowStates(rows: List<ActivityWindowStateRow>)

    @Query("SELECT * FROM activity_window ORDER BY windowKey")
    suspend fun windowStates(): List<ActivityWindowStateRow>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putBatch(row: ActivitySpoolBatch)

    @Query("SELECT * FROM activity_spool WHERE batchId = :batchId")
    suspend fun batch(batchId: String): ActivitySpoolBatch?

    @Query("SELECT * FROM activity_spool WHERE state = 'pending' ORDER BY createdAt, chunkIndex, batchId")
    suspend fun pendingBatches(): List<ActivitySpoolBatch>

    @Query("SELECT * FROM activity_spool ORDER BY createdAt, chunkIndex, batchId")
    suspend fun allBatches(): List<ActivitySpoolBatch>

    @Query("SELECT * FROM activity_spool WHERE bodyDigest = :digest AND state = 'pending' LIMIT 1")
    suspend fun pendingByDigest(digest: String): ActivitySpoolBatch?

    @Query("DELETE FROM activity_spool WHERE batchId = :batchId")
    suspend fun deleteBatch(batchId: String)

    @Query("SELECT COUNT(*) FROM activity_spool WHERE state = 'pending'")
    suspend fun pendingCount(): Int

    @Query("SELECT COUNT(*) FROM activity_spool WHERE state = 'stalled'")
    suspend fun stalledCount(): Int

    /** Bounded recovery: stalled batches past their cooldown return to pending with attempts reset. */
    @Query("UPDATE activity_spool SET state = 'pending', attempts = 0, nextAttemptAt = 0 WHERE state = 'stalled' AND nextAttemptAt <= :now")
    suspend fun releaseStalled(now: Long)

    /** Explicit owner recovery: every stalled batch returns to pending with attempts reset. */
    @Query("UPDATE activity_spool SET state = 'pending', attempts = 0, nextAttemptAt = 0 WHERE state = 'stalled'")
    suspend fun resetStalled()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putSuppressedWindows(rows: List<ActivitySuppressedWindow>)

    @Query("SELECT windowKey FROM activity_suppressed_window")
    suspend fun suppressedWindowKeys(): List<String>
}
