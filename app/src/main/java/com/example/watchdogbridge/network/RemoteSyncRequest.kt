package com.example.watchdogbridge.network

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * A claimed Kernel remote sync request. Dated requests carry start/end dates,
 * optional record types and the full-read flag; configured-lookback requests
 * leave those null/false. `claim_attempt`/`resumed` let a re-claimed range
 * continue from its first unfinished window.
 */
data class RemoteSyncRequest(
    val id: String,
    val claimToken: String,
    val lookback: String = "configured",
    val startDate: String? = null,
    val endDate: String? = null,
    val types: List<String>? = null,
    val full: Boolean = false,
    val claimAttempt: Int = 1,
    val resumed: Boolean = false,
) {
    companion object {
        /** Capabilities this bridge build reports on every poll. */
        val CAPABILITIES: List<String> = listOf("date_range", "record_types", "full_read")

        fun capabilityParam(): String = CAPABILITIES.joinToString(",")

        fun pollUrl(baseUrl: String, device: String, capabilities: String = capabilityParam()): String =
            Hc2Api.nextRequestUrl(baseUrl, device, capabilities)

        fun parse(obj: JsonObject): RemoteSyncRequest {
            val typesElement = obj.get("types")
            val types = if (typesElement != null && typesElement.isJsonArray) {
                typesElement.asJsonArray.mapNotNull { element: JsonElement ->
                    element.takeIf { it.isJsonPrimitive }?.asString
                }
            } else {
                null
            }
            return RemoteSyncRequest(
                id = obj.get("id").asString,
                claimToken = obj.get("claim_token").asString,
                lookback = obj.get("lookback")?.takeIf { it.isJsonPrimitive }?.asString ?: "configured",
                startDate = obj.get("start_date")?.takeIf { it.isJsonPrimitive }?.asString,
                endDate = obj.get("end_date")?.takeIf { it.isJsonPrimitive }?.asString,
                types = types,
                full = obj.get("full")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
                claimAttempt = obj.get("claim_attempt")?.takeIf { it.isJsonPrimitive }?.asInt ?: 1,
                resumed = obj.get("resumed")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
            )
        }

        /** Parse the poll response body; null means no claimnable request. */
        fun parsePoll(text: String): RemoteSyncRequest? {
            val root = JsonParser.parseString(text).asJsonObject
            val request = root.get("request") ?: return null
            if (request.isJsonNull || !request.isJsonObject) return null
            return parse(request.asJsonObject)
        }
    }
}

/** Pure worker-input view of a remote request (Data.keyValueMap round-trip). */
data class RemoteSyncInput(
    val requestId: String?,
    val claimToken: String?,
    val lookback: String,
    val startDate: String?,
    val endDate: String?,
    val types: List<String>?,
    val full: Boolean,
    val claimAttempt: Int,
    val resumed: Boolean,
) {
    /** True only for an actually dated remote request; configured lookback stays on the legacy path. */
    fun isDated(): Boolean = lookback == "requested" || startDate != null || endDate != null

    companion object {
        const val KEY_REQUEST_ID = "remote_request_id"
        const val KEY_CLAIM_TOKEN = "remote_claim_token"
        const val KEY_LOOKBACK = "remote_lookback"
        const val KEY_START_DATE = "remote_start_date"
        const val KEY_END_DATE = "remote_end_date"
        const val KEY_TYPES = "remote_types"
        const val KEY_FULL = "remote_full"
        const val KEY_CLAIM_ATTEMPT = "remote_claim_attempt"
        const val KEY_RESUMED = "remote_resumed"

        fun fromMap(values: Map<String, Any?>): RemoteSyncInput {
            val requestId = values[KEY_REQUEST_ID] as? String
            if (requestId == null) {
                return RemoteSyncInput(
                    requestId = null,
                    claimToken = null,
                    lookback = "configured",
                    startDate = null,
                    endDate = null,
                    types = null,
                    full = false,
                    claimAttempt = 1,
                    resumed = false,
                )
            }
            val rawTypes = values[KEY_TYPES]
            val types = when (rawTypes) {
                is List<*> -> rawTypes.filterIsInstance<String>()
                is Array<*> -> rawTypes.filterIsInstance<String>()
                else -> null
            }
            return RemoteSyncInput(
                requestId = requestId,
                claimToken = values[KEY_CLAIM_TOKEN] as? String,
                lookback = values[KEY_LOOKBACK] as? String ?: "configured",
                startDate = values[KEY_START_DATE] as? String,
                endDate = values[KEY_END_DATE] as? String,
                types = types,
                full = values[KEY_FULL] as? Boolean ?: false,
                claimAttempt = values[KEY_CLAIM_ATTEMPT] as? Int ?: 1,
                resumed = values[KEY_RESUMED] as? Boolean ?: false,
            )
        }
    }
}

/** Resolved inclusive date range for a dated remote request, capped at UTC today. */
sealed class RemoteDateRange {
    data class Ok(val start: LocalDate, val end: LocalDate) : RemoteDateRange()
    data object Invalid : RemoteDateRange()

    companion object {
        const val MAX_RANGE_DAYS = 3660L

        fun resolve(startDate: String?, endDate: String?, todayUtc: LocalDate): RemoteDateRange {
            if (startDate == null || endDate == null) return Invalid
            val start = runCatching { LocalDate.parse(startDate) }.getOrNull() ?: return Invalid
            val end = runCatching { LocalDate.parse(endDate) }.getOrNull() ?: return Invalid
            if (start > end) return Invalid
            val cappedEnd = if (end > todayUtc) todayUtc else end
            if (start > cappedEnd) return Invalid
            if (ChronoUnit.DAYS.between(start, cappedEnd) + 1 > MAX_RANGE_DAYS) return Invalid
            return Ok(start, cappedEnd)
        }
    }
}
