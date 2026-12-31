package com.kairos.agent.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.SttLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class SttResult(
    val text: String,
    val language: String,
    val engineId: String
)

sealed interface SttOutcome {
    data class Success(val result: SttResult) : SttOutcome
    data class Unavailable(val reason: String) : SttOutcome
    data class RateLimited(val retryAfterSec: Int) : SttOutcome
    data class Failed(val reason: String) : SttOutcome
}

data class SttEngineTestReport(
    val engineName: String,
    val passed: Boolean,
    val transcript: String,
    val detail: String,
    val elapsedMs: Long
)

interface SttEngine {
    val engineId: String
    val displayName: String
    suspend fun transcribe(wavBytes: ByteArray, settings: KairosSettings): SttOutcome
}

/**
 * Groq Whisper STT implementation (PRIMARY engine):
 * - Default model: whisper-large-v3
 * - Passes explicit language "en" or "ml" when selected in Settings; omits only in AUTO mode
 * - Passes spelling hint `prompt` with app names + user's custom words (guarded against prompt echoing)
 * - temperature = 0, response_format = verbose_json
 */
class GroqSttEngine(
    private val client: OkHttpClient,
    private val rateLimitManager: RateLimitManager,
    private val promptProvider: (KairosSettings) -> String = { s -> SttChain.buildWhisperPrompt(emptyList(), s.sttCustomWords) }
) : SttEngine {
    override val engineId: String = "groq_stt"
    override val displayName: String = "Groq"

    override suspend fun transcribe(wavBytes: ByteArray, settings: KairosSettings): SttOutcome =
        withContext(Dispatchers.IO) {
            if (rateLimitManager.isBlocked(engineId)) {
                val rem = rateLimitManager.remainingSeconds(engineId)
                DebugLog.warn("GroqSTT", "Blocked by cooldown (${rem}s remaining)")
                return@withContext SttOutcome.RateLimited(rem)
            }
            val apiKey = settings.groqApiKey.trim()
            val baseUrl = settings.effectiveGroqBaseUrl().trimEnd('/')
            val model = settings.effectiveGroqSttModel()
            if (apiKey.isEmpty()) {
                return@withContext SttOutcome.Unavailable("Groq API key not set in Settings")
            }
            if (model.isEmpty()) {
                return@withContext SttOutcome.Unavailable("Groq STT model not set in Settings (e.g. whisper-large-v3)")
            }

            val url = if (baseUrl.endsWith("/audio/transcriptions")) {
                baseUrl
            } else {
                "$baseUrl/audio/transcriptions"
            }

            val forcedLang: String? = when (settings.sttLanguage) {
                SttLanguage.EN -> "en"
                SttLanguage.ML -> "ml"
                SttLanguage.AUTO -> null
            }
            val spellingHint = promptProvider(settings).trim()
            val attempt = executeRequest(
                url = url,
                apiKey = apiKey,
                model = model,
                wavBytes = wavBytes,
                forceLanguage = forcedLang,
                spellingHint = spellingHint
            )
            if (attempt !is SttOutcome.Success) return@withContext attempt

            val cleanedText = attempt.result.text.trim()
            if (spellingHint.isNotBlank() && isEchoedPrompt(cleanedText, spellingHint)) {
                DebugLog.warn("GroqSTT", "Rejected echoed spelling prompt transcript: \"$cleanedText\"")
                return@withContext SttOutcome.Failed("Rejected prompt echo")
            }

            val lang = normalizeLang(attempt.result.language.ifBlank { forcedLang ?: "en" })
            val finalLang = if (lang in AgentConfig.ACCEPTED_LANGUAGES) {
                lang
            } else if (cleanedText.any { it.code in 0x0D00..0x0D7F }) {
                "ml"
            } else {
                forcedLang ?: "en"
            }
            if (forcedLang == null && lang !in AgentConfig.ACCEPTED_LANGUAGES) {
                DebugLog.warn("GroqSTT", "Auto mode detected non-EN/ML language '$lang' — checking fallback")
                return@withContext SttOutcome.Failed("Unsupported language '$lang'")
            }

            SttOutcome.Success(
                attempt.result.copy(
                    text = cleanedText,
                    language = finalLang,
                    engineId = "Groq ($model)"
                )
            )
        }

    private suspend fun executeRequest(
        url: String,
        apiKey: String,
        model: String,
        wavBytes: ByteArray,
        forceLanguage: String?,
        spellingHint: String
    ): SttOutcome {
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "utterance.wav",
                wavBytes.toRequestBody("audio/wav".toMediaType())
            )
            .addFormDataPart("model", model)
            .addFormDataPart("temperature", AgentConfig.WHISPER_TEMPERATURE.toString())
            .addFormDataPart("response_format", "verbose_json")
        if (!forceLanguage.isNullOrBlank()) {
            builder.addFormDataPart("language", forceLanguage)
        }
        if (spellingHint.isNotBlank()) {
            builder.addFormDataPart("prompt", spellingHint)
        }

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .post(builder.build())
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (response.code == 429) {
                    val header = response.header("Retry-After")
                    rateLimitManager.recordRateLimit(engineId, header)
                    return SttOutcome.RateLimited(rateLimitManager.remainingSeconds(engineId))
                }
                val raw = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    DebugLog.warn("GroqSTT", "HTTP ${response.code} model=$model body=${raw.take(220)}")
                    return SttOutcome.Failed("HTTP ${response.code}: ${raw.take(180)}")
                }
                val json = JSONObject(raw)
                val text = json.optString("text").trim()
                val detected = json.optString("language", forceLanguage ?: "en")
                if (text.isEmpty()) {
                    SttOutcome.Failed("Empty transcript")
                } else {
                    SttOutcome.Success(SttResult(text = text, language = detected, engineId = "Groq ($model)"))
                }
            }
        } catch (t: Throwable) {
            SttOutcome.Failed(t.message ?: "Network error")
        }
    }

    private fun isEchoedPrompt(transcript: String, prompt: String): Boolean {
        val t = transcript.trim().lowercase().trimEnd('.', ',')
        val p = prompt.trim().lowercase().trimEnd('.', ',')
        if (t.isEmpty() || p.isEmpty()) return false
        return t == p || (t.length >= 24 && p.contains(t))
    }

    private fun normalizeLang(raw: String): String {
        val lower = raw.trim().lowercase()
        return when {
            lower == "ml" || lower.startsWith("malayalam") -> "ml"
            lower == "en" || lower.startsWith("english") -> "en"
            else -> lower
        }
    }
}

/**
 * Android built-in SpeechRecognizer fallback (used when Groq Whisper fails or is rate-limited).
 * Never uses Vosk.
 */
class AndroidSpeechRecognizerEngine(
    private val context: Context?
) : SttEngine {
    override val engineId: String = "android_speech_recognizer"
    override val displayName: String = "Android SpeechRecognizer"

    override suspend fun transcribe(wavBytes: ByteArray, settings: KairosSettings): SttOutcome {
        val ctx = context ?: return SttOutcome.Unavailable("No Android context for SpeechRecognizer")
        val available = runCatching { SpeechRecognizer.isRecognitionAvailable(ctx) }.getOrDefault(false)
        if (!available) {
            return SttOutcome.Unavailable("Android SpeechRecognizer is not available on this device")
        }
        val langTag = when (settings.sttLanguage) {
            SttLanguage.EN -> "en-US"
            SttLanguage.ML -> "ml-IN"
            SttLanguage.AUTO -> null
        }
        return withTimeoutOrNull(8_000L) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<SttOutcome> { cont ->
                    var recognizer: SpeechRecognizer? = null
                    fun finish(out: SttOutcome) {
                        runCatching { recognizer?.destroy() }
                        recognizer = null
                        if (cont.isActive) cont.resume(out)
                    }
                    try {
                        recognizer = SpeechRecognizer.createSpeechRecognizer(ctx)
                        recognizer?.setRecognitionListener(object : RecognitionListener {
                            override fun onReadyForSpeech(params: Bundle?) = Unit
                            override fun onBeginningOfSpeech() = Unit
                            override fun onRmsChanged(rmsdB: Float) = Unit
                            override fun onBufferReceived(buffer: ByteArray?) = Unit
                            override fun onEndOfSpeech() = Unit
                            override fun onPartialResults(partialResults: Bundle?) = Unit
                            override fun onEvent(eventType: Int, params: Bundle?) = Unit

                            override fun onError(error: Int) {
                                finish(SttOutcome.Failed("SpeechRecognizer error code=$error"))
                            }

                            override fun onResults(results: Bundle?) {
                                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                                val best = list.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                                if (best.isEmpty()) {
                                    finish(SttOutcome.Failed("Empty SpeechRecognizer transcript"))
                                } else {
                                    val lang = if (best.any { it.code in 0x0D00..0x0D7F }) "ml" else "en"
                                    finish(SttOutcome.Success(SttResult(text = best, language = lang, engineId = displayName)))
                                }
                            }
                        })
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                            if (langTag != null) putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
                        }
                        recognizer?.startListening(intent)
                        cont.invokeOnCancellation {
                            Handler(Looper.getMainLooper()).post {
                                runCatching { recognizer?.cancel() }
                                runCatching { recognizer?.destroy() }
                            }
                        }
                    } catch (t: Throwable) {
                        finish(SttOutcome.Failed("SpeechRecognizer failed: ${t.message}"))
                    }
                }
            }
        } ?: SttOutcome.Failed("SpeechRecognizer timed out")
    }
}

/**
 * Gemini audio transcription engine (secondary cloud backup after Groq and Android SpeechRecognizer).
 */
class GeminiSttEngine(
    private val client: OkHttpClient,
    private val rateLimitManager: RateLimitManager
) : SttEngine {
    override val engineId: String = "gemini_stt"
    override val displayName: String = "Gemini"

    override suspend fun transcribe(wavBytes: ByteArray, settings: KairosSettings): SttOutcome =
        withContext(Dispatchers.IO) {
            if (rateLimitManager.isBlocked(engineId)) {
                return@withContext SttOutcome.RateLimited(rateLimitManager.remainingSeconds(engineId))
            }
            val apiKey = settings.geminiApiKey.trim()
            val primaryModel = settings.effectiveGeminiSttModel().ifBlank { settings.effectiveGeminiTextModel() }
            val baseUrl = settings.effectiveGeminiBaseUrl().trimEnd('/')
            if (apiKey.isEmpty()) {
                return@withContext SttOutcome.Unavailable("Gemini API key not set in Settings")
            }
            if (primaryModel.isEmpty()) {
                return@withContext SttOutcome.Unavailable("Gemini STT/Text model not set in Settings")
            }

            val candidates = listOf(primaryModel, "gemini-2.5-flash", "gemini-2.5-flash-lite").distinct()
            val audioB64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)

            val langInstruction = when (settings.sttLanguage) {
                SttLanguage.EN -> "Transcribe this audio strictly in English. Return only the spoken words."
                SttLanguage.ML -> "Transcribe this audio strictly in Malayalam. Return only the spoken words."
                SttLanguage.AUTO -> "Transcribe this audio strictly in English or Malayalam. Return only the spoken words."
            }

            val payload = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray()
                                .put(JSONObject().put("text", langInstruction))
                                .put(
                                    JSONObject().put(
                                        "inlineData",
                                        JSONObject()
                                            .put("mimeType", "audio/wav")
                                            .put("data", audioB64)
                                    )
                                )
                        )
                    )
                )
            }
            val bodyStr = payload.toString()
            var lastFailure: SttOutcome = SttOutcome.Failed("No Gemini STT model succeeded")

            for (model in candidates) {
                val url = "$baseUrl/models/$model:generateContent?key=$apiKey"
                val request = Request.Builder()
                    .url(url)
                    .post(bodyStr.toRequestBody("application/json".toMediaType()))
                    .build()
                try {
                    client.newCall(request).execute().use { response ->
                        if (response.code == 429) {
                            rateLimitManager.recordRateLimit(engineId, response.header("Retry-After"))
                            return@withContext SttOutcome.RateLimited(rateLimitManager.remainingSeconds(engineId))
                        }
                        val raw = response.body?.string().orEmpty()
                        if (response.code == 404) {
                            DebugLog.warn("GeminiSTT", "Model $model returned 404 — trying fallback")
                            lastFailure = SttOutcome.Failed("HTTP 404 (model=$model): ${raw.take(180)}")
                            return@use
                        }
                        if (!response.isSuccessful) {
                            return@withContext SttOutcome.Failed("HTTP ${response.code} (model=$model): $raw")
                        }
                        val text = extractCandidateText(raw)
                        if (text.isBlank()) {
                            return@withContext SttOutcome.Failed("Empty Gemini transcript (model=$model): ${raw.take(240)}")
                        } else {
                            val lang = if (text.any { it.code in 0x0D00..0x0D7F }) "ml" else "en"
                            return@withContext SttOutcome.Success(SttResult(text = text.trim(), language = lang, engineId = "Gemini ($model)"))
                        }
                    }
                } catch (t: Throwable) {
                    return@withContext SttOutcome.Failed("model=$model: ${t.message ?: "Network error"}")
                }
            }
            lastFailure
        }

    private fun extractCandidateText(raw: String): String = runCatching {
        val root = JSONObject(raw)
        val candidates = root.optJSONArray("candidates") ?: return ""
        val parts = candidates.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts") ?: return ""
        buildString {
            for (i in 0 until parts.length()) {
                append(parts.optJSONObject(i)?.optString("text").orEmpty())
            }
        }
    }.getOrDefault("")
}

/**
 * Legacy Vosk wrapper kept strictly for diagnostic tests and wake-word checks.
 * NEVER included in command transcription orderedEngines().
 */
class VoskSttEngine(
    private val voskManager: VoskManager
) : SttEngine {
    override val engineId: String = "vosk_stt"
    override val displayName: String = "Vosk"

    override suspend fun transcribe(wavBytes: ByteArray, settings: KairosSettings): SttOutcome {
        return voskManager.transcribeWav(wavBytes)
    }
}

/**
 * Command STT chain (NO Vosk for commands!):
 * - Main engine: Groq whisper-large-v3 (passes "en" or "ml" when set, omits only for Auto)
 * - Fallback 1: Android SpeechRecognizer
 * - Fallback 2: Gemini audio STT
 */
class SttChain(
    private val rateLimitManager: RateLimitManager,
    val voskManager: VoskManager,
    client: OkHttpClient = defaultVoiceHttpClient(),
    context: Context? = null,
    private val appNamesProvider: () -> List<String> = { emptyList() },
    overrideEnginesForTest: List<SttEngine>? = null
) {
    private val groqEngine = GroqSttEngine(
        client = client,
        rateLimitManager = rateLimitManager,
        promptProvider = { settings -> buildWhisperPrompt(appNamesProvider(), settings.sttCustomWords) }
    )
    private val androidSpeechEngine = AndroidSpeechRecognizerEngine(context)
    private val geminiEngine = GeminiSttEngine(client, rateLimitManager)
    private val voskEngine = VoskSttEngine(voskManager)

    private val commandEngines: List<SttEngine> = overrideEnginesForTest
        ?: listOf(groqEngine, androidSpeechEngine, geminiEngine)

    val engines: List<SttEngine> = listOf(groqEngine, androidSpeechEngine, geminiEngine, voskEngine)

    private val _lastEngineUsed = MutableStateFlow("")
    val lastEngineUsed: StateFlow<String> = _lastEngineUsed.asStateFlow()

    fun orderedCommandEngines(): List<SttEngine> = commandEngines

    fun chainLabel(settings: KairosSettings? = null): String {
        val last = _lastEngineUsed.value
        val base = if (settings == null || settings.sttLanguage == SttLanguage.AUTO) {
            "Groq(v3)→SpeechRec→Gem"
        } else {
            "Groq(v3:${settings.sttLanguage.code})→SpeechRec→Gem"
        }
        return if (last.isNotBlank()) last else base
    }

    suspend fun transcribe(
        wavBytes: ByteArray,
        settings: KairosSettings,
        onRateLimitFallback: (String) -> Unit = {}
    ): SttOutcome {
        var lastOutcome: SttOutcome = SttOutcome.Unavailable("No STT engines configured")
        var announcedRateLimit = false

        for (engine in commandEngines) {
            when (val outcome = engine.transcribe(wavBytes, settings)) {
                is SttOutcome.Success -> {
                    _lastEngineUsed.value = outcome.result.engineId
                    DebugLog.info(
                        "SttChain",
                        "[STT] engine=${outcome.result.engineId} lang=${outcome.result.language} bytes=${wavBytes.size} text=\"${outcome.result.text}\""
                    )
                    return outcome
                }
                is SttOutcome.RateLimited -> {
                    DebugLog.warn("SttChain", "[STT] ${engine.displayName} rate-limited (${outcome.retryAfterSec}s), trying next")
                    if (!announcedRateLimit) {
                        announcedRateLimit = true
                        onRateLimitFallback("${engine.displayName} is rate limited for ${outcome.retryAfterSec} seconds. Trying backup.")
                    }
                    lastOutcome = outcome
                }
                is SttOutcome.Unavailable -> {
                    DebugLog.info("SttChain", "[STT] ${engine.displayName} skipped: ${outcome.reason}")
                    lastOutcome = outcome
                }
                is SttOutcome.Failed -> {
                    DebugLog.warn("SttChain", "[STT] ${engine.displayName} failed: ${outcome.reason}")
                    lastOutcome = outcome
                }
            }
        }
        return lastOutcome
    }

    /**
     * Diagnostic runner for "Test STT engines": tests Groq, Android SpeechRecognizer, Gemini, and Vosk individually.
     */
    suspend fun testAllEngines(wavBytes: ByteArray, settings: KairosSettings): List<SttEngineTestReport> {
        val reports = mutableListOf<SttEngineTestReport>()
        for (engine in engines) {
            val langTag = if (engine is GroqSttEngine) {
                when (settings.sttLanguage) {
                    SttLanguage.EN -> " lang=en"
                    SttLanguage.ML -> " lang=ml"
                    SttLanguage.AUTO -> " lang=auto"
                }
            } else ""
            val t0 = System.currentTimeMillis()
            val out = engine.transcribe(wavBytes, settings)
            val elapsed = System.currentTimeMillis() - t0
            val report = when (out) {
                is SttOutcome.Success -> SttEngineTestReport(
                    engineName = engine.displayName,
                    passed = true,
                    transcript = out.result.text,
                    detail = "PASS (${out.result.engineId}, ${out.result.language}$langTag, ${elapsed}ms)",
                    elapsedMs = elapsed
                )
                is SttOutcome.Unavailable -> SttEngineTestReport(
                    engineName = engine.displayName,
                    passed = false,
                    transcript = "",
                    detail = "FAIL (Unavailable): ${out.reason}",
                    elapsedMs = elapsed
                )
                is SttOutcome.RateLimited -> SttEngineTestReport(
                    engineName = engine.displayName,
                    passed = false,
                    transcript = "",
                    detail = "FAIL (Rate limited ${out.retryAfterSec}s)",
                    elapsedMs = elapsed
                )
                is SttOutcome.Failed -> SttEngineTestReport(
                    engineName = engine.displayName,
                    passed = false,
                    transcript = "",
                    detail = "FAIL: ${out.reason}",
                    elapsedMs = elapsed
                )
            }
            DebugLog.info("SttTest", "${report.engineName}: ${report.detail} tx=\"${report.transcript}\"")
            reports.add(report)
        }
        return reports
    }

    companion object {
        private val defaultHintTerms = listOf(
            "Kairos", "WhatsApp", "Telegram", "Gmail", "Calendar",
            "YouTube", "Spotify", "Chrome", "Maps", "Settings", "SMS", "Malappuram"
        )

        /**
         * Builds a compact spelling hint prompt for Whisper combining app names and user custom words.
         */
        fun buildWhisperPrompt(appNames: List<String>, customWords: String): String {
            val custom = customWords.split(',', '\n', ';')
                .map { it.trim() }
                .filter { it.length >= 2 }
            val combined = (custom + defaultHintTerms + appNames.map { it.trim() }.filter { it.length in 2..24 })
                .distinctBy { it.lowercase() }
            if (combined.isEmpty()) return ""
            return combined.joinToString(", ").take(220)
        }
    }
}

fun defaultVoiceHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(AgentConfig.HTTP_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
    .readTimeout(AgentConfig.HTTP_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
    .writeTimeout(AgentConfig.HTTP_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
    .callTimeout(AgentConfig.HTTP_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
    .build()
