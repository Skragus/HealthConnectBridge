package com.example.watchdogbridge.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.watchdogbridge.data.HealthConnectRepository
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.hc2.Hc2SyncRunner
import com.example.watchdogbridge.data.hc2.resolveRequestedTypes
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.data.local.DailySyncState
import com.example.watchdogbridge.data.model.DailyIngestRequest
import com.example.watchdogbridge.data.model.Source
import com.example.watchdogbridge.network.NetworkClient
import com.example.watchdogbridge.network.RemoteDateRange
import com.example.watchdogbridge.network.RemoteSyncInput
import com.example.watchdogbridge.util.DataHasher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * One serialized worker for periodic history, manual sync, custom backfill and
 * remote-triggered requests. When an hc/2 credential is configured it runs the
 * per-type hc/2 pipeline; otherwise it keeps the supported legacy v1 path.
 * A rejected hc/2 credential stops the run with no silent legacy fallback.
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
        val database = databaseProvider(applicationContext)
        val dao = database.dailySyncStateDao()
        val repo = HealthConnectRepository(applicationContext)
        NetworkClient.initialize(applicationContext)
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
        if (prefs.isHc2Configured()) {
            return@withLock runHc2(prefs, database, start, end, remote, datedRemote)
        }
        if (prefs.getApiKey().isBlank()) return@withLock Result.retry()
        try {
            if (!repo.hasPermissions()) return@withLock Result.retry()
            val zone = ZoneId.systemDefault()
            var needsRetry = false
            // Most recent day first; a failed older backfill does not starve today.
            for (offset in 0..ChronoUnit.DAYS.between(start, end)) {
                val day = end.minusDays(offset)
                val dayString = day.toString()
                val read = repo.readSnapshot(
                    day.atStartOfDay(zone).toInstant().toEpochMilli(),
                    day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                )
                val request = DailyIngestRequest(
                    date = dayString, rawJson = read.rawJson,
                    source = Source(deviceId = prefs.getDeviceId(), collectedAt = Instant.now().toString())
                )
                val hash = DataHasher.computeHash(request)
                val previous = dao.getSyncState(dayString)
                if (read.complete && previous?.dataHash == hash) continue
                val response = NetworkClient.api.postDaily(request)
                // Partial records are durable server-side, but must not acknowledge a
                // complete local snapshot. Retry failed pages/types on the next run.
                if (response.isSuccessful && read.complete) {
                    dao.insertOrUpdate(
                        DailySyncState(
                            date = dayString, dataHash = hash,
                            lastSyncedAt = System.currentTimeMillis()
                        )
                    )
                } else {
                    needsRetry = true
                    Log.w("HistoricalSync", "Snapshot needs retry status=${response.code()} complete=${read.complete}")
                }
                delay(1000)
            }
            if (!needsRetry) prefs.setLastSyncRun(System.currentTimeMillis())
            if (needsRetry) Result.retry() else Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("HistoricalSync", "Sync failed error_type=${error.javaClass.simpleName}")
            Result.retry()
        }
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
