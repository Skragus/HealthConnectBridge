package com.example.watchdogbridge.data.activity

import android.content.Context
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.worker.WorkerUtil

/**
 * Explicit owner recovery for stalled activity batches (Settings -> Retry Stalled Batches).
 * Moves every stalled spool row back to pending with attempts reset (durable body kept, no
 * data loss) and enqueues an immediate one-time activity run so the retry does not wait for
 * the next six-hour periodic window. Stalled rows also retry automatically after the runner's
 * 24-hour cooldown; this action is the immediate path.
 */
object ActivityRecovery {
    /** @return true when no stalled rows remain and the immediate run was enqueued. */
    suspend fun retryStalled(context: Context, database: AppDatabase): Boolean {
        val dao = database.activityDao()
        dao.resetStalled()
        val remaining = dao.stalledCount()
        if (remaining != 0) return false
        WorkerUtil.enqueueActivityNow(context)
        return true
    }
}
