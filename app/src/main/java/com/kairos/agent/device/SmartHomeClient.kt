package com.kairos.agent.device

import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.voice.defaultVoiceHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Generic HTTP webhook / Home Assistant client configured strictly from Settings.
 * Nothing is hardcoded.
 */
class SmartHomeClient(
    private val client: OkHttpClient = defaultVoiceHttpClient()
) {
    suspend fun trigger(command: String, settings: KairosSettings): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val url = settings.webhookUrl.trim()
            if (url.isEmpty()) {
                return@withContext false to "Configure Smart Home Webhook URL in Settings first."
            }
            if (!url.startsWith("https://") && !url.startsWith("http://")) {
                return@withContext false to "Webhook URL must start with http:// or https://"
            }

            val payload = JSONObject()
                .put("source", "kairos_agent")
                .put("command", command)
                .put("timestamp", System.currentTimeMillis())

            val builder = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))

            val token = settings.webhookToken.trim()
            if (token.isNotEmpty()) {
                builder.header("Authorization", "Bearer $token")
            }

            try {
                client.newCall(builder.build()).execute().use { resp ->
                    val ok = resp.isSuccessful
                    val msg = if (ok) "Webhook triggered: $command (HTTP ${resp.code})"
                    else "Webhook failed: HTTP ${resp.code}"
                    DebugLog.info("SmartHome", msg)
                    ok to msg
                }
            } catch (t: Throwable) {
                val msg = "Webhook error: ${t.message}"
                DebugLog.warn("SmartHome", msg)
                false to msg
            }
        }
}
