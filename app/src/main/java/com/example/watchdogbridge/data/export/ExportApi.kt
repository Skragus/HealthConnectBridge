package com.example.watchdogbridge.data.export

import com.example.watchdogbridge.data.comparison.COMPARISON_MAX_BYTES
import com.example.watchdogbridge.data.comparison.ComparisonHttpClassifier
import com.example.watchdogbridge.data.comparison.ComparisonSendResult
import com.example.watchdogbridge.data.comparison.ComparisonTransport
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

interface ExportTransport {
    suspend fun fetchPending(cursor: String?, limit: Int): PendingFetch
    suspend fun sendReceipts(items: List<ExportReceiptItem>): ReceiptSendResult
}

/**
 * Device HTTP client for the ContextKernel nutrition export endpoints.
 * Sends X-API-Key and X-Source-ID: watchdogbridge; never logs payloads,
 * credentials or food names. Uses the same root as Hc2Api (BuildConfig.BASE_URL).
 */
class HttpExportTransport(
    baseUrl: String,
    private val apiKey: () -> String,
) : ExportTransport, ComparisonTransport {
    private val root = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()
    private val media = "application/json; charset=utf-8".toMediaType()

    private data class Reply(val status: Int, val text: String)

    private fun call(url: String, body: String?): Reply {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("X-API-Key", apiKey())
            .header("X-Source-ID", "watchdogbridge")
        if (body != null) builder.post(body.toRequestBody(media)) else builder.get()
        client.newCall(builder.build()).execute().use { response ->
            return Reply(response.code, response.body?.string() ?: "")
        }
    }

    override suspend fun fetchPending(cursor: String?, limit: Int): PendingFetch = withContext(Dispatchers.IO) {
        val bounded = limit.coerceIn(1, EXPORT_PAGE_LIMIT)
        val url = buildString {
            append(root)
            append("api/hc-export/pending?limit=")
            append(bounded)
            val c = cursor?.takeIf { it.isNotBlank() }
            if (c != null) {
                append("&cursor=")
                append(URLEncoder.encode(c, "UTF-8"))
            }
        }
        val reply = try {
            call(url, null)
        } catch (_: IOException) {
            return@withContext PendingFetch.Retry
        } catch (_: Exception) {
            return@withContext PendingFetch.Retry
        }
        when (reply.status) {
            200 -> parsePending(reply.text)
            401 -> PendingFetch.AuthFailure(reply.status)
            403 -> PendingFetch.PermissionMissing
            429 -> PendingFetch.RateLimited
            400, 413, 422 -> PendingFetch.Permanent(reply.status)
            in 500..599 -> PendingFetch.Retry
            else -> PendingFetch.Permanent(reply.status)
        }
    }

    private fun parsePending(text: String): PendingFetch {
        return try {
            val obj = JsonParser.parseString(text).asJsonObject
            val array = obj.get("items")?.takeIf { it.isJsonArray }?.asJsonArray
                ?: return PendingFetch.Retry
            val items = mutableListOf<ExportPendingItem>()
            if (array.size() > EXPORT_PAGE_LIMIT) return PendingFetch.Permanent(200)
            for (element in array) {
                if (!element.isJsonObject) return PendingFetch.Retry
                val item = element.asJsonObject
                val entryId = item.get("entry_id")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: return PendingFetch.Retry
                val clientRecordId = item.get("client_record_id")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: return PendingFetch.Retry
                val wanted = item.get("wanted")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: return PendingFetch.Retry
                if (wanted != "present" && wanted != "absent") return PendingFetch.Permanent(200)
                val version = item.get("version")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
                    ?: return PendingFetch.Retry
                val contentHash = item.get("content_hash")?.takeIf { it.isJsonPrimitive }?.asString
                val hcRecordId = item.get("hc_record_id")?.takeIf { it.isJsonPrimitive }?.asString
                val confirmedVersion = item.get("confirmed_version")
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
                val recordJson = item.get("record")?.takeIf { it.isJsonObject }?.toString()
                items.add(
                    ExportPendingItem(
                        entryId = entryId,
                        clientRecordId = clientRecordId,
                        wanted = wanted,
                        version = version,
                        contentHash = contentHash,
                        hcRecordId = hcRecordId,
                        confirmedVersion = confirmedVersion,
                        recordJson = recordJson,
                    )
                )
            }
            val hasMore = obj.get("has_more")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
                ?: false
            val nextCursor = obj.get("next_cursor")?.takeIf { it.isJsonPrimitive }?.asString
            PendingFetch.Ok(ExportPendingPage(items, nextCursor, hasMore))
        } catch (_: Exception) {
            PendingFetch.Retry
        }
    }

    override suspend fun sendReceipts(items: List<ExportReceiptItem>): ReceiptSendResult = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext ReceiptSendResult.Accepted
        if (items.size > EXPORT_RECEIPT_LIMIT) return@withContext ReceiptSendResult.Permanent(413)
        val array = com.google.gson.JsonArray()
        for (item in items) {
            if (item.state !in setOf("written", "deleted", "rejected", "retry")) {
                return@withContext ReceiptSendResult.Permanent(422)
            }
            val obj = JsonObject().apply {
                addProperty("client_record_id", item.clientRecordId)
                addProperty("state", item.state)
                addProperty("version", item.version)
                val hcId = item.hcRecordId?.takeIf { it.isNotBlank() }
                if (hcId != null && item.state == "written") addProperty("hc_record_id", hcId.take(255))
                val error = sanitizeError(item.error)
                if (error != null && (item.state == "rejected" || item.state == "retry")) {
                    addProperty("error", error)
                }
            }
            array.add(obj)
        }
        val body = JsonObject().apply { add("items", array) }.toString()
        if (body.toByteArray(Charsets.UTF_8).size > EXPORT_RECEIPT_MAX_BYTES) {
            return@withContext ReceiptSendResult.Permanent(413)
        }
        val reply = try {
            call(root + "api/hc-export/receipts", body)
        } catch (_: IOException) {
            return@withContext ReceiptSendResult.Retry
        } catch (_: Exception) {
            return@withContext ReceiptSendResult.Retry
        }
        when (reply.status) {
            200 -> ReceiptSendResult.Accepted
            401 -> ReceiptSendResult.AuthFailure(reply.status)
            403 -> ReceiptSendResult.PermissionMissing
            429 -> ReceiptSendResult.RateLimited
            400, 413, 422 -> ReceiptSendResult.Permanent(reply.status)
            in 500..599 -> ReceiptSendResult.Retry
            else -> ReceiptSendResult.Permanent(reply.status)
        }
    }

    /** Weekly own-record comparison report; same headers/root and error classification. */
    override suspend fun sendComparison(body: String): ComparisonSendResult = withContext(Dispatchers.IO) {
        if (body.toByteArray(Charsets.UTF_8).size > COMPARISON_MAX_BYTES) {
            return@withContext ComparisonSendResult.Permanent(413)
        }
        val reply = try {
            call(root + "api/hc-export/comparison", body)
        } catch (_: IOException) {
            return@withContext ComparisonSendResult.Retry
        } catch (_: Exception) {
            return@withContext ComparisonSendResult.Retry
        }
        ComparisonHttpClassifier.classify(reply.status)
    }

    companion object {
        fun sanitizeError(error: String?): String? {
            val cleaned = error?.replace(Regex("[\\r\\n\\t]+"), " ")?.trim()?.take(EXPORT_MAX_ERROR_CHARS)
            return cleaned?.takeIf { it.isNotEmpty() }
        }
    }
}
