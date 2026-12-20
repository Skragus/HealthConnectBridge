package com.example.watchdogbridge.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.watchdogbridge.update.UpdateManager
import java.io.IOException

/** Periodic GitHub Releases check; notifies once per newly discovered version. */
class UpdateCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        return try {
            UpdateManager.checkAndStore(applicationContext, notifyIfNewer = true)
            Result.success()
        } catch (e: IOException) {
            Log.w("UpdateCheck", "Update check failed: ${e.message}")
            Result.retry()
        } catch (e: Exception) {
            Log.w("UpdateCheck", "Update check error: ${e.javaClass.simpleName}")
            Result.success()
        }
    }
}
