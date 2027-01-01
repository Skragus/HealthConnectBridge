package com.example.watchdogbridge.data.comparison

import com.example.watchdogbridge.data.export.EXPORT_CLIENT_PREFIX
import java.time.Instant
import java.util.UUID

/** Weekly own-record readback comparison bounds (mirror the ContextKernel server contract). */
const val COMPARISON_RANGE_DAYS = 30
const val COMPARISON_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000
const val COMPARISON_MAX_DAYS = 62
const val COMPARISON_MAX_RECORDS_PER_DAY = 200
const val COMPARISON_MAX_RECORDS_TOTAL = 2000
const val COMPARISON_MAX_BYTES = 1_000_000
const val COMPARISON_READ_PERMISSION = "android.permission.health.READ_NUTRITION"

/**
 * One own NutritionRecord read back from Health Connect. Deliberately carries no
 * name, note or other meal content: only identity, version, calories and start.
 */
data class OwnNutritionRecord(
    val clientRecordId: String?,
    val hcRecordId: String?,
    val version: Long,
    val caloriesKcal: Double?,
    val startTime: Instant?,
)

/** Result of one own-record read; `complete=false` means a partial/failed/denied read. */
data class OwnNutritionRead(
    val records: List<OwnNutritionRecord>,
    val complete: Boolean,
    val permissionMissing: Boolean = false,
    val failure: String? = null,
)

object OwnNutritionFilter {
    /**
     * Own records are this app's exported nutrition records: `contextkernel:` client id
     * prefix or the app's own package data origin.
     */
    fun isOwn(clientRecordId: String?, dataOriginPackage: String?, appPackage: String): Boolean {
        if (clientRecordId != null && clientRecordId.startsWith(EXPORT_CLIENT_PREFIX)) return true
        return appPackage.isNotBlank() && dataOriginPackage == appPackage
    }

    /**
     * Server requires `contextkernel:<canonical uuid>` (Python `uuid.UUID` rejects the
     * lenient Java `UUID.fromString` forms like `1-1-1-1-1`, which would make the whole
     * report 422). Records that cannot be expressed in the contract are never invented
     * into a valid id; callers flag the day incomplete.
     */
    private val CANONICAL_UUID =
        Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    fun reportableClientRecordId(clientRecordId: String?): String? {
        if (clientRecordId == null || !clientRecordId.startsWith(EXPORT_CLIENT_PREFIX)) return null
        val suffix = clientRecordId.removePrefix(EXPORT_CLIENT_PREFIX)
        if (!CANONICAL_UUID.matches(suffix)) return null
        return try {
            UUID.fromString(suffix)
            clientRecordId
        } catch (_: Exception) {
            null
        }
    }
}
