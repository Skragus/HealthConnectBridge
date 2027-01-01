package com.example.watchdogbridge.data.comparison

import android.content.Context
import android.os.SystemClock
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.example.watchdogbridge.data.hc2.HealthConnectHc2Backend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.time.Instant

/** Read-only Health Connect nutrition boundary; there is no write/update/delete API here. */
interface ComparisonProvider {
    suspend fun hasReadPermission(): Boolean
    suspend fun readOwnNutrition(start: Instant, end: Instant): OwnNutritionRead
}

/**
 * Real Health Connect reader for the weekly weekly readback. Pages with pageToken,
 * paces provider calls and detects a partial/denied/failed read as incomplete. It never
 * writes, updates or deletes a Health Connect record and never reads meal names.
 */
class HealthConnectComparisonBackend private constructor(
    private val appPackage: String,
    private val grantedPermissions: suspend () -> Set<String>,
    private val fetchPage: suspend (Instant, Instant, String?) -> NutritionPage,
    private val paceMs: Long,
) : ComparisonProvider {

    data class NutritionPage(val records: List<NutritionRecord>, val nextToken: String?)

    constructor(context: Context) : this(
        context.applicationContext.packageName,
        { HealthConnectClient.getOrCreate(context.applicationContext).permissionController.getGrantedPermissions() },
        { start, end, token ->
            val response = HealthConnectClient.getOrCreate(context.applicationContext).readRecords(
                ReadRecordsRequest(
                    recordType = NutritionRecord::class,
                    timeRangeFilter = TimeRangeFilter.between(start, end),
                    pageSize = 1000,
                    pageToken = token,
                )
            )
            NutritionPage(response.records, response.pageToken)
        },
        800L,
    )

    private var lastProviderCall = 0L

    override suspend fun hasReadPermission(): Boolean = try {
        COMPARISON_READ_PERMISSION in grantedPermissions()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    override suspend fun readOwnNutrition(start: Instant, end: Instant): OwnNutritionRead {
        val granted = try {
            grantedPermissions()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptySet()
        }
        if (COMPARISON_READ_PERMISSION !in granted) {
            return OwnNutritionRead(emptyList(), complete = false, permissionMissing = true)
        }
        val out = mutableListOf<OwnNutritionRecord>()
        val seenTokens = mutableSetOf<String>()
        var token: String? = null
        var pages = 0
        var complete = true
        var failure: String? = null
        try {
            do {
                pace()
                val page = fetchPage(start, end, token)
                for (record in page.records) {
                    if (!HealthConnectHc2Backend.isOwnNutritionRecord(record, appPackage)) continue
                    out.add(
                        OwnNutritionRecord(
                            clientRecordId = record.metadata.clientRecordId,
                            hcRecordId = record.metadata.id,
                            version = record.metadata.clientRecordVersion,
                            caloriesKcal = record.energy?.inKilocalories,
                            startTime = record.startTime,
                        )
                    )
                }
                val next = page.nextToken?.takeIf { it.isNotBlank() }
                token = next
                pages++
                if (token != null && !seenTokens.add(token)) {
                    complete = false
                    failure = "repeated_page_token"
                    break
                }
                if (pages >= MAX_PAGES) {
                    if (token != null) {
                        complete = false
                        failure = "page_bound"
                    }
                    break
                }
            } while (token != null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            return OwnNutritionRead(
                records = out,
                complete = false,
                permissionMissing = out.isEmpty(),
                failure = if (out.isEmpty()) null else "permission_revoked",
            )
        } catch (error: Exception) {
            complete = false
            failure = "provider_${error.javaClass.simpleName}"
        }
        return OwnNutritionRead(out, complete, permissionMissing = false, failure = failure)
    }

    private suspend fun pace() {
        if (paceMs <= 0) return
        val now = SystemClock.elapsedRealtime()
        if (lastProviderCall > 0) {
            val wait = paceMs - (now - lastProviderCall)
            if (wait > 0) delay(wait)
        }
        lastProviderCall = SystemClock.elapsedRealtime()
    }

    companion object {
        const val MAX_PAGES = 100

        /** Test seam: no Android provider or pacing; still exercises the page/own-filter loop. */
        fun forTesting(
            appPackage: String,
            granted: suspend () -> Set<String>,
            fetchPage: suspend (Instant, Instant, String?) -> NutritionPage,
        ): HealthConnectComparisonBackend =
            HealthConnectComparisonBackend(appPackage, granted, fetchPage, paceMs = 0L)
    }
}
