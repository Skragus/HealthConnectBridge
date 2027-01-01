package com.example.watchdogbridge

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.*
import androidx.work.testing.WorkManagerTestInitHelper
import com.example.watchdogbridge.network.RemoteSyncRequest
import com.example.watchdogbridge.worker.*
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScheduleMigrationTest {
    /** Keeps enqueued work unfinished so scheduling/dedupe assertions test WorkManager, not worker runs. */
    private class HangingWorker(
        appContext: Context,
        params: WorkerParameters,
    ) : ListenableWorker(appContext, params) {
        override fun startWork(): ListenableFuture<Result> = SettableFuture.create()
    }

    private fun testWorkManager(context: Application): WorkManager {
        val config = Configuration.Builder()
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters,
                ): ListenableWorker = HangingWorker(appContext, workerParameters)
            })
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        return WorkManager.getInstance(context)
    }

    @Test fun upgradingCancelsOldJobsAndLeavesExactlyOnePeriodicSync() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val manager = testWorkManager(context)
        val old = PeriodicWorkRequestBuilder<HealthConnectIntradayWorker>(1, TimeUnit.HOURS)
            .setInitialDelay(1, TimeUnit.DAYS).addTag("intraday_sync").build()
        manager.enqueueUniquePeriodicWork("HealthConnectIntradaySync", ExistingPeriodicWorkPolicy.KEEP, old).result.get()
        val manual = OneTimeWorkRequestBuilder<HealthConnectIntradayWorker>().addTag("manual_intraday_sync")
            .setInitialDelay(1, TimeUnit.DAYS).build()
        manager.enqueue(manual).result.get()
        WorkerUtil.reconcile(context)
        WorkerUtil.reconcile(context)
        assertTrue(manager.getWorkInfosForUniqueWork("HealthConnectIntradaySync").get().all { it.state.isFinished })
        assertEquals(WorkInfo.State.CANCELLED, manager.getWorkInfoById(manual.id).get()!!.state)
        val active = manager.getWorkInfosForUniqueWork(WorkerUtil.PERIODIC_NAME).get().filter { !it.state.isFinished }
        assertEquals(1, active.size)
    }

    @Test fun remoteCheckAndRemoteSyncSchedulingDeduplicates() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val manager = testWorkManager(context)
        WorkerUtil.scheduleRemoteChecks(context)
        WorkerUtil.scheduleRemoteChecks(context)
        Thread.sleep(300)
        val checks = manager.getWorkInfosForUniqueWork(WorkerUtil.REMOTE_CHECK_NAME).get().filter { !it.state.isFinished }
        assertEquals(1, checks.size)
        // The six-hour data sync stays independent of remote checks.
        WorkerUtil.reconcile(context)
        val periodic = manager.getWorkInfosForUniqueWork(WorkerUtil.PERIODIC_NAME).get().filter { !it.state.isFinished }
        assertEquals(1, periodic.size)
        val first = WorkerUtil.enqueueRemote(context, "request-1", "claim-a")
        val second = WorkerUtil.enqueueRemote(context, "request-1", "claim-a")
        assertEquals(first, second)
        val remote = manager.getWorkInfosByTag("remote_sync").get().filter { !it.state.isFinished }
        assertEquals(1, remote.size)
        assertEquals(first, remote.single().id)
    }

    @Test fun remoteSyncRefreshesClaimTokenAndDeduplicatesIdenticalClaims() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val manager = testWorkManager(context)
        val request = RemoteSyncRequest(
            id = "request-refresh",
            claimToken = "claim-1",
            lookback = "requested",
            startDate = "2026-03-05",
            endDate = "2026-03-05",
            types = listOf("NutritionRecord"),
        )
        val first = WorkerUtil.enqueueRemote(context, request)
        val duplicate = WorkerUtil.enqueueRemote(context, request)
        assertEquals(first, duplicate)
        val resumed = request.copy(claimToken = "claim-2", claimAttempt = 2, resumed = true)
        val refreshed = WorkerUtil.enqueueRemote(context, resumed)
        assertNotEquals(first, refreshed)
        val oldInfo = manager.getWorkInfoById(first).get()
        assertTrue(oldInfo == null || oldInfo.state == WorkInfo.State.CANCELLED)
        val active = manager.getWorkInfosForUniqueWork("HealthConnectRemoteSync:request-refresh")
            .get().filter { !it.state.isFinished }
        assertEquals(1, active.size)
        assertEquals(refreshed, active.single().id)
        assertTrue(active.single().tags.contains("remote_claim:claim-2"))
    }

    @Test fun activityScheduleIsSeparateSixHourUniqueJobAndKeepsOneAcrossRebootUpgrade() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val manager = testWorkManager(context)
        // Reconcile runs on app start, reboot and app upgrade; it must keep ONE activity job.
        WorkerUtil.reconcile(context)
        WorkerUtil.reconcile(context)
        WorkerUtil.scheduleActivityCollection(context)
        Thread.sleep(300)
        val activity = manager.getWorkInfosForUniqueWork(WorkerUtil.ACTIVITY_PERIODIC_NAME).get()
            .filter { !it.state.isFinished }
        assertEquals("exactly one periodic activity job after reboot/upgrade reconciliation", 1, activity.size)
        assertTrue(activity.single().tags.contains("activity_collection"))
        val health = manager.getWorkInfosForUniqueWork(WorkerUtil.PERIODIC_NAME).get()
            .filter { !it.state.isFinished }
        assertEquals(1, health.size)
        assertNotEquals("activity and health are separate unique jobs", activity.single().id, health.single().id)

        // Cancelling the health job never cancels the independent activity job.
        manager.cancelUniqueWork(WorkerUtil.PERIODIC_NAME).result.get()
        assertEquals(
            1,
            manager.getWorkInfosForUniqueWork(WorkerUtil.ACTIVITY_PERIODIC_NAME).get().filter { !it.state.isFinished }.size,
        )

        // Manual "Collect now" is its own deduplicated one-time job, not a health worker.
        val first = WorkerUtil.enqueueActivityNow(context)
        val second = WorkerUtil.enqueueActivityNow(context)
        assertEquals(first, second)
        val manual = manager.getWorkInfosByTag("activity_collection_manual").get().filter { !it.state.isFinished }
        assertEquals(1, manual.size)
        assertEquals(first, manual.single().id)
    }
}
