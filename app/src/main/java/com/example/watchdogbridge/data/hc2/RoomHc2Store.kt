package com.example.watchdogbridge.data.hc2

import com.example.watchdogbridge.data.local.Hc2ChangeToken
import com.example.watchdogbridge.data.local.Hc2Dao
import com.example.watchdogbridge.data.local.Hc2PendingUnit
import com.example.watchdogbridge.data.local.Hc2SpoolPage
import com.example.watchdogbridge.data.local.Hc2WindowState

/** Room-backed hc/2 client state. Migrations 1 -> 2 and 2 -> 3 are additive. */
class RoomHc2Store(private val dao: Hc2Dao) : Hc2Store {
    override suspend fun allPending(): List<Hc2PendingUnit> = dao.allPending()

    override suspend fun allPendingMeta(): List<PendingUnitMeta> = dao.allPendingMeta()

    override suspend fun pending(requestId: String): Hc2PendingUnit? = dao.pending(requestId)

    override suspend fun pendingForType(type: String): List<Hc2PendingUnit> =
        dao.pendingForType(type)

    override suspend fun hasPendingForType(type: String): Boolean = dao.pendingCountForType(type) > 0

    override suspend fun putPending(unit: Hc2PendingUnit) = dao.putPending(unit)

    override suspend fun deletePending(requestId: String) = dao.deletePending(requestId)

    override suspend fun deletePendingForScan(scan: String) = dao.deletePendingForScan(scan)

    override suspend fun window(key: String): Hc2WindowState? = dao.window(key)

    override suspend fun putWindow(state: Hc2WindowState) = dao.putWindow(state)

    override suspend fun token(type: String): String? = dao.token(type)

    override suspend fun putToken(type: String, token: String, updatedAt: Long) =
        dao.putToken(Hc2ChangeToken(type, token, updatedAt))

    override suspend fun deleteToken(type: String) = dao.deleteToken(type)

    override suspend fun putSpoolPage(page: Hc2SpoolPage) = dao.putSpoolPage(page)

    override suspend fun spoolPageCount(scan: String): Int = dao.spoolPageCount(scan)

    override suspend fun spoolPage(scan: String, pageNo: Int): Hc2SpoolPage? =
        dao.spoolPage(scan, pageNo)

    override suspend fun deleteSpoolPage(scan: String, pageNo: Int) =
        dao.deleteSpoolPage(scan, pageNo)

    override suspend fun deleteSpool(scan: String) = dao.deleteSpool(scan)

    override suspend fun clearSpool() = dao.clearSpool()
}
