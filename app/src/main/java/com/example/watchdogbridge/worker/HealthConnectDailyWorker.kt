package com.example.watchdogbridge.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.SyncStatus
import com.example.watchdogbridge.data.hc2.Hc2SyncRunner
import com.example.watchdogbridge.data.hc2.resolveRequestedTypes
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.network.RemoteDateRange
import com.example.watchdogbridge.network.RemoteSyncInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * One serialized worker for periodic history, manual sync, custom backfill and
 * remote-triggered requests. It runs the per-type hc/2 pipeline only; the
 * legacy v1 upload path is retired. With no hc/2 credential it stops cleanly
 * with a non-retry outcome and makes no network call. A rejected hc/2
 * credential stops the run with no silent downgrade.
 */
class HealthConnectDailyWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        // Serializes manual/backfill/remote requests with periodic work in this app process.
        private val syncMutex = Mutex()

        /** Test seams; production defaults build the real database and hc/2 runner. */
        @Volatile
        internal var databaseProvider: (Context) -> AppDatabase = { AppDatabase.getDatabase(it) }

        @Volatile
        internal var hc2RunnerFactory: (Context, PreferencesRepository, AppDatabase) -> Hc2SyncRunner =
            { context, prefs, database -> Hc2SyncRunner(context, prefs, database) }
    }

    override suspend fun doWork(): Result = syncMutex.withLock {
        val prefs = PreferencesRepository(applicationContext)
        if (prefs.isHc2Configured()) {
            val database = databaseProvider(applicationContext)
            val today = LocalDate.now()
            val remote = RemoteSyncInput.fromMap(inputData.keyValueMap)
            val datedRemote = remote.requestId != null && remote.isDated()
            val start: LocalDate
            val end: LocalDate
            val remoteStart = remote.startDate
            val remoteEnd = remote.endDate
            if (datedRemote) {
                // Dated remote request: apply requested dates, capped at UTC today.
                when (
                    val resolved = RemoteDateRange.resolve(
                        remoteStart,
                        remoteEnd,
                        LocalDate.now(ZoneOffset.UTC),
                    )
                ) {
                    is RemoteDateRange.Ok -> {
                        start = resolved.start
                        end = resolved.end
                    }
                    RemoteDateRange.Invalid -> return@withLock Result.failure()
                }
            } else {
                end = inputData.getString("end_date")?.let(LocalDate::parse) ?: today
                start = inputData.getString("start_date")?.let(LocalDate::parse)
                    ?: today.minusDays(inputData.getInt("days", prefs.getLookbackDays() - 1).toLong())
                if (start > end || end > today || ChronoUnit.DAYS.between(start, end) > 3660) {
                    return@withLock Result.failure()
                }
            }
            return@withLock runHc2(prefs, database, start, end, remote, datedRemote)
        }
        Log.w("Hc2Sync", SyncStatus.MISSING_HC2_KEY_REASON)
        Result.failure()
    }

    private suspend fun runHc2(
        prefs: PreferencesRepository,
        database: AppDatabase,
        start: LocalDate,
        end: LocalDate,
        remote: RemoteSyncInput = RemoteSyncInput.fromMap(emptyMap()),
        datedRemote: Boolean = false,
    ): Result {
        return try {
            val runner = hc2RunnerFactory(applicationContext, prefs, database)
            runner.flushPendingAcks()
            val types = resolveRequestedTypes(remote.types)
            val outcome = runner.run(
                startDate = start,
                endDate = end,
                zone = ZoneId.systemDefault(),
                types = types,
                fullRead = remote.full,
                remoteRequestId = remote.requestId,
                resumed = remote.resumed,
                datedRemote = datedRemote,
            )
            val merged = outcome.merged()
            val remoteId = remote.requestId
            val claimToken = remote.claimToken
            if (remoteId != null && claimToken != null && Hc2SyncRunner.shouldReportRemote(outcome)) {
                runner.reportRemote(remoteId, claimToken, merged, outcome.range)
            }
            Log.i(
                "Hc2Sync",
                "hc/2 sync status=${merged.overallStatus()} units=${merged.units.size} " +
                    "complete=${merged.counts["complete"] ?: 0} unchanged=${merged.counts["unchanged"] ?: 0} " +
                    "failed_units=${(merged.counts["failed"] ?: 0) + (merged.counts["partial"] ?: 0)} " +
                    "auth_rejected=${outcome.authRejected} blocking=${merged.blockingReason ?: "none"}"
            )
            if (!outcome.needsRetry && !outcome.authRejected) {
                prefs.setLastSyncRun(System.currentTimeMillis())
            }
            when {
                outcome.needsRetry -> Result.retry()
                else -> Result.success()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("Hc2Sync", "hc/2 sync failed error_type=${error.javaClass.simpleName}")
            Result.retry()
        }
    }
}
