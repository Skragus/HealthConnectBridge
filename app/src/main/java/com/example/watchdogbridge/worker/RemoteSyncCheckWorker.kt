package com.example.watchdogbridge.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.healthconnectbridge.BuildConfig
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.network.Hc2Api
import com.example.watchdogbridge.network.RemotePoll

/**
 * Device-initiated outbound check for a queued remote sync request.
 * Runs on a 15-minute WorkManager periodic schedule (Android may defer it under
 * Doze/App Standby or when offline). It never reads Health Connect itself: a
 * claimed request is handed to the existing serialized sync worker.
 */
class RemoteSyncCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val prefs = PreferencesRepository(applicationContext)
        if (!prefs.isHc2Configured()) return Result.success()
        val api = Hc2Api(
            baseUrl = BuildConfig.BASE_URL,
            apiKey = { prefs.getV2ApiKey() },
            device = { prefs.getDeviceId() },
        )
        return when (val poll = api.nextRequest()) {
            is RemotePoll.None, is RemotePoll.Unauthorized -> Result.success()
            is RemotePoll.Retry -> Result.retry()
            is RemotePoll.Found -> {
                WorkerUtil.enqueueRemote(applicationContext, poll.id, poll.claimToken)
                Result.success()
            }
        }
    }
}
