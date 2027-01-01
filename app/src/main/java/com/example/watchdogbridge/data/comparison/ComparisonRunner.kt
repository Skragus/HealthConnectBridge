package com.example.watchdogbridge.data.comparison

import android.content.Context
import com.example.healthconnectbridge.BuildConfig
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.export.HttpExportTransport
import com.example.watchdogbridge.data.local.AppDatabase
import kotlinx.coroutines.CancellationException
import java.time.LocalDate
import java.time.ZoneOffset

/** Redacted comparison summary for logs/status (counts and states only, never food names). */
data class ComparisonRunStatus(
    val status: String,
    val complete: Boolean = false,
    val readPermission: String = "unknown",
    val days: Int = 0,
    val records: Int = 0,
    val rebuilt: Int = 0,
)

/**
 * Weekly own-record readback comparison. Reads only the bridge's own nutrition records for
 * the last 30 UTC days, rebuilds the local written-record index from what Health Connect
 * still has (no Health Connect writes), and reports IDs, versions and calories per day.
 * Incomplete reads are reported as incomplete, never as zero/absent.
 */
class NutritionComparisonRunner(
    private val transport: ComparisonTransport,
    private val provider: ComparisonProvider,
    private val store: ComparisonStore,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val today: () -> LocalDate = { LocalDate.now(ZoneOffset.UTC) },
) {
    companion object {
        fun defaultRunner(
            context: Context,
            prefs: PreferencesRepository,
            database: AppDatabase,
        ): NutritionComparisonRunner = NutritionComparisonRunner(
            transport = HttpExportTransport(BuildConfig.BASE_URL) { prefs.getV2ApiKey() },
            provider = HealthConnectComparisonBackend(context),
            store = RoomComparisonStore(database),
        )
    }

    suspend fun run(enabled: Boolean = true): ComparisonRunStatus {
        if (!enabled) return ComparisonRunStatus(status = "disabled")
        val rangeEnd = today()
        val rangeStart = rangeEnd.minusDays(COMPARISON_RANGE_DAYS - 1L)
        var permissionGranted = try {
            provider.hasReadPermission()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        val read = if (!permissionGranted) {
            OwnNutritionRead(emptyList(), complete = false, permissionMissing = true)
        } else {
            try {
                provider.readOwnNutrition(
                    rangeStart.atStartOfDay(ZoneOffset.UTC).toInstant(),
                    rangeEnd.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                OwnNutritionRead(
                    records = emptyList(),
                    complete = false,
                    failure = "provider_${error.javaClass.simpleName}",
                )
            }
        }
        if (read.permissionMissing) permissionGranted = false

        var rebuilt = 0
        if (read.records.isNotEmpty()) {
            rebuilt = try {
                store.rebuildIndex(read.records, now())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                0
            }
        }

        val report = ComparisonReportBuilder.build(read, rangeStart, rangeEnd)
        val body = report.json()
        val baseStatus = when {
            read.permissionMissing || !permissionGranted -> "permission_missing"
            read.failure != null -> "read_failed"
            !report.complete -> "incomplete"
            else -> "ok"
        }
        val send = if (body.toByteArray(Charsets.UTF_8).size > COMPARISON_MAX_BYTES) {
            ComparisonSendResult.Permanent(413)
        } else {
            try {
                transport.sendComparison(body)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ComparisonSendResult.Retry
            }
        }
        val status = when (send) {
            ComparisonSendResult.Accepted -> baseStatus
            is ComparisonSendResult.AuthFailure -> "auth_failed_${send.status}"
            ComparisonSendResult.PermissionMissing -> "permission_denied_http"
            ComparisonSendResult.RateLimited -> "rate_limited"
            ComparisonSendResult.Retry -> "retry"
            is ComparisonSendResult.Permanent -> "request_rejected_${send.status}"
        }
        return ComparisonRunStatus(
            status = status,
            complete = report.complete,
            readPermission = if (permissionGranted) "granted" else "missing",
            days = report.days.size,
            records = report.recordCount,
            rebuilt = rebuilt,
        )
    }
}
