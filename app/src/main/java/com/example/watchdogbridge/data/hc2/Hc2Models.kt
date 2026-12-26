package com.example.watchdogbridge.data.hc2

import com.example.watchdogbridge.data.local.Hc2PendingUnit
import com.google.gson.JsonElement
import java.time.Instant

/** Record types carried on hc/2 in the configured bounded lookback window. */
val HC2_RECORD_TYPES: List<String> = listOf(
    "StepsRecord",
    "SleepSessionRecord",
    "HeartRateRecord",
    "RestingHeartRateRecord",
    "ExerciseSessionRecord",
    "WeightRecord",
    "BodyFatRecord",
    "NutritionRecord",
    "ActiveCaloriesBurnedRecord",
    "TotalCaloriesBurnedRecord",
    "DistanceRecord",
    "HydrationRecord",
    "BloodPressureRecord",
    "Vo2MaxRecord",
    "BasalMetabolicRateRecord",
    "BodyWaterMassRecord",
    "BoneMassRecord",
    "LeanBodyMassRecord",
    "FloorsClimbedRecord",
    "ElevationGainedRecord",
    "OxygenSaturationRecord",
    "RespiratoryRateRecord",
    "HeartRateVariabilityRmssdRecord",
    "BodyTemperatureRecord",
    "HeightRecord",
    "BloodGlucoseRecord",
)

const val AGGREGATE_TYPE = "StepsAggregate"
const val HC2_CONTRACT = "hc/2"

data class Window(val start: Instant, val end: Instant) {
    val startIso: String get() = iso(start)
    val endIso: String get() = iso(end)
}

fun iso(instant: Instant): String = instant.toString()

/** Outcome of one type/window read from the phone's provider. */
sealed class TypeRead {
    data class Complete(val records: List<JsonElement>) : TypeRead()
    data class Partial(
        val records: List<JsonElement>,
        val actualStart: Instant,
        val actualEnd: Instant,
    ) : TypeRead()
    data class NoData(val state: String) : TypeRead() // permission_denied/disabled/history_limited/unavailable/failed
}

sealed class AggregateRead {
    data class Value(val count: Long) : AggregateRead()
    data class NoData(val state: String) : AggregateRead() // permission_denied/unavailable/failed
}

data class ChangesDrain(
    val upsertIds: List<String>,
    val deletedIds: List<String>,
    val nextToken: String,
    val expired: Boolean,
)

interface Hc2Backend {
    val deviceId: String
    val epoch: String
    suspend fun grantedPermissions(): Set<String>
    suspend fun readRecords(type: String, start: Instant, end: Instant): TypeRead
    suspend fun aggregateSteps(start: Instant, end: Instant): AggregateRead
    suspend fun changesToken(type: String): String?
    suspend fun drainChanges(type: String, token: String): ChangesDrain
}

sealed class SendResult {
    data class Accepted(
        val receipt: String,
        val state: String,
        val digest: String?,
        val counts: Map<String, Int>,
        val projection: String?,
    ) : SendResult()

    data class Conflict(val detail: String) : SendResult() // 409
    data class AuthFailure(val status: Int, val detail: String) : SendResult() // 401/403
    data class Permanent(val status: Int, val detail: String) : SendResult() // 400/413/422
    data class Retryable(val status: Int, val detail: String) : SendResult() // 5xx/timeouts
}

interface Hc2Transport {
    suspend fun sendUnit(canonicalBody: String): SendResult
}

/** Persistent client-side state: spooled requests, window digests, change cursors. */
interface Hc2Store {
    suspend fun allPending(): List<Hc2PendingUnit>
    suspend fun pendingForType(type: String): List<Hc2PendingUnit>
    suspend fun putPending(unit: Hc2PendingUnit)
    suspend fun deletePending(requestId: String)
    suspend fun window(key: String): com.example.watchdogbridge.data.local.Hc2WindowState?
    suspend fun putWindow(state: com.example.watchdogbridge.data.local.Hc2WindowState)
    suspend fun token(type: String): String?
    suspend fun putToken(type: String, token: String, updatedAt: Long)
    suspend fun deleteToken(type: String)
}

data class UnitSummary(
    val type: String,
    val state: String,
    val count: Int,
    val receipt: String?,
    val unchanged: Boolean,
)

data class SyncReport(
    val startedAt: Instant,
    val completedAt: Instant,
    val units: List<UnitSummary>,
    val counts: Map<String, Int>,
    val authRejected: Boolean,
    val blockingReason: String?,
    val receipts: List<String>,
) {
    /** succeeded / partial / failed for the remote-sync result contract. */
    fun overallStatus(): String {
        if (authRejected) return "failed"
        val complete = counts["complete"] ?: 0
        val unchanged = counts["unchanged"] ?: 0
        val failed = (counts["failed"] ?: 0) + (counts["partial"] ?: 0)
        val noData = (counts["permission_denied"] ?: 0) + (counts["unavailable"] ?: 0) +
            (counts["history_limited"] ?: 0) + (counts["disabled"] ?: 0)
        val acknowledged = complete + unchanged + noData
        return when {
            blocked() -> "failed"
            failed > 0 && acknowledged == 0 -> "failed"
            failed > 0 -> "partial"
            blockingReason != null && (complete + unchanged) == 0 -> "failed"
            acknowledged == 0 -> "failed"
            else -> "succeeded"
        }
    }

    fun blocked(): Boolean = blockingReason in setOf(
        "authorization_rejected",
        "not_configured",
        "request_conflict_identity",
    )

    /** True when every acknowledged unit was an unchanged confirm or explicit no-data. */
    fun unchangedOnly(): Boolean =
        units.isNotEmpty() && units.none { it.state == "complete" && !it.unchanged } &&
            units.any { it.unchanged }
}
