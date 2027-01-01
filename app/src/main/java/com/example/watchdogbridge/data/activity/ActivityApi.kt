package com.example.watchdogbridge.data.activity

import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** One per-entry outcome returned by the server (status stored/duplicate/extended/refused/conflict). */
data class ActivityEntryResult(
    val kind: String,
    val index: Int,
    val status: String,
    val code: String,
)

sealed class ActivityPostResult {
    /** HTTP 200 with batch_status stored or replay: the batch is durably accounted for. */
    data class Ack(
        val batchStatus: String,
        val entries: List<ActivityEntryResult>,
    ) : ActivityPostResult()

    /** HTTP 200 batch_status suppressed: terminal for collectors — drop, never retry or resend. */
    data class Suppressed(val entries: List<ActivityEntryResult>) : ActivityPostResult()

    /** 409 batch_id_conflict or device_identity_conflict: permanent, drop without advancing cursor. */
    data class BatchConflict(val status: Int, val code: String) : ActivityPostResult()

    /** 409 storage_conflict: retryable (keeps the spool). */
    data class StorageConflict(val status: Int, val code: String) : ActivityPostResult()

    /** 503 device_activity_disabled: retryable, keep the spool. */
    data class Disabled(val status: Int, val code: String) : ActivityPostResult()

    /** 429, 5xx, network or unreadable 200: retryable, keep the spool. */
    data class Retryable(val status: Int, val code: String) : ActivityPostResult()

    /** 401 unknown key or 403 domain/device not permitted: stop the run, keep the spool, no retry loop. */
    data class AuthFailure(val status: Int, val code: String) : ActivityPostResult()

    /** 400/413/422 permanent bad batch: drop without advancing the cursor. */
    data class Permanent(val status: Int, val code: String) : ActivityPostResult()
}

/** Minimal transport seam; production uses OkHttp, tests use a fake (no network in unit tests). */
interface ActivityTransport {
    suspend fun post(bodyJson: String): ActivityPostResult
}

/**
 * Response classification for the device-activity ingest route. Pure and fixture
 * testable; payload content is never echoed back into logs or state.
 */
object ActivityResponseParser {
    private val ENTRY_STATUSES = setOf("stored", "duplicate", "extended", "refused", "conflict")

    fun detail(text: String): String = try {
        val parsed = JsonParser.parseString(text)
        if (parsed.isJsonObject) parsed.asJsonObject.get("detail")?.takeIf { it.isJsonPrimitive }?.asString ?: "" else ""
    } catch (_: Exception) {
        ""
    }

    fun classify(status: Int, text: String): ActivityPostResult = when (status) {
        200 -> parseAck(text)
        401 -> ActivityPostResult.AuthFailure(401, safeCode(detail(text), "unauthorized"))
        403 -> ActivityPostResult.AuthFailure(403, safeCode(detail(text), "domain_not_permitted"))
        409 -> when (val code = safeCode(detail(text), "conflict")) {
            "storage_conflict" -> ActivityPostResult.StorageConflict(409, code)
            else -> ActivityPostResult.BatchConflict(409, code)
        }
        503 -> ActivityPostResult.Disabled(503, safeCode(detail(text), "device_activity_disabled"))
        429 -> ActivityPostResult.Retryable(429, "rate_limited")
        404, 405 -> ActivityPostResult.Retryable(status, "route_unavailable")
        in 500..599 -> ActivityPostResult.Retryable(status, safeCode(detail(text), "server_error"))
        400, 413, 422 -> ActivityPostResult.Permanent(status, safeCode(detail(text), "invalid_batch"))
        else -> ActivityPostResult.Permanent(status, safeCode(detail(text), "unexpected_status"))
    }

    private fun parseAck(text: String): ActivityPostResult {
        return try {
            val obj = JsonParser.parseString(text).asJsonObject
            val batchStatus = obj.get("batch_status")?.takeIf { it.isJsonPrimitive }?.asString
                ?: return unreadable()
            if (batchStatus != "stored" && batchStatus != "replay" && batchStatus != "suppressed") return unreadable()
            val entries = mutableListOf<ActivityEntryResult>()
            for (kind in listOf("coverage", "totals", "events")) {
                val array = obj.get(kind)?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
                for (element in array) {
                    if (!element.isJsonObject) return unreadable()
                    val item = element.asJsonObject
                    val index = item.get("index")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt
                        ?: return unreadable()
                    val status = item.get("status")?.takeIf { it.isJsonPrimitive }?.asString ?: return unreadable()
                    if (status !in ENTRY_STATUSES) return unreadable()
                    val code = item.get("code")?.takeIf { it.isJsonPrimitive }?.asString ?: status
                    entries.add(ActivityEntryResult(kind, index, status, code))
                }
            }
            if (batchStatus == "suppressed") {
                ActivityPostResult.Suppressed(entries)
            } else {
                ActivityPostResult.Ack(batchStatus, entries)
            }
        } catch (_: Exception) {
            unreadable()
        }
    }

    private fun unreadable(): ActivityPostResult = ActivityPostResult.Retryable(200, "unreadable_response")

    private fun safeCode(raw: String, fallback: String): String {
        val cleaned = raw.trim().lowercase()
        return if (cleaned.isNotEmpty() && cleaned.matches(Regex("^[a-z0-9_]{1,64}$"))) cleaned else fallback
    }
}

/**
 * Device HTTP client for POST <BASE_URL>v1/ingest/device-activity. Uses the
 * dedicated device-activity producer credential (separate from the hc/2 key)
 * and never logs the body, credential or app names.
 */
class HttpActivityTransport(
    baseUrl: String,
    private val apiKey: () -> String,
) : ActivityTransport {
    private val root = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()
    private val media = "application/json; charset=utf-8".toMediaType()

    companion object {
        const val PATH = "v1/ingest/device-activity"
    }

    override suspend fun post(bodyJson: String): ActivityPostResult = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(root + PATH)
            .header("Accept", "application/json")
            .header("X-API-Key", apiKey())
            .header("X-Source-ID", "watchdogbridge")
            .post(bodyJson.toRequestBody(media))
            .build()
        try {
            client.newCall(request).execute().use { response ->
                ActivityResponseParser.classify(response.code, response.body?.string() ?: "")
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            ActivityPostResult.Retryable(0, "network")
        } catch (_: Exception) {
            ActivityPostResult.Retryable(0, "network")
        }
    }
}
