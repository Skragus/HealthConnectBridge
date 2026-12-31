package com.example.watchdogbridge.network

import com.example.watchdogbridge.data.hc2.SendResult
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

sealed class RemotePoll {
    data object None : RemotePoll()
    data class Found(val request: RemoteSyncRequest) : RemotePoll()
    data class Unauthorized(val status: Int) : RemotePoll()
    data object Retry : RemotePoll()
}

sealed class RemoteAck {
    data object Accepted : RemoteAck()
    data class Conflict(val detail: String) : RemoteAck()
    data class Permanent(val status: Int) : RemoteAck()
    data class Unauthorized(val status: Int) : RemoteAck()
    data object Retry : RemoteAck()
}

/**
 * hc/2 upload + remote-sync control client. No body/credential/token logging.
 * Every upload body is already canonical JSON text (persisted before send).
 */
class Hc2Api(
    baseUrl: String,
    private val apiKey: () -> String,
    private val device: () -> String,
) {
    private val root = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()
    private val media = "application/json; charset=utf-8".toMediaType()

    companion object {
        const val NEXT_PATH = "v2/bridge/sync-requests/next"

        /** Poll URL with the bridge's reported capability tokens (unknown tokens are ignored by Kernel). */
        fun nextRequestUrl(
            baseUrl: String,
            device: String,
            capabilities: String = RemoteSyncRequest.capabilityParam(),
        ): String {
            val root = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
            return root + NEXT_PATH + "?device=" + URLEncoder.encode(device, "UTF-8") +
                "&capabilities=" + URLEncoder.encode(capabilities, "UTF-8")
        }
    }

    private data class Reply(val status: Int, val text: String)

    private fun call(url: String, body: String?): Reply {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("X-API-Key", apiKey())
            .header("X-Source-ID", "watchdogbridge")
        if (body != null) {
            builder.post(body.toRequestBody(media))
        } else {
            builder.get()
        }
        client.newCall(builder.build()).execute().use { response ->
            return Reply(response.code, response.body?.string() ?: "")
        }
    }

    private fun detail(text: String): String = try {
        val parsed = JsonParser.parseString(text)
        if (parsed.isJsonObject) parsed.asJsonObject.get("detail")?.asString ?: "" else ""
    } catch (_: Exception) {
        ""
    }

    suspend fun sendUnit(canonicalBody: String): SendResult = withContext(Dispatchers.IO) {
        val reply = try {
            call(root + "v2/ingest/health-connect", canonicalBody)
        } catch (error: IOException) {
            return@withContext SendResult.Retryable(0, "network")
        }
        when (reply.status) {
            200 -> {
                try {
                    val obj = JsonParser.parseString(reply.text).asJsonObject
                    val receipt = obj.get("receipt")?.asString ?: return@withContext SendResult.Permanent(200, "missing_receipt")
                    val counts = mutableMapOf<String, Int>()
                    obj.get("counts")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (key, value) ->
                        if (value.isJsonPrimitive && value.asJsonPrimitive.isNumber) counts[key] = value.asInt
                    }
                    SendResult.Accepted(
                        receipt = receipt,
                        state = obj.get("state")?.asString ?: "",
                        digest = obj.get("digest")?.takeIf { it.isJsonPrimitive }?.asString,
                        counts = counts,
                        projection = obj.get("projection")?.takeIf { it.isJsonPrimitive }?.asString,
                    )
                } catch (error: Exception) {
                    SendResult.Permanent(200, "unreadable_response")
                }
            }
            409 -> SendResult.Conflict(detail(reply.text))
            401 -> SendResult.AuthFailure(reply.status, detail(reply.text))
            403 -> SendResult.Permanent(reply.status, detail(reply.text))
            400, 413, 422 -> SendResult.Permanent(reply.status, detail(reply.text))
            429 -> SendResult.Retryable(reply.status, "rate_limited")
            in 500..599 -> SendResult.Retryable(reply.status, "server_error")
            else -> SendResult.Permanent(reply.status, detail(reply.text))
        }
    }

    suspend fun nextRequest(): RemotePoll = withContext(Dispatchers.IO) {
        val url = nextRequestUrl(root, device())
        val reply = try {
            call(url, null)
        } catch (error: IOException) {
            return@withContext RemotePoll.Retry
        }
        when (reply.status) {
            200 -> try {
                val request = RemoteSyncRequest.parsePoll(reply.text)
                    ?: return@withContext RemotePoll.None
                RemotePoll.Found(request)
            } catch (error: Exception) {
                RemotePoll.Retry
            }
            401, 403 -> RemotePoll.Unauthorized(reply.status)
            else -> RemotePoll.Retry
        }
    }

    suspend fun reportResult(requestId: String, canonicalBody: String): RemoteAck = withContext(Dispatchers.IO) {
        val url = root + "v2/bridge/sync-requests/" + URLEncoder.encode(requestId, "UTF-8") + "/result"
        val reply = try {
            call(url, canonicalBody)
        } catch (error: IOException) {
            return@withContext RemoteAck.Retry
        }
        when (reply.status) {
            200 -> RemoteAck.Accepted
            409 -> RemoteAck.Conflict(detail(reply.text))
            401, 403 -> RemoteAck.Unauthorized(reply.status)
            400, 413, 422 -> RemoteAck.Permanent(reply.status)
            in 500..599 -> RemoteAck.Retry
            429 -> RemoteAck.Retry
            else -> RemoteAck.Permanent(reply.status)
        }
    }
}
