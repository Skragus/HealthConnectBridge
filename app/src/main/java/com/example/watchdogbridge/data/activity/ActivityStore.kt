package com.example.watchdogbridge.data.activity

import androidx.room.withTransaction
import com.example.watchdogbridge.data.local.ActivityExcludedPackage
import com.example.watchdogbridge.data.local.ActivityRuntimeState
import com.example.watchdogbridge.data.local.ActivitySpoolBatch
import com.example.watchdogbridge.data.local.ActivitySuppressedWindow
import com.example.watchdogbridge.data.local.ActivityWindowStateRow
import com.example.watchdogbridge.data.local.AppDatabase

/** Durable cursor / first-run state (counts and states only, never app names). */
data class ActivityRuntime(
    val cursorMs: Long = 0,
    val firstRunDone: Boolean = false,
    val lastRunAt: Long = 0,
    val lastStatus: String = "",
    val lastWindows: Int = 0,
    val lastEvents: Int = 0,
    val lastBatches: Int = 0,
)

/** One batch to spool; the body is already canonical JSON and is stored verbatim. */
data class ActivitySpoolInsert(
    val batchId: String,
    val bodyJson: String,
    val bodyDigest: String,
    val coveredEndMs: Long,
)

interface ActivityStore {
    suspend fun exclusions(): Set<String>
    suspend fun addExclusion(packageName: String): Boolean
    suspend fun removeExclusion(packageName: String)
    suspend fun runtime(): ActivityRuntime
    suspend fun saveRuntime(runtime: ActivityRuntime)
    suspend fun putWindowStates(rows: List<ActivityWindowStateRow>)
    suspend fun windowStates(): List<ActivityWindowStateRow>
    suspend fun spool(runId: String, createdAt: Long, inserts: List<ActivitySpoolInsert>): List<String>
    suspend fun pendingBatches(): List<ActivitySpoolBatch>
    suspend fun markAttempt(
        batch: ActivitySpoolBatch,
        error: String?,
        state: String,
        nextAttemptAt: Long = 0,
    )
    suspend fun deleteBatch(batchId: String)
    suspend fun pendingCount(): Int
    suspend fun stalledCount(): Int

    /** Moves stalled batches whose cooldown elapsed back to pending (attempts reset, no data loss). */
    suspend fun releaseStalled(now: Long)

    /** Explicit owner recovery: moves every stalled batch back to pending (bounded, no data loss). */
    suspend fun resetStalled()

    /** Durable terminal-suppression fence: windows that must never be re-read or resent. */
    suspend fun suppressedWindows(): Set<String>

    suspend fun putSuppressedWindows(windowKeys: List<String>, at: Long)
}

class RoomActivityStore(private val database: AppDatabase) : ActivityStore {
    private val dao get() = database.activityDao()

    override suspend fun exclusions(): Set<String> = dao.exclusions().map { it.packageName }.toSet()

    override suspend fun addExclusion(packageName: String): Boolean {
        val valid = ActivityContract.normalizeApp(packageName) ?: return false
        dao.putExclusion(ActivityExcludedPackage(valid, System.currentTimeMillis()))
        return true
    }

    override suspend fun removeExclusion(packageName: String) = dao.deleteExclusion(packageName.trim())

    override suspend fun runtime(): ActivityRuntime {
        val row = dao.runtime() ?: return ActivityRuntime()
        return ActivityRuntime(
            cursorMs = row.cursorMs,
            firstRunDone = row.firstRunDone,
            lastRunAt = row.lastRunAt,
            lastStatus = row.lastStatus,
            lastWindows = row.lastWindows,
            lastEvents = row.lastEvents,
            lastBatches = row.lastBatches,
        )
    }

    override suspend fun saveRuntime(runtime: ActivityRuntime) {
        dao.putRuntime(
            ActivityRuntimeState(
                id = 1,
                cursorMs = runtime.cursorMs,
                firstRunDone = runtime.firstRunDone,
                lastRunAt = runtime.lastRunAt,
                lastStatus = runtime.lastStatus,
                lastWindows = runtime.lastWindows,
                lastEvents = runtime.lastEvents,
                lastBatches = runtime.lastBatches,
            )
        )
    }

    override suspend fun putWindowStates(rows: List<ActivityWindowStateRow>) {
        if (rows.isEmpty()) return
        database.withTransaction { dao.putWindowStates(rows) }
    }

    override suspend fun windowStates(): List<ActivityWindowStateRow> = dao.windowStates()

    override suspend fun spool(
        runId: String,
        createdAt: Long,
        inserts: List<ActivitySpoolInsert>,
    ): List<String> {
        if (inserts.isEmpty()) return emptyList()
        val spooled = mutableListOf<String>()
        database.withTransaction {
            inserts.forEachIndexed { index, insert ->
                // An identical pending body is never duplicated (replay-safe spool).
                if (dao.pendingByDigest(insert.bodyDigest) != null) return@forEachIndexed
                dao.putBatch(
                    ActivitySpoolBatch(
                        batchId = insert.batchId,
                        runId = runId,
                        chunkIndex = index,
                        chunkTotal = inserts.size,
                        bodyJson = insert.bodyJson,
                        bodyDigest = insert.bodyDigest,
                        createdAt = createdAt,
                        attempts = 0,
                        lastError = null,
                        state = "pending",
                        coveredEndMs = insert.coveredEndMs,
                    )
                )
                spooled.add(insert.batchId)
            }
        }
        return spooled
    }

    override suspend fun pendingBatches(): List<ActivitySpoolBatch> = dao.pendingBatches()

    override suspend fun markAttempt(
        batch: ActivitySpoolBatch,
        error: String?,
        state: String,
        nextAttemptAt: Long,
    ) {
        dao.putBatch(batch.copy(lastError = error, state = state, nextAttemptAt = nextAttemptAt))
    }

    override suspend fun deleteBatch(batchId: String) = dao.deleteBatch(batchId)

    override suspend fun pendingCount(): Int = dao.pendingCount()

    override suspend fun stalledCount(): Int = dao.stalledCount()

    override suspend fun releaseStalled(now: Long) = dao.releaseStalled(now)

    override suspend fun resetStalled() = dao.resetStalled()

    override suspend fun suppressedWindows(): Set<String> = dao.suppressedWindowKeys().toSet()

    override suspend fun putSuppressedWindows(windowKeys: List<String>, at: Long) {
        if (windowKeys.isEmpty()) return
        database.withTransaction {
            dao.putSuppressedWindows(windowKeys.distinct().map { ActivitySuppressedWindow(it, at) })
        }
    }
}
