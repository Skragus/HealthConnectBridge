package com.example.watchdogbridge.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.SyncStatus
import com.example.watchdogbridge.data.comparison.NutritionComparisonRunner
import com.example.watchdogbridge.data.export.NutritionExportRunner
import com.example.watchdogbridge.data.hc2.Hc2SyncRunner
import com.example.watchdogbridge.data.hc2.SyncReport
import com.example.watchdogbridge.data.hc2.resolveRequestedTypes
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.network.RemoteDateRange
import com.example.watchdogbridge.network.RemoteSyncInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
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

        @Volatile
        internal var exportRunnerFactory: (Context, PreferencesRepository, AppDatabase) -> NutritionExportRunner =
            { context, prefs, database -> NutritionExportRunner.defaultRunner(context, prefs, database) }

        @Volatile
        internal var comparisonRunnerFactory: (Context, PreferencesRepository, AppDatabase) -> NutritionComparisonRunner =
            { context, prefs, database -> NutritionComparisonRunner.defaultRunner(context, prefs, database) }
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
        val types = resolveRequestedTypes(remote.types)
        var runner: Hc2SyncRunner? = null
        return try {
            val active = hc2RunnerFactory(applicationContext, prefs, database)
            runner = active
            active.flushPendingAcks()
            val outcome = active.run(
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
                active.reportRemote(remoteId, claimToken, merged, outcome.range)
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
            val inboundResult = when {
                outcome.needsRetry -> Result.retry()
                else -> Result.success()
            }
            // Opt-in export pass runs right after inbound under the same serialized
            // worker. Its own failure (network, permission, provider) never delays,
            // fails or alters the inbound sync result or its remote ack.
            try {
                runExportPass(prefs, database)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.w("Hc2Export", "export pass failed error_type=${error.javaClass.simpleName}")
            }
            // Weekly own-record readback comparison runs after the export pass under its
            // own error boundary: a readback/report failure, rate limit, missing
            // READ_NUTRITION permission or network error never fails, delays or alters
            // inbound sync, its remote ack or the export pass.
            try {
                runComparisonPass(prefs, database)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.w("Hc2Export", "comparison pass failed error_type=${error.javaClass.simpleName}")
            }
            return inboundResult
        } catch (cancelled: CancellationException) {
            // WorkManager cancelled the coroutine (e.g. 10-minute limit): persist a
            // durable terminal ack so the claimed request is not left silently
            // unacked and re-claimed forever; the next worker start flushes it.
            val active = runner ?: try {
                hc2RunnerFactory(applicationContext, prefs, database)
            } catch (_: Throwable) {
                null
            }
            if (active != null) {
                withContext(NonCancellable) {
                    try {
                        persistTerminalAck(
                            active, remote, datedRemote, start, end,
                            reason = "worker_cancelled", flush = false,
                        )
                    } catch (secondary: Throwable) {
                        Log.w("Hc2Sync", "hc/2 cancel ack failed error_type=${secondary.javaClass.simpleName}")
                    }
                }
            }
            throw cancelled
        } catch (error: Throwable) {
            // An Error such as OutOfMemoryError must produce a failure report/ack,
            // not a silent process death or an endless re-claim loop.
            Log.w("Hc2Sync", "hc/2 sync failed error_type=${error.javaClass.simpleName}")
            try {
                val active = runner ?: hc2RunnerFactory(applicationContext, prefs, database)
                persistTerminalAck(
                    active, remote, datedRemote, start, end,
                    reason = "worker_error:${error.javaClass.simpleName}", flush = true,
                )
            } catch (secondary: Throwable) {
                Log.w("Hc2Sync", "hc/2 failure ack error_type=${secondary.javaClass.simpleName}")
            }
            Result.failure()
        }
    }

    /** Export status is logged as counts/states only — never food names or contents. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun runExportPass(prefs: PreferencesRepository, database: AppDatabase) {
        if (!prefs.isExportEnabled()) {
            Log.i("Hc2Export", "export status=disabled")
            return
        }
        val runner = exportRunnerFactory(applicationContext, prefs, database)
        val status = runner.run(enabled = true)
        prefs.setExportStatus(
            attemptAt = System.currentTimeMillis(),
            status = status.status,
            waiting = status.waiting,
            failed = status.failed,
            permission = status.permission,
        )
        if (status.status == "ok") {
            prefs.setExportSuccess(System.currentTimeMillis())
        }
        Log.i(
            "Hc2Export",
            "export status=${status.status} fetched=${status.fetched} written=${status.written} " +
                "deleted=${status.deleted} rejected=${status.rejected} retry=${status.retry} " +
                "receipts=${status.receiptsAccepted} waiting=${status.waiting} failed=${status.failed} " +
                "permission=${status.permission}"
        )
    }

    /**
     * Weekly own-record comparison: only when export is opted in and the persisted gate is
     * due (at most once per 7 days; a run within 7 days makes no provider read or network
     * call). The attempt timestamp is persisted before the read so permission/read/network
     * failures retry on the next weekly window, never in a tight loop. Logs carry counts
     * and state only — never food names, bodies or credentials.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun runComparisonPass(prefs: PreferencesRepository, database: AppDatabase) {
        if (!prefs.isExportEnabled()) {
            Log.i("Hc2Export", "comparison status=disabled")
            return
        }
        val now = System.currentTimeMillis()
        if (!prefs.isComparisonDue(now)) {
            Log.i("Hc2Export", "comparison status=not_due")
            return
        }
        prefs.setComparisonLastAt(now)
        val runner = comparisonRunnerFactory(applicationContext, prefs, database)
        val status = runner.run(enabled = true)
        prefs.setComparisonStatus(
            attemptAt = now,
            status = status.status,
            complete = status.complete,
            readPermission = status.readPermission,
        )
        Log.i(
            "Hc2Export",
            "comparison status=${status.status} complete=${status.complete} days=${status.days} " +
                "records=${status.records} rebuilt=${status.rebuilt} read_permission=${status.readPermission}"
        )
    }

    private suspend fun persistTerminalAck(
        runner: Hc2SyncRunner,
        remote: RemoteSyncInput,
        datedRemote: Boolean,
        start: LocalDate,
        end: LocalDate,
        reason: String,
        flush: Boolean,
    ) {
        val requestId = remote.requestId ?: return
        val claimToken = remote.claimToken ?: return
        val at = Instant.now()
        val report = SyncReport(
            startedAt = at,
            completedAt = at,
            units = emptyList(),
            counts = sortedMapOf("units" to 0, "failed" to 0),
            authRejected = false,
            blockingReason = reason,
            receipts = emptyList(),
        )
        val range = if (datedRemote) {
            Hc2SyncRunner.RemoteRangeOutcome(
                requestedStartDate = start.toString(),
                requestedEndDate = end.toString(),
                readStartDate = null,
                readEndDate = null,
                windows = emptyList(),
                complete = false,
                receipts = emptyList(),
            )
        } else {
            null
        }
        if (flush) {
            runner.reportRemote(requestId, claimToken, report, range)
        } else {
            runner.persistRemoteAck(requestId, claimToken, report, range)
        }
    }
}
