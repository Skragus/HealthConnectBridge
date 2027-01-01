package com.example.watchdogbridge.data.export

import androidx.room.withTransaction
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.data.local.ExportDao
import com.example.watchdogbridge.data.local.Hc2ExportQueueRow
import com.example.watchdogbridge.data.local.Hc2ExportedRecord

/** Durable export queue + written-record index used for echo/deletion safety. */
interface ExportStore {
    suspend fun persistFetched(items: List<ExportPendingItem>, now: Long)
    suspend fun resetRetryToQueued(now: Long)
    suspend fun queuedRows(limit: Int): List<Hc2ExportQueueRow>
    suspend fun saveOutcome(row: Hc2ExportQueueRow, writtenRecord: Hc2ExportedRecord?)
    suspend fun writtenRecordForClient(clientRecordId: String): Hc2ExportedRecord?
    suspend fun ownedRecordIds(ids: List<String>): Set<String>
    suspend fun rowsForReceipt(limit: Int): List<Hc2ExportQueueRow>
    suspend fun markReceiptAccepted(deleteIds: List<String>, keepIds: List<String>, now: Long)
    suspend fun counts(): Pair<Int, Int>
}

class RoomExportStore(private val database: AppDatabase) : ExportStore {
    private val dao: ExportDao get() = database.exportDao()

    override suspend fun persistFetched(items: List<ExportPendingItem>, now: Long) {
        if (items.isEmpty()) return
        database.withTransaction {
            for (item in items) {
                val existing = dao.queueRow(item.clientRecordId)
                val merged = merge(existing, item, now) ?: continue
                dao.putQueueRow(merged)
            }
        }
    }

    private fun merge(existing: Hc2ExportQueueRow?, item: ExportPendingItem, now: Long): Hc2ExportQueueRow? {
        if (existing != null) {
            if (existing.version > item.version) return null
            if (existing.version == item.version) {
                return when (existing.state) {
                    "written", "deleted", "rejected" -> null
                    else -> existing.copy(
                        entryId = item.entryId,
                        wanted = item.wanted,
                        contentHash = item.contentHash,
                        hcRecordId = item.hcRecordId ?: existing.hcRecordId,
                        recordJson = item.recordJson,
                        updatedAt = now,
                    )
                }
            }
        }
        return Hc2ExportQueueRow(
            clientRecordId = item.clientRecordId,
            entryId = item.entryId,
            wanted = item.wanted,
            version = item.version,
            contentHash = item.contentHash,
            hcRecordId = item.hcRecordId,
            recordJson = item.recordJson,
            state = "queued",
            lastError = null,
            attempts = 0,
            receiptPending = false,
            fetchedAt = now,
            updatedAt = now,
        )
    }

    override suspend fun resetRetryToQueued(now: Long) = dao.requeueRetry(now)

    override suspend fun queuedRows(limit: Int): List<Hc2ExportQueueRow> =
        dao.queuedRows(limit.coerceIn(1, EXPORT_RECEIPT_LIMIT))

    override suspend fun saveOutcome(row: Hc2ExportQueueRow, writtenRecord: Hc2ExportedRecord?) {
        database.withTransaction {
            dao.putQueueRow(row)
            if (writtenRecord != null) dao.putExportedRecord(writtenRecord)
        }
    }

    override suspend fun writtenRecordForClient(clientRecordId: String): Hc2ExportedRecord? =
        dao.writtenRecordForClient(clientRecordId)

    override suspend fun ownedRecordIds(ids: List<String>): Set<String> {
        if (ids.isEmpty()) return emptySet()
        val owned = mutableSetOf<String>()
        for (chunk in ids.distinct().chunked(500)) {
            owned.addAll(dao.ownedRecordIds(chunk))
            // Rebuilt rows may key by client record id when the provider exposes no hc id.
            owned.addAll(dao.ownedClientRecordIds(chunk))
        }
        return owned
    }

    override suspend fun rowsForReceipt(limit: Int): List<Hc2ExportQueueRow> =
        dao.rowsForReceipt(limit.coerceIn(1, EXPORT_RECEIPT_LIMIT))

    override suspend fun markReceiptAccepted(deleteIds: List<String>, keepIds: List<String>, now: Long) {
        database.withTransaction {
            for (chunk in deleteIds.chunked(500)) {
                if (chunk.isNotEmpty()) dao.deleteQueueRows(chunk)
            }
            for (chunk in keepIds.chunked(500)) {
                if (chunk.isNotEmpty()) dao.markReceiptSent(chunk, now)
            }
        }
    }

    override suspend fun counts(): Pair<Int, Int> = dao.waitingCount() to dao.failedCount()
}
