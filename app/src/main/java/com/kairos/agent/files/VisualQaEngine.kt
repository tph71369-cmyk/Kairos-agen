package com.kairos.agent.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.voice.defaultVoiceHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.max

sealed interface VisualQaResult {
    data class Answer(
        val text: String,
        val providerName: String,
        val modelUsed: String
    ) : VisualQaResult

    data class NeedsConfiguration(val message: String) : VisualQaResult
    data class Failed(val message: String) : VisualQaResult
}

/**
 * Visual Q&A helper reusing the app's existing Gemini and Groq vision settings & keys.
 *
 * Strictly honors `settings.localOnlyMode` (never sends image bytes off-device when ON)
 * and NEVER fabricates mock AI responses when keys are missing or providers fail.
 */
object VisualQaEngine {
    private val JSON_MEDIA = "application/json".toMediaType()

    fun decodeAndDownscaleJpeg(
        context: Context,
        uri: Uri,
        maxDimension: Int = 1024,
        quality: Int = 82
    ): ByteArray? = runCatching {
        val resolver = context.applicationContext.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val maxSide = max(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        var sample = 1
        while (maxSide / sample > maxDimension * 2) sample *= 2

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
            ?: return@runCatching null
        try {
            encodeBitmapToJpeg(bitmap, maxDimension = maxDimension, quality = quality)
        } finally {
            bitmap.recycle()
        }
    }.getOrNull()

    fun encodeBitmapToJpeg(
        bitmap: Bitmap,
        maxDimension: Int = 1024,
        quality: Int = 82
    ): ByteArray {
        val w = bitmap.width.coerceAtLeast(1)
        val h = bitmap.height.coerceAtLeast(1)
        val maxSide = max(w, h)
        val scaled = if (maxSide > maxDimension) {
            val ratio = maxDimension.toFloat() / maxSide.toFloat()
            Bitmap.createScaledBitmap(
                bitmap,
                (w * ratio).toInt().coerceAtLeast(1),
                (h * ratio).toInt().coerceAtLeast(1),
                true
            )
        } else {
            bitmap
        }
        return try {
            ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 95), out)
                out.toByteArray()
            }
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }
    }

    fun buildLocalImageInfo(jpegBytes: ByteArray): String {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
        val kb = (jpegBytes.size / 1024).coerceAtLeast(1)
        return if (opts.outWidth > 0 && opts.outHeight > 0) {
            "${opts.outWidth}×${opts.outHeight} · ${kb} KB"
        } else {
            "${kb} KB JPEG"
        }
    }

    fun buildGeminiRequestJson(question: String, jpegBytes: ByteArray): JSONObject {
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val prompt = question.trim().ifBlank { "Describe this image clearly and concisely." }
        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", b64)
                )
            )
        return JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put("generationConfig", JSONObject().put("temperature", 0.2))
    }

    fun buildGroqRequestJson(model: String, question: String, jpegBytes: ByteArray): JSONObject {
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val prompt = question.trim().ifBlank { "Describe this image clearly and concisely." }
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt))
            .put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64"))
            )
        return JSONObject()
            .put("model", model)
            .put(
                "messages",
                JSONArray().put(JSONObject().put("role", "user").put("content", content))
            )
            .put("temperature", 0.2)
    }

    fun parseGeminiAnswer(body: String): String? = runCatching {
        val root = JSONObject(body)
        val candidates = root.optJSONArray("candidates") ?: return@runCatching null
        val first = candidates.optJSONObject(0) ?: return@runCatching null
        val parts = first.optJSONObject("content")?.optJSONArray("parts") ?: return@runCatching null
        buildString {
            for (i in 0 until parts.length()) {
                val txt = parts.optJSONObject(i)?.optString("text").orEmpty()
                if (txt.isNotBlank()) append(txt)
            }
        }.trim().takeIf { it.isNotBlank() }
    }.getOrNull()

    fun parseOpenAiAnswer(body: String): String? = runCatching {
        val root = JSONObject(body)
        val choices = root.optJSONArray("choices") ?: return@runCatching null
        val first = choices.optJSONObject(0) ?: return@runCatching null
        first.optJSONObject("message")?.optString("content")?.trim()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    suspend fun analyzeImage(
        jpegBytes: ByteArray,
        question: String,
        settings: KairosSettings,
        client: OkHttpClient = defaultVoiceHttpClient()
    ): VisualQaResult = withContext(Dispatchers.IO) {
        if (jpegBytes.isEmpty()) {
            return@withContext VisualQaResult.Failed("No image data available to analyze.")
        }
        if (settings.localOnlyMode) {
            return@withContext VisualQaResult.NeedsConfiguration(
                "Local-only mode is ON — turn it off in Settings to analyze images with Gemini or Groq Vision."
            )
        }

        // 1. Existing Gemini Vision config
        if (settings.geminiEnabled && settings.geminiApiKey.isNotBlank()) {
            val model = settings.geminiVisionModel.trim()
                .ifBlank { settings.effectiveGeminiVisionModel() }
                .ifBlank { settings.effectiveGeminiPlannerModel() }
            val baseUrl = settings.effectiveGeminiBaseUrl().trimEnd('/')
            val url = "$baseUrl/models/$model:generateContent?key=${settings.geminiApiKey.trim()}"
            val payload = buildGeminiRequestJson(question, jpegBytes)
            val result = executeJsonPost(client, url, payload, bearerKey = null)
            if (result.isSuccess) {
                val text = parseGeminiAnswer(result.getOrDefault(""))
                if (!text.isNullOrBlank()) {
                    return@withContext VisualQaResult.Answer(
                        text = text,
                        providerName = "Gemini",
                        modelUsed = model
                    )
                }
            }
            val geminiErr = result.exceptionOrNull()?.message.orEmpty()
            // Fall through to Groq if configured; otherwise report Gemini error cleanly.
            if (!(settings.groqEnabled && settings.groqApiKey.isNotBlank() && settings.groqVisionModel.isNotBlank())) {
                return@withContext VisualQaResult.Failed(
                    geminiErr.ifBlank { "Gemini Vision returned an empty response." }
                )
            }
        }

        // 2. Existing Groq Vision fallback
        if (settings.groqEnabled && settings.groqApiKey.isNotBlank() && settings.groqVisionModel.isNotBlank()) {
            val model = settings.groqVisionModel.trim()
            val baseUrl = settings.effectiveGroqBaseUrl().trimEnd('/')
            val url = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
            val payload = buildGroqRequestJson(model, question, jpegBytes)
            val result = executeJsonPost(client, url, payload, bearerKey = settings.groqApiKey.trim())
            if (result.isSuccess) {
                val text = parseOpenAiAnswer(result.getOrDefault(""))
                if (!text.isNullOrBlank()) {
                    return@withContext VisualQaResult.Answer(
                        text = text,
                        providerName = "Groq",
                        modelUsed = model
                    )
                }
            }
            return@withContext VisualQaResult.Failed(
                result.exceptionOrNull()?.message ?: "Groq Vision returned an empty response."
            )
        }

        VisualQaResult.NeedsConfiguration(
            "Configure a Gemini or Groq API key in Settings to run Visual Q&A. Image metadata stays available offline."
        )
    }

    private fun executeJsonPost(
        client: OkHttpClient,
        url: String,
        payload: JSONObject,
        bearerKey: String?
    ): Result<String> = runCatching {
        val builder = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
        if (!bearerKey.isNullOrBlank()) {
            builder.addHeader("Authorization", "Bearer $bearerKey")
        }
        client.newCall(builder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}: ${body.take(180)}")
            }
            body
        }
    }
}
