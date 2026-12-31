package com.kairos.agent.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.memory.KairosWikiStore
import com.kairos.agent.skills.StudyIntelligenceEngine
import com.kairos.agent.tasks.StudyFlashcard
import com.kairos.agent.voice.defaultVoiceHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.UUID
import kotlin.math.max

data class VisualAnalysisRecord(
    val id: String = UUID.randomUUID().toString(),
    val question: String,
    val answer: String,
    val providerName: String,
    val modelUsed: String,
    val imageMeta: String = "",
    val subject: String = "General",
    val savedToMistakes: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis()
)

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
    const val PREFS_NAME = "kairos_visual_qa_history"
    private const val KEY_HISTORY = "history_v1"
    private const val MAX_HISTORY = 25
    private val JSON_MEDIA = "application/json".toMediaType()

    private val _history = MutableStateFlow<List<VisualAnalysisRecord>>(emptyList())
    val history: StateFlow<List<VisualAnalysisRecord>> = _history.asStateFlow()

    @Volatile
    private var historyLoaded = false

    val SUBJECT_OPTIONS = listOf("Mathematics", "Physics", "Chemistry", "Biology", "CS", "General")

    fun loadHistory(context: Context): List<VisualAnalysisRecord> {
        if (historyLoaded) return _history.value
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_HISTORY, null)
        _history.value = raw?.let { parseHistory(it) }.orEmpty()
        historyLoaded = true
        return _history.value
    }

    fun invalidateCache() {
        historyLoaded = false
        _history.value = emptyList()
    }

    fun detectSuggestedSubject(question: String, answer: String): String {
        val text = "$question $answer".lowercase(Locale.US)
        return when {
            listOf("integral", "derivative", "matrix", "equation", "quadratic", "trigon", "theorem", "calculus", "algebra", "math").any { it in text } -> "Mathematics"
            listOf("force", "velocity", "acceleration", "circuit", "voltage", "quantum", "thermodynam", "carnot", "optics", "physics", "joule", "newton").any { it in text } -> "Physics"
            listOf("molecule", "reaction", "enthalpy", "molar", "acid", "alkane", "orbital", "chem", "compound", "equilibrium").any { it in text } -> "Chemistry"
            listOf("cell", "dna", "mitosis", "enzyme", "protein", "biology", "organ", "photosynth").any { it in text } -> "Biology"
            listOf("kotlin", "java", "python", "exception", "nullpointer", "algorithm", "stack trace", "compile", "compose", "gradle", "api").any { it in text } -> "CS"
            else -> "General"
        }
    }

    fun recordAnalysis(
        context: Context,
        question: String,
        answer: VisualQaResult.Answer,
        imageMeta: String
    ): VisualAnalysisRecord {
        loadHistory(context)
        val cleanQ = question.trim().ifBlank { "Describe this image" }.take(240)
        val record = VisualAnalysisRecord(
            question = cleanQ,
            answer = answer.text.trim().take(1600),
            providerName = answer.providerName,
            modelUsed = answer.modelUsed,
            imageMeta = imageMeta.take(80),
            subject = detectSuggestedSubject(cleanQ, answer.text)
        )
        _history.value = (listOf(record) + _history.value).take(MAX_HISTORY)
        persistHistory(context)
        return record
    }

    fun markSavedToMistakes(context: Context, recordId: String, subject: String) {
        loadHistory(context)
        _history.value = _history.value.map {
            if (it.id == recordId) it.copy(savedToMistakes = true, subject = subject) else it
        }
        persistHistory(context)
    }

    fun deleteHistoryItem(context: Context, recordId: String) {
        loadHistory(context)
        _history.value = _history.value.filterNot { it.id == recordId }
        persistHistory(context)
    }

    fun saveAnalysisToWiki(context: Context, record: VisualAnalysisRecord): String {
        val slug = KairosWikiStore.sanitizeSlug("visual_${record.subject}_${record.question.take(36)}")
        val md = buildString {
            appendLine("# Visual Note: ${record.question}")
            appendLine()
            appendLine("Subject: ${record.subject} · Provider: ${record.providerName} (${record.modelUsed})")
            if (record.imageMeta.isNotBlank()) appendLine("Image: ${record.imageMeta}")
            appendLine()
            appendLine("## Analysis")
            appendLine(record.answer)
        }.trim()
        KairosWikiStore.getInstance(context).saveWikiPage(
            slug = slug,
            title = "Visual: ${record.question.take(56)}",
            keywords = "${record.subject} visual ${record.question}",
            markdown = md
        )
        return "$slug.md"
    }

    fun saveQuestionToMistakes(
        context: Context,
        topic: String,
        question: String,
        explanation: String,
        recordId: String? = null
    ): StudyFlashcard? {
        val cleanTopic = topic.trim().ifBlank { "General" }.take(40)
        val cleanQuestion = question.trim().ifBlank { "Visual study question" }.take(320)
        val cleanExplanation = explanation.trim().take(500)
        val card = StudyIntelligenceEngine.logMistakeToFlashcard(
            context = context,
            topic = cleanTopic,
            mistake = cleanQuestion,
            correctRule = cleanExplanation
        )
        if (card != null && recordId != null) {
            markSavedToMistakes(context, recordId, cleanTopic)
        }
        return card
    }

    fun hasPersistedHistory(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).contains(KEY_HISTORY)

    fun exportJson(context: Context): JSONObject {
        loadHistory(context)
        val arr = JSONArray().apply {
            _history.value.take(MAX_HISTORY).forEach { r ->
                put(
                    JSONObject()
                        .put("id", r.id)
                        .put("question", r.question)
                        .put("answer", r.answer)
                        .put("providerName", r.providerName)
                        .put("modelUsed", r.modelUsed)
                        .put("imageMeta", r.imageMeta)
                        .put("subject", r.subject)
                        .put("savedToMistakes", r.savedToMistakes)
                        .put("createdAtMs", r.createdAtMs)
                )
            }
        }
        return JSONObject().put("history", arr)
    }

    fun importJson(context: Context, obj: JSONObject) {
        val arr = obj.optJSONArray("history")
        _history.value = arr?.let { decodeHistory(it) }.orEmpty().take(MAX_HISTORY)
        historyLoaded = true
        persistHistory(context)
    }

    private fun persistHistory(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HISTORY, exportJson(context).optJSONArray("history")?.toString() ?: "[]")
            .apply()
    }

    private fun parseHistory(raw: String): List<VisualAnalysisRecord>? =
        runCatching { decodeHistory(JSONArray(raw)) }.getOrNull()

    private fun decodeHistory(arr: JSONArray): List<VisualAnalysisRecord> = buildList {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val answer = o.optString("answer").trim()
            if (answer.isBlank()) continue
            add(
                VisualAnalysisRecord(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    question = o.optString("question", "Visual query"),
                    answer = answer,
                    providerName = o.optString("providerName", "Vision"),
                    modelUsed = o.optString("modelUsed"),
                    imageMeta = o.optString("imageMeta"),
                    subject = o.optString("subject", "General"),
                    savedToMistakes = o.optBoolean("savedToMistakes", false),
                    createdAtMs = o.optLong("createdAtMs", 0L)
                )
            )
        }
    }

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
