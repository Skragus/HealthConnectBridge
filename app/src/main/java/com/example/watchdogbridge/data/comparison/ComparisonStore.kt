package com.example.watchdogbridge.data.comparison

import androidx.room.withTransaction
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.data.local.Hc2ExportedRecord

/** Local written-record index update for the readback (read-only toward Health Connect). */
interface ComparisonStore {
    suspend fun rebuildIndex(records: List<OwnNutritionRecord>, now: Long): Int
}

class RoomComparisonStore(private val database: AppDatabase) : ComparisonStore {
    /**
     * Additive rebuild from records present in Health Connect after a reinstall. Rows for
     * records not seen stay (the 30-day readback cannot speak for older rows, and keeping
     * an own deletion's record id keeps the own-delete filter working). Existing
     * contentHash/writtenAt for the same Health Connect id are preserved; the client id is
     * stored as the key when the provider exposes no hc record id so dedupe and the
     * own-record filters still recognise it. Safe to run every weekly comparison.
     */
    override suspend fun rebuildIndex(records: List<OwnNutritionRecord>, now: Long): Int {
        val usable = records.mapNotNull { record ->
            val clientId = record.clientRecordId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val hcId = record.hcRecordId?.takeIf { it.isNotBlank() } ?: clientId
            clientId to hcId to record
        }
        if (usable.isEmpty()) return 0
        database.withTransaction {
            val dao = database.exportDao()
            for ((ids, record) in usable) {
                val (clientId, hcId) = ids
                val existing = dao.writtenRecordForClient(clientId)
                val sameRow = existing?.takeIf { it.hcRecordId == hcId }
                dao.putExportedRecord(
                    Hc2ExportedRecord(
                        hcRecordId = hcId,
                        clientRecordId = clientId,
                        version = record.version,
                        contentHash = sameRow?.contentHash,
                        writtenAt = sameRow?.writtenAt ?: now,
                    )
                )
            }
        }
        return usable.size
    }
}
