package com.example.watchdogbridge.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * One fetched ContextKernel export item persisted before any Health Connect
 * write or receipt. Survives crash/stop so the next run resumes without doubles
 * (Health Connect dedupes clientRecordId + version) or gaps.
 */
@Entity(tableName = "hc2_export_queue")
data class Hc2ExportQueueRow(
    @PrimaryKey val clientRecordId: String,
    val entryId: String,
    val wanted: String,
    val version: Long,
    val contentHash: String? = null,
    val hcRecordId: String? = null,
    val recordJson: String? = null,
    val state: String,
    val lastError: String? = null,
    val attempts: Int = 0,
    val receiptPending: Boolean = false,
    val fetchedAt: Long,
    val updatedAt: Long
)

/**
 * Successfully written Health Connect record ids (hc_record_id -> client_record_id),
 * retained so the bridge recognises its own records on inbound reads and its own
 * deletions in the hc/2 Changes delete path.
 */
@Entity(tableName = "hc2_exported_record")
data class Hc2ExportedRecord(
    @PrimaryKey val hcRecordId: String,
    val clientRecordId: String,
    val version: Long,
    val contentHash: String? = null,
    val writtenAt: Long
)

@Dao
interface ExportDao {
    @Query("SELECT * FROM hc2_export_queue WHERE clientRecordId = :clientRecordId")
    suspend fun queueRow(clientRecordId: String): Hc2ExportQueueRow?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putQueueRow(row: Hc2ExportQueueRow)

    @Query("SELECT * FROM hc2_export_queue WHERE state = 'queued' ORDER BY fetchedAt, clientRecordId LIMIT :limit")
    suspend fun queuedRows(limit: Int): List<Hc2ExportQueueRow>

    @Query("UPDATE hc2_export_queue SET state = 'queued', updatedAt = :now WHERE state = 'retry'")
    suspend fun requeueRetry(now: Long)

    @Query("SELECT * FROM hc2_export_queue WHERE receiptPending = 1 ORDER BY fetchedAt, clientRecordId LIMIT :limit")
    suspend fun rowsForReceipt(limit: Int): List<Hc2ExportQueueRow>

    @Query("DELETE FROM hc2_export_queue WHERE clientRecordId IN (:ids)")
    suspend fun deleteQueueRows(ids: List<String>)

    @Query("UPDATE hc2_export_queue SET receiptPending = 0, updatedAt = :now WHERE clientRecordId IN (:ids)")
    suspend fun markReceiptSent(ids: List<String>, now: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putExportedRecord(record: Hc2ExportedRecord)

    @Query("SELECT * FROM hc2_exported_record WHERE clientRecordId = :clientRecordId ORDER BY version DESC, writtenAt DESC LIMIT 1")
    suspend fun writtenRecordForClient(clientRecordId: String): Hc2ExportedRecord?

    @Query("SELECT hcRecordId FROM hc2_exported_record WHERE hcRecordId IN (:ids)")
    suspend fun ownedRecordIds(ids: List<String>): List<String>

    @Query("SELECT clientRecordId FROM hc2_exported_record WHERE clientRecordId IN (:ids)")
    suspend fun ownedClientRecordIds(ids: List<String>): List<String>

    @Query("SELECT COUNT(*) FROM hc2_exported_record")
    suspend fun exportedRecordCount(): Int

    @Query("SELECT COUNT(*) FROM hc2_export_queue WHERE state IN ('queued','retry')")
    suspend fun waitingCount(): Int

    @Query("SELECT COUNT(*) FROM hc2_export_queue WHERE state IN ('rejected','retry')")
    suspend fun failedCount(): Int
}
