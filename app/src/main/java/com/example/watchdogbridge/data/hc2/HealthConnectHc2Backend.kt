package com.example.watchdogbridge.data.hc2

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyTemperatureRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.BoneMassRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.export.EXPORT_CLIENT_PREFIX
import com.google.gson.JsonElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.Instant

/**
 * Real Health Connect source for hc/2. Native identities, revisions, precise
 * instants, offsets and stage order are preserved by Gson serialization of the
 * library records (same field shape as the cycle 1 wire fixtures). Never logs
 * payloads, credentials or change tokens.
 */
class HealthConnectHc2Backend(
    context: Context,
    private val prefs: PreferencesRepository,
) : Hc2Backend {
    private val tag = "Hc2Backend"
    private val appPackage = context.packageName
    private val client by lazy { HealthConnectClient.getOrCreate(context) }

    companion object {
        /**
         * Own exported nutrition records (ContextKernel client ids or this app's
         * own package) must never be read back and uploaded as inbound meals.
         */
        fun isOwnNutrition(metadataClientRecordId: String?, dataOriginPackage: String?, appPackage: String): Boolean {
            if (metadataClientRecordId != null && metadataClientRecordId.startsWith(EXPORT_CLIENT_PREFIX)) return true
            return appPackage.isNotBlank() && dataOriginPackage == appPackage
        }

        fun isOwnNutritionRecord(record: NutritionRecord, appPackage: String): Boolean =
            isOwnNutrition(record.metadata.clientRecordId, record.metadata.dataOrigin?.packageName, appPackage)

        fun filterOwnNutritionRecords(records: List<NutritionRecord>, appPackage: String): List<NutritionRecord> =
            records.filterNot { isOwnNutritionRecord(it, appPackage) }
    }

    override val deviceId: String get() = prefs.getDeviceId()
    override val epoch: String get() = prefs.getEpoch()

    private val recordTypes = listOf(
        StepsRecord::class,
        SleepSessionRecord::class,
        HeartRateRecord::class,
        RestingHeartRateRecord::class,
        ExerciseSessionRecord::class,
        WeightRecord::class,
        BodyFatRecord::class,
        NutritionRecord::class,
        ActiveCaloriesBurnedRecord::class,
        TotalCaloriesBurnedRecord::class,
        DistanceRecord::class,
        HydrationRecord::class,
        BloodPressureRecord::class,
        Vo2MaxRecord::class,
        BasalMetabolicRateRecord::class,
        BodyWaterMassRecord::class,
        BoneMassRecord::class,
        LeanBodyMassRecord::class,
        FloorsClimbedRecord::class,
        ElevationGainedRecord::class,
        OxygenSaturationRecord::class,
        RespiratoryRateRecord::class,
        HeartRateVariabilityRmssdRecord::class,
        BodyTemperatureRecord::class,
        HeightRecord::class,
        BloodGlucoseRecord::class,
    ).associateBy { it.simpleName ?: "" }

    private val historyPermission = "android.permission.health.READ_HEALTH_DATA_HISTORY"

    private var lastProviderCall = 0L
    @Volatile
    private var cachedPermissions: Pair<Long, Set<String>>? = null

    /** Pace Health Connect provider calls to stay inside its read rate limits. */
    private suspend fun pace(intervalMs: Long) {
        val wait = intervalMs - (SystemClock.elapsedRealtime() - lastProviderCall)
        if (wait > 0) delay(wait)
        lastProviderCall = SystemClock.elapsedRealtime()
    }

    private fun isQuota(error: Exception): Boolean {
        val message = error.message?.lowercase() ?: return false
        return message.contains("quota") ||
            message.contains("too many") ||
            message.contains("rate limit")
    }

    override suspend fun grantedPermissions(): Set<String> {
        val now = SystemClock.elapsedRealtime()
        cachedPermissions?.let { (at, value) -> if (now - at < 20_000) return value }
        val value = try {
            client.permissionController.getGrantedPermissions()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(tag, "permission read failed error=${error.javaClass.simpleName}")
            emptySet()
        }
        cachedPermissions = SystemClock.elapsedRealtime() to value
        return value
    }

    /**
     * Bounded provider read: at most one 1,000-record provider page is held (and
     * handed to [onPage] for durable spooling) before the next page token is
     * fetched. Single-page reads stay on the existing Complete path; multi-page
     * reads never accumulate the whole window in memory.
     */
    override suspend fun readRecordsBounded(
        type: String,
        start: Instant,
        end: Instant,
        onPage: suspend (List<JsonElement>) -> Unit,
    ): TypeRead {
        val kclass = recordTypes[type] ?: return TypeRead.NoData("unavailable")
        val granted = grantedPermissions()
        val permission = Hc2SyncEngine.readPermission(type)
        if (permission == null || permission !in granted) return TypeRead.NoData("permission_denied")
        if (start < Instant.now().minus(Duration.ofDays(30)) && historyPermission !in granted) {
            return TypeRead.NoData("history_limited")
        }
        val filter = TimeRangeFilter.between(start, end)
        var attempt = 0
        while (true) {
            attempt++
            val seenTokens = mutableSetOf<String>()
            var token: String? = null
            var emittedPages = 0
            var emittedRecords = 0
            var lastPageElements: List<JsonElement>? = null
            try {
                do {
                    pace(800)
                    val response = client.readRecords(
                        ReadRecordsRequest(
                            recordType = kclass,
                            timeRangeFilter = filter,
                            pageSize = 1000,
                            pageToken = token,
                        )
                    )
                    val rawRecords = response.records
                    val visibleRecords = if (kclass == NutritionRecord::class) {
                        rawRecords.filterNot { record ->
                            (record as? NutritionRecord)?.let { isOwnNutritionRecord(it, appPackage) } == true
                        }
                    } else {
                        rawRecords
                    }
                    val elements = visibleRecords
                        .map { Hc2Json.recordTree(it) }
                        .sortedBy { Hc2Json.recordId(it) }
                    lastPageElements = elements
                    token = response.pageToken?.takeIf { it.isNotBlank() }
                    if (token != null && !seenTokens.add(token)) {
                        throw IllegalStateException("repeated page token")
                    }
                    if (emittedPages == 0 && token == null) {
                        return TypeRead.Complete(elements)
                    }
                    onPage(elements)
                    lastPageElements = null
                    emittedPages++
                    emittedRecords += elements.size
                } while (token != null)
                return TypeRead.Streamed(recordCount = emittedRecords, pageCount = emittedPages)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SecurityException) {
                return TypeRead.NoData("permission_denied")
            } catch (error: UnsupportedOperationException) {
                return TypeRead.NoData("unavailable")
            } catch (error: Exception) {
                if (attempt == 1 && isQuota(error) && emittedRecords == 0) {
                    // Provider read quota: wait once for the window to recover.
                    delay(40_000)
                    continue
                }
                Log.w(tag, "read failed type=$type error=${error.javaClass.simpleName}")
                if (emittedPages == 0) {
                    val elements = lastPageElements
                    if (!elements.isNullOrEmpty()) {
                        val bounds = actualBounds(elements, start, end)
                        return TypeRead.Partial(elements, bounds.first, bounds.second)
                    }
                }
                return TypeRead.NoData("failed")
            }
        }
    }

    private fun actualBounds(
        elements: List<JsonElement>,
        start: Instant,
        end: Instant,
    ): Pair<Instant, Instant> {
        var low: Instant? = null
        var high: Instant? = null
        for (element in elements) {
            if (!element.isJsonObject) continue
            val obj = element.asJsonObject
            val startText = obj.get("startTime")?.takeIf { it.isJsonPrimitive }?.asString
                ?: obj.get("time")?.takeIf { it.isJsonPrimitive }?.asString
            val endText = obj.get("endTime")?.takeIf { it.isJsonPrimitive }?.asString ?: startText
            val recordStart = try { startText?.let(Instant::parse) } catch (_: Exception) { null }
            val recordEnd = try { endText?.let(Instant::parse) } catch (_: Exception) { null }
            if (recordStart != null && (low == null || recordStart < low)) low = recordStart
            if (recordEnd != null && (high == null || recordEnd > high)) high = recordEnd
        }
        val lo = maxOf(start, low ?: start)
        val hi = minOf(end, high ?: end)
        return if (lo < hi) lo to hi else start to end
    }

    override suspend fun aggregateSteps(start: Instant, end: Instant): AggregateRead {
        val granted = grantedPermissions()
        if (Hc2SyncEngine.readPermission("StepsRecord") !in granted) {
            return AggregateRead.NoData("permission_denied")
        }
        var attempt = 0
        while (true) {
            attempt++
            try {
                pace(300)
                val result = client.aggregate(
                    AggregateRequest(
                        metrics = setOf(StepsRecord.COUNT_TOTAL),
                        timeRangeFilter = TimeRangeFilter.between(start, end),
                        dataOriginFilter = emptySet(),
                    )
                )
                val count = result[StepsRecord.COUNT_TOTAL]
                return if (count == null) {
                    AggregateRead.NoData("unavailable")
                } else {
                    AggregateRead.Value(count)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SecurityException) {
                return AggregateRead.NoData("permission_denied")
            } catch (error: UnsupportedOperationException) {
                return AggregateRead.NoData("unavailable")
            } catch (error: Exception) {
                if (attempt == 1 && isQuota(error)) {
                    delay(40_000)
                    continue
                }
                Log.w(tag, "aggregate failed error=${error.javaClass.simpleName}")
                return AggregateRead.NoData("failed")
            }
        }
    }

    override suspend fun changesToken(type: String): String? {
        val kclass = recordTypes[type] ?: return null
        return try {
            pace(200)
            client.getChangesToken(ChangesTokenRequest(recordTypes = setOf(kclass)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // Provider/SDK capability gap: snapshot-only for this type.
            null
        }
    }

    override suspend fun drainChanges(type: String, token: String): ChangesDrain {
        val kclass = recordTypes[type]
            ?: return ChangesDrain(emptyList(), emptyList(), token, expired = true)
        val upserts = mutableListOf<String>()
        val deletes = mutableListOf<String>()
        var current = token
        var pages = 0
        return try {
            while (pages < 20) {
                pace(200)
                val response = client.getChanges(current)
                if (response.changesTokenExpired) {
                    return ChangesDrain(emptyList(), emptyList(), token, expired = true)
                }
                for (change in response.changes) {
                    when (change) {
                        is UpsertionChange -> upserts.add(change.record.metadata.id)
                        is DeletionChange -> deletes.add(change.recordId)
                    }
                }
                current = response.nextChangesToken
                pages++
                if (!response.hasMore) {
                    return ChangesDrain(upserts, deletes, current, expired = false)
                }
            }
            ChangesDrain(upserts, deletes, current, expired = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(tag, "changes drain failed type=$type error=${error.javaClass.simpleName}")
            ChangesDrain(emptyList(), emptyList(), token, expired = false)
        }
    }
}
