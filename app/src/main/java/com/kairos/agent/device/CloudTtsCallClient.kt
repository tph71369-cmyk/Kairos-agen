package com.kairos.agent.device

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit

data class CloudSpeakRequest(
    val to: String,
    val targetName: String,
    val message: String,
    val provider: String,
    val from: String = ""
)

data class CloudCallResult(
    val ok: Boolean,
    val callId: String = "",
    val status: String = "",
    val error: String = "",
    val httpCode: Int = 0
)

/**
 * HTTPS-only relay client for silent Cloud TTS outbound calls (Twilio / Vobiz / Custom).
 * No provider secrets live in the APK; the user configures a self-hosted HTTPS relay URL
 * and an optional Keystore-encrypted Bearer auth token.
 */
class CloudTtsCallClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10L, TimeUnit.SECONDS)
        .readTimeout(15L, TimeUnit.SECONDS)
        .writeTimeout(10L, TimeUnit.SECONDS)
        .build()
) {
    suspend fun placeSpeakCall(
        baseUrl: String,
        authToken: String,
        payload: CloudSpeakRequest
    ): CloudCallResult = withContext(Dispatchers.IO) {
        val normalizedBase = validateHttpsBaseUrl(baseUrl)
            ?: return@withContext CloudCallResult(
                ok = false,
                status = "failed",
                error = "Cloud TTS URL must start with https://"
            )
        if (payload.to.isBlank()) {
            return@withContext CloudCallResult(
                ok = false,
                status = "failed",
                error = "Missing destination phone number"
            )
        }
        if (payload.message.isBlank()) {
            return@withContext CloudCallResult(
                ok = false,
                status = "failed",
                error = "Missing message to speak"
            )
        }

        val url = "$normalizedBase/calls/speak"
        val jsonBody = buildSpeakPayloadJson(payload)
        val reqBuilder = Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
        if (authToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${authToken.trim()}")
        }

        runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                parseSpeakResponseJson(resp.code, rawBody)
            }
        }.getOrElse { err ->
            CloudCallResult(
                ok = false,
                status = "failed",
                error = err.message?.take(140).orEmpty().ifBlank { "Network error" }
            )
        }
    }

    suspend fun testEndpoint(
        baseUrl: String,
        authToken: String
    ): CloudCallResult = withContext(Dispatchers.IO) {
        val normalizedBase = validateHttpsBaseUrl(baseUrl)
            ?: return@withContext CloudCallResult(
                ok = false,
                status = "failed",
                error = "Cloud TTS URL must start with https://"
            )
        val reqBuilder = Request.Builder()
            .url("$normalizedBase/health")
            .get()
            .header("Accept", "application/json")
        if (authToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${authToken.trim()}")
        }

        runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                parseHealthResponseJson(resp.code, rawBody)
            }
        }.getOrElse { err ->
            CloudCallResult(
                ok = false,
                status = "failed",
                error = err.message?.take(140).orEmpty().ifBlank { "Network error" }
            )
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun validateHttpsBaseUrl(rawUrl: String): String? {
            val trimmed = rawUrl.trim().trimEnd('/')
            if (trimmed.isBlank()) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            if (uri.host.isNullOrBlank()) return null
            return trimmed
        }

        fun buildSpeakPayloadJson(request: CloudSpeakRequest): String {
            val obj = JSONObject()
                .put("to", request.to.trim())
                .put("target_name", request.targetName.trim())
                .put("message", request.message.trim())
                .put("provider", request.provider.trim().ifBlank { "twilio" })
                .put("from", request.from.trim())
            return obj.toString()
        }

        /** Safely reads a JSON string without turning JSON `null` into the literal text `"null"`. */
        private fun optCleanString(obj: JSONObject?, key: String): String {
            if (obj == null || !obj.has(key) || obj.isNull(key)) return ""
            return obj.optString(key, "")
                .trim()
                .takeUnless { it.equals("null", ignoreCase = true) }
                .orEmpty()
        }

        fun parseSpeakResponseJson(httpCode: Int, rawBody: String): CloudCallResult {
            val parsed = runCatching {
                val trimmed = rawBody.trim()
                if (trimmed.startsWith("{")) JSONObject(trimmed) else null
            }.getOrNull()

            val callId = optCleanString(parsed, "call_id")
            val status = optCleanString(parsed, "status")
            val error = optCleanString(parsed, "error")

            val isHttpOk = httpCode in 200..299
            val isSuccess = isHttpOk && (callId.isNotBlank() || error.isBlank())

            return if (isSuccess) {
                CloudCallResult(
                    ok = true,
                    callId = callId,
                    status = status.ifBlank { "queued" },
                    error = "",
                    httpCode = httpCode
                )
            } else {
                val safeError = error.ifBlank {
                    when {
                        httpCode == 401 || httpCode == 403 -> "Unauthorized (check auth token)"
                        httpCode == 404 -> "Endpoint /calls/speak not found"
                        httpCode >= 500 -> "Relay server error ($httpCode)"
                        httpCode > 0 -> "HTTP $httpCode"
                        else -> "Unknown cloud relay error"
                    }
                }
                CloudCallResult(
                    ok = false,
                    callId = callId,
                    status = status.ifBlank { "failed" },
                    error = safeError.take(160),
                    httpCode = httpCode
                )
            }
        }

        fun parseHealthResponseJson(httpCode: Int, rawBody: String): CloudCallResult {
            val parsed = runCatching {
                val trimmed = rawBody.trim()
                if (trimmed.startsWith("{")) JSONObject(trimmed) else null
            }.getOrNull()
            return if (httpCode in 200..299) {
                val provider = optCleanString(parsed, "provider")
                val status = optCleanString(parsed, "status").ifBlank { "ok" }
                CloudCallResult(
                    ok = true,
                    status = if (provider.isNotBlank()) "$status ($provider)" else status,
                    error = "",
                    httpCode = httpCode
                )
            } else {
                val err = optCleanString(parsed, "error").ifBlank { "HTTP $httpCode" }
                CloudCallResult(
                    ok = false,
                    status = "failed",
                    error = err.take(160),
                    httpCode = httpCode
                )
            }
        }
    }
}
