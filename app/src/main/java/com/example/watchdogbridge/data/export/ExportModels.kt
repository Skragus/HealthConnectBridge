package com.example.watchdogbridge.data.export

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.time.Instant
import java.time.ZoneOffset

const val EXPORT_CLIENT_PREFIX = "contextkernel:"
const val EXPORT_WRITE_PERMISSION = "android.permission.health.WRITE_NUTRITION"
const val EXPORT_PAGE_LIMIT = 100
const val EXPORT_RECEIPT_LIMIT = 100
const val EXPORT_MAX_ERROR_CHARS = 500
const val EXPORT_RECEIPT_MAX_BYTES = 1_000_000

/** Exact export record object delivered by ContextKernel for wanted=present items. */
data class ExportRecordSpec(
    val clientRecordId: String,
    val name: String,
    val start: String,
    val end: String,
    val zoneOffset: String,
    val mealType: String,
    val caloriesKcal: Double,
    val proteinG: Double? = null,
    val carbsG: Double? = null,
    val fatG: Double? = null,
    val recordingMethod: String = "manual_entry",
)

data class ExportPendingItem(
    val entryId: String,
    val clientRecordId: String,
    val wanted: String,
    val version: Long,
    val contentHash: String?,
    val hcRecordId: String?,
    val confirmedVersion: Long? = null,
    val recordJson: String? = null,
)

data class ExportPendingPage(
    val items: List<ExportPendingItem>,
    val nextCursor: String?,
    val hasMore: Boolean,
)

sealed class PendingFetch {
    data class Ok(val page: ExportPendingPage) : PendingFetch()
    data class AuthFailure(val status: Int) : PendingFetch()
    data object PermissionMissing : PendingFetch()
    data object RateLimited : PendingFetch()
    data object Retry : PendingFetch()
    data class Permanent(val status: Int) : PendingFetch()
}

data class ExportReceiptItem(
    val clientRecordId: String,
    val state: String,
    val version: Long,
    val hcRecordId: String? = null,
    val error: String? = null,
)

sealed class ReceiptSendResult {
    data object Accepted : ReceiptSendResult()
    data class AuthFailure(val status: Int) : ReceiptSendResult()
    data object PermissionMissing : ReceiptSendResult()
    data object RateLimited : ReceiptSendResult()
    data object Retry : ReceiptSendResult()
    data class Permanent(val status: Int) : ReceiptSendResult()
}

/** Bounded, defensive parser for the export record JSON; unknown values stay absent (never zero). */
object ExportRecordParser {
    fun parse(json: String?): ExportRecordSpec? {
        if (json.isNullOrBlank()) return null
        return try {
            parse(JsonParser.parseString(json))
        } catch (_: Exception) {
            null
        }
    }

    fun parse(element: JsonElement?): ExportRecordSpec? {
        if (element == null || !element.isJsonObject) return null
        val obj = element.asJsonObject
        val clientRecordId = obj.string("client_record_id") ?: return null
        val name = obj.string("name") ?: return null
        val start = obj.string("start") ?: return null
        val end = obj.string("end") ?: return null
        val zoneOffset = obj.string("zone_offset") ?: return null
        val mealType = obj.string("meal_type") ?: return null
        val calories = obj.finiteNumber("calories_kcal") ?: return null
        if (calories < 0.0) return null
        val protein = obj.optionalFiniteNumber("protein_g") ?: if (obj.has("protein_g") && !obj.get("protein_g").isJsonNull) return null else null
        val carbs = obj.optionalFiniteNumber("carbs_g") ?: if (obj.has("carbs_g") && !obj.get("carbs_g").isJsonNull) return null else null
        val fat = obj.optionalFiniteNumber("fat_g") ?: if (obj.has("fat_g") && !obj.get("fat_g").isJsonNull) return null else null
        val startInstant = try { Instant.parse(start) } catch (_: Exception) { return null }
        val endInstant = try { Instant.parse(end) } catch (_: Exception) { return null }
        if (endInstant < startInstant) return null
        try { ZoneOffset.of(zoneOffset) } catch (_: Exception) { return null }
        return ExportRecordSpec(
            clientRecordId = clientRecordId,
            name = name,
            start = start,
            end = end,
            zoneOffset = zoneOffset,
            mealType = mealType,
            caloriesKcal = calories,
            proteinG = protein,
            carbsG = carbs,
            fatG = fat,
            recordingMethod = obj.string("recording_method") ?: "manual_entry",
        )
    }

    private fun com.google.gson.JsonObject.string(name: String): String? {
        val value = get(name) ?: return null
        if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) return null
        return value.asString
    }

    private fun com.google.gson.JsonObject.finiteNumber(name: String): Double? {
        val value = get(name) ?: return null
        if (!value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) return null
        val number = value.asDouble
        if (number.isNaN() || number.isInfinite()) return null
        return number
    }

    private fun com.google.gson.JsonObject.optionalFiniteNumber(name: String): Double? {
        val value = get(name) ?: return null
        if (value.isJsonNull) return null
        if (!value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) return null
        val number = value.asDouble
        if (number.isNaN() || number.isInfinite()) return null
        return number
    }
}
