package com.example.watchdogbridge.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import com.example.watchdogbridge.data.hc2.PendingUnitMeta

/** One spooled hc/2 request persisted before any network send, replayed verbatim. */
@Entity(tableName = "hc2_pending_unit")
data class Hc2PendingUnit(
    @PrimaryKey val requestId: String,
    val type: String,
    val kind: String,
    val windowKey: String,
    val bodyJson: String,
    val recordCount: Int = 0,
    val scan: String? = null,
    val pageNo: Int? = null,
    val pageTotal: Int? = null,
    val createdAt: Long = 0,
    val attempts: Int = 0,
    val lastError: String? = null
)

/** Last successful digest and last observed state per type/window (survives failures). */
@Entity(tableName = "hc2_window_state")
data class Hc2WindowState(
    @PrimaryKey val key: String,
    val type: String,
    val startIso: String,
    val endIso: String,
    val lastGoodDigest: String? = null,
    val lastGoodAt: Long? = null,
    val lastState: String? = null,
    val lastAttemptAt: Long = 0,
    val failureCount: Int = 0,
    val nextAttemptAt: Long = 0
)

/** Opaque per-type Health Connect Changes cursor; never logged or shown. */
@Entity(tableName = "hc2_change_token")
data class Hc2ChangeToken(
    @PrimaryKey val type: String,
    val token: String,
    val updatedAt: Long
)

/** Remote sync request result awaiting durable Kernel acknowledgement. */
@Entity(tableName = "hc2_pending_ack")
data class Hc2PendingAck(
    @PrimaryKey val requestId: String,
    val claimToken: String,
    val bodyJson: String,
    val createdAt: Long,
    val attempts: Int = 0
)

/** Transient raw provider page spool for bounded multi-page reads (never sent directly). */
@Entity(tableName = "hc2_read_spool")
data class Hc2SpoolPage(
    @PrimaryKey val id: String,
    val scan: String,
    val pageNo: Int,
    val type: String,
    val recordsJson: String,
    val recordCount: Int,
    val createdAt: Long
)

@Dao
interface Hc2Dao {
    @Query("SELECT * FROM hc2_pending_unit ORDER BY createdAt, requestId")
    suspend fun allPending(): List<Hc2PendingUnit>

    @Query("SELECT requestId, type, kind, windowKey, scan, pageNo, pageTotal FROM hc2_pending_unit ORDER BY createdAt, requestId")
    suspend fun allPendingMeta(): List<PendingUnitMeta>

    @Query("SELECT * FROM hc2_pending_unit WHERE requestId = :requestId")
    suspend fun pending(requestId: String): Hc2PendingUnit?

    @Query("SELECT * FROM hc2_pending_unit WHERE type = :type ORDER BY createdAt, requestId")
    suspend fun pendingForType(type: String): List<Hc2PendingUnit>

    @Query("SELECT COUNT(*) FROM hc2_pending_unit WHERE type = :type")
    suspend fun pendingCountForType(type: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putPending(unit: Hc2PendingUnit)

    @Query("DELETE FROM hc2_pending_unit WHERE requestId = :requestId")
    suspend fun deletePending(requestId: String)

    @Query("DELETE FROM hc2_pending_unit WHERE scan = :scan")
    suspend fun deletePendingForScan(scan: String)

    @Query("SELECT * FROM hc2_window_state WHERE `key` = :key")
    suspend fun window(key: String): Hc2WindowState?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putWindow(state: Hc2WindowState)

    @Query("SELECT token FROM hc2_change_token WHERE type = :type")
    suspend fun token(type: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putToken(token: Hc2ChangeToken)

    @Query("DELETE FROM hc2_change_token WHERE type = :type")
    suspend fun deleteToken(type: String)

    @Query("SELECT * FROM hc2_pending_ack ORDER BY createdAt, requestId")
    suspend fun allAcks(): List<Hc2PendingAck>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putAck(ack: Hc2PendingAck)

    @Query("DELETE FROM hc2_pending_ack WHERE requestId = :requestId")
    suspend fun deleteAck(requestId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putSpoolPage(page: Hc2SpoolPage)

    @Query("SELECT COUNT(*) FROM hc2_read_spool WHERE scan = :scan")
    suspend fun spoolPageCount(scan: String): Int

    @Query("SELECT * FROM hc2_read_spool WHERE scan = :scan AND pageNo = :pageNo")
    suspend fun spoolPage(scan: String, pageNo: Int): Hc2SpoolPage?

    @Query("DELETE FROM hc2_read_spool WHERE scan = :scan AND pageNo = :pageNo")
    suspend fun deleteSpoolPage(scan: String, pageNo: Int)

    @Query("DELETE FROM hc2_read_spool WHERE scan = :scan")
    suspend fun deleteSpool(scan: String)

    @Query("DELETE FROM hc2_read_spool")
    suspend fun clearSpool()
}
