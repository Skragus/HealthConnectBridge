package com.example.watchdogbridge.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.activity.ActivityCollectRunner
import com.example.watchdogbridge.data.local.AppDatabase
import kotlinx.coroutines.CancellationException

/**
 * Dedicated six-hour Android activity history worker. It is completely
 * independent of HealthConnectDailyWorker (separate unique work name, own
 * scheduling, no shared mutex, no hc/2 code path) and never runs while the
 * opt-in switch is off.
 *
 * Gates before any provider read/send: opt-in switch (default OFF), dedicated
 * device-activity credential, Usage Access and unlocked state (the runner
 * checks the last two before reading UsageEvents). On failure the worker exits
 * cleanly without reading UsageEvents or advancing the cursor.
 */
class ActivityCollectWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        @Volatile
        internal var databaseProvider: (Context) -> AppDatabase = { AppDatabase.getDatabase(it) }

        @Volatile
        internal var runnerFactory: (Context, PreferencesRepository, AppDatabase) -> ActivityCollectRunner =
            { context, prefs, database -> ActivityCollectRunner.defaultRunner(context, prefs, database) }
    }

    override suspend fun doWork(): Result {
        val prefs = PreferencesRepository(applicationContext)
        // Off switch first: no DB/provider/network touch at all.
        if (!prefs.isActivityCollectionEnabled()) {
            Log.i("ActivityCollect", "status=disabled")
            return Result.success()
        }
        // Dedicated device-activity credential is required before any read or send.
        if (prefs.getActivityApiKey().isBlank()) {
            prefs.setActivityStatus(System.currentTimeMillis(), "missing_key", 0, 0, 0)
            Log.w("ActivityCollect", "status=missing_key")
            return Result.success()
        }
        return try {
            val database = databaseProvider(applicationContext)
            val runner = runnerFactory(applicationContext, prefs, database)
            val status = runner.run(enabled = true)
            prefs.setActivityStatus(
                attemptAt = System.currentTimeMillis(),
                status = status.status,
                cursorMs = status.cursorMs,
                pending = status.pending,
                stalled = status.stalled,
            )
            // Counts and states only — never app names or event content.
            Log.i(
                "ActivityCollect",
                "status=${status.status} windows=${status.windowsRead} events=${status.events} " +
                    "batches=${status.batchesSpooled} acked=${status.batchesAcked} " +
                    "dropped=${status.batchesDropped} pending=${status.pending} stalled=${status.stalled}"
            )
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            // Spool is durable; a failure never creates a retry loop and never touches health sync.
            Log.w("ActivityCollect", "status=error error_type=${error.javaClass.simpleName}")
            Result.success()
        }
    }
}
