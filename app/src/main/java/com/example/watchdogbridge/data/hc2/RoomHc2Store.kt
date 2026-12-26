package com.example.watchdogbridge.data.hc2

import com.example.watchdogbridge.data.local.Hc2ChangeToken
import com.example.watchdogbridge.data.local.Hc2Dao
import com.example.watchdogbridge.data.local.Hc2PendingUnit
import com.example.watchdogbridge.data.local.Hc2WindowState

/** Room-backed hc/2 client state. Migration 1 -> 2 is additive. */
class RoomHc2Store(private val dao: Hc2Dao) : Hc2Store {
    override suspend fun allPending(): List<Hc2PendingUnit> = dao.allPending()

    override suspend fun pendingForType(type: String): List<Hc2PendingUnit> =
        dao.pendingForType(type)

    override suspend fun putPending(unit: Hc2PendingUnit) = dao.putPending(unit)

    override suspend fun deletePending(requestId: String) = dao.deletePending(requestId)

    override suspend fun window(key: String): Hc2WindowState? = dao.window(key)

    override suspend fun putWindow(state: Hc2WindowState) = dao.putWindow(state)

    override suspend fun token(type: String): String? = dao.token(type)

    override suspend fun putToken(type: String, token: String, updatedAt: Long) =
        dao.putToken(Hc2ChangeToken(type, token, updatedAt))

    override suspend fun deleteToken(type: String) = dao.deleteToken(type)
}
