package com.example.watchdogbridge.worker

import android.content.Context
import androidx.work.*
import com.example.watchdogbridge.network.RemoteSyncInput
import com.example.watchdogbridge.network.RemoteSyncRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

object WorkerUtil {
    const val PERIODIC_NAME = "HealthConnectDailySync"
    const val UPDATE_PERIODIC_NAME = "UpdateCheck"
    const val REMOTE_CHECK_NAME = "RemoteSyncCheck"
    /** Separate unique periodic work for Android activity history; never shares the health mutex. */
    const val ACTIVITY_PERIODIC_NAME = "ActivityCollect"
    const val ACTIVITY_MANUAL_NAME = "ActivityCollectNow"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scheduleMutex = Mutex()
    val retiredNames = listOf("HealthConnectIntradaySync")
    val retiredTags = listOf("intraday_sync", "manual_intraday_sync")

    fun scheduleWorkers(context: Context) {
        scope.launch { reconcile(context.applicationContext) }
    }

    fun scheduleUpdateChecks(context: Context) {
        scope.launch {
            withContext(Dispatchers.IO) {
                val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(12, TimeUnit.HOURS)
                    .setConstraints(
                        Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                    )
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                    .build()
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    UPDATE_PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, request
                ).result.get()
            }
        }
    }

    suspend fun reconcile(context: Context) = scheduleMutex.withLock {
        withContext(Dispatchers.IO) {
            val manager = WorkManager.getInstance(context)
            retiredNames.forEach { manager.cancelUniqueWork(it).result.get() }
            retiredTags.forEach { manager.cancelAllWorkByTag(it).result.get() }
            val request = PeriodicWorkRequestBuilder<HealthConnectDailyWorker>(6, TimeUnit.HOURS,
                30, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresBatteryNotLow(true).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
                .addTag("daily_sync")
                .build()
            // Stable name and UPDATE preserve one periodic job across upgrades/restarts.
            manager.enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, request).result.get()
            enqueueActivityPeriodic(manager)
        }
    }

    /**
     * Separate six-hour activity-history job with its own unique name, upload
     * constraints and backoff. UPDATE keeps exactly one job across reboot and
     * app upgrade; it never shares the health worker's name, mutex or code path.
     */
    private fun enqueueActivityPeriodic(manager: WorkManager) {
        val request = PeriodicWorkRequestBuilder<ActivityCollectWorker>(6, TimeUnit.HOURS,
            30, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .addTag("activity_collection")
            .build()
        manager.enqueueUniquePeriodicWork(ACTIVITY_PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, request).result.get()
    }

    /** Ensures the activity-history periodic job exists without reconciling health work. */
    fun scheduleActivityCollection(context: Context) {
        scope.launch {
            withContext(Dispatchers.IO) {
                enqueueActivityPeriodic(WorkManager.getInstance(context))
            }
        }
    }

    /** Optional manual "Collect now" run; independent of health manual/remote work. */
    suspend fun enqueueActivityNow(context: Context): java.util.UUID = withContext(Dispatchers.IO) {
        val manager = WorkManager.getInstance(context)
        val existing = manager.getWorkInfosForUniqueWork(ACTIVITY_MANUAL_NAME).get()
            .firstOrNull { !it.state.isFinished }
        if (existing != null) return@withContext existing.id
        val request = OneTimeWorkRequestBuilder<ActivityCollectWorker>()
            .addTag("activity_collection_manual")
            .build()
        manager.enqueueUniqueWork(ACTIVITY_MANUAL_NAME, ExistingWorkPolicy.KEEP, request).result.get()
        request.id
    }

    /** Periodic outbound check for a queued remote sync request; independent of the 6h data sync. */
    fun scheduleRemoteChecks(context: Context) {
        scope.launch {
            withContext(Dispatchers.IO) {
                val request = PeriodicWorkRequestBuilder<RemoteSyncCheckWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(
                        Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                    )
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
                    .addTag("remote_sync_check")
                    .build()
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    REMOTE_CHECK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request
                ).result.get()
            }
        }
    }

    /** Worker input carrying every claimed-request field (dated/types/full/resume). */
    fun remoteInput(request: RemoteSyncRequest): Data {
        val builder = Data.Builder()
            .putString(RemoteSyncInput.KEY_REQUEST_ID, request.id)
            .putString(RemoteSyncInput.KEY_CLAIM_TOKEN, request.claimToken)
            .putString(RemoteSyncInput.KEY_LOOKBACK, request.lookback)
            .putBoolean(RemoteSyncInput.KEY_FULL, request.full)
            .putInt(RemoteSyncInput.KEY_CLAIM_ATTEMPT, request.claimAttempt)
            .putBoolean(RemoteSyncInput.KEY_RESUMED, request.resumed)
        request.startDate?.let { builder.putString(RemoteSyncInput.KEY_START_DATE, it) }
        request.endDate?.let { builder.putString(RemoteSyncInput.KEY_END_DATE, it) }
        request.types?.let { builder.putStringArray(RemoteSyncInput.KEY_TYPES, it.toTypedArray()) }
        return builder.build()
    }

    /** Hand a claimed remote request to the existing serialized sync worker. */
    suspend fun enqueueRemote(context: Context, request: RemoteSyncRequest): java.util.UUID =
        scheduleMutex.withLock {
            withContext(Dispatchers.IO) {
                val manager = WorkManager.getInstance(context)
                val name = "HealthConnectRemoteSync:${request.id}"
                val tokenTag = "remote_claim:${request.claimToken}"
                val pending = manager.getWorkInfosForUniqueWork(name).get().firstOrNull { !it.state.isFinished }
                if (pending != null && tokenTag in pending.tags) return@withContext pending.id
                val data = remoteInput(request)
                val work = OneTimeWorkRequestBuilder<HealthConnectDailyWorker>()
                    .setInputData(data)
                    .addTag("remote_sync")
                    .addTag(tokenTag)
                    .build()
                // A refreshed claim token replaces unfinished work for the same request;
                // identical request id + claim token still dedupes via the tag check above.
                val policy = if (pending != null) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
                manager.enqueueUniqueWork(name, policy, work).result.get()
                work.id
            }
        }

    /** Compatibility overload for callers that only have the request id and claim token. */
    suspend fun enqueueRemote(context: Context, requestId: String, claimToken: String): java.util.UUID =
        enqueueRemote(context, RemoteSyncRequest(id = requestId, claimToken = claimToken))

    suspend fun enqueueManual(context: Context, data: Data = Data.EMPTY): java.util.UUID = scheduleMutex.withLock {
        withContext(Dispatchers.IO) {
            val manager = WorkManager.getInstance(context)
            val key = java.util.UUID.nameUUIDFromBytes(data.keyValueMap.toSortedMap().toString().toByteArray())
            val name = "HealthConnectManualSync:$key"
            val pending = manager.getWorkInfosForUniqueWork(name).get().firstOrNull { !it.state.isFinished }
            if (pending != null) return@withContext pending.id
            val request = OneTimeWorkRequestBuilder<HealthConnectDailyWorker>()
                .setInputData(data).addTag("historical_manual_sync").build()
            manager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request).result.get()
            request.id
        }
    }
}
