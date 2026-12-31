package com.kairos.agent.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

interface TtsEngine {
    val engineId: String
    val displayName: String
    suspend fun speak(text: String, language: String, settings: KairosSettings): Boolean
    fun stop(reason: String = "user_stop")
    fun release() {}
}

private fun callerFrame(skipFrames: Int = 2): String {
    val st = Throwable().stackTrace
    val frame = st.firstOrNull { f ->
        !f.className.endsWith("TtsChainKt") &&
            !f.methodName.startsWith("callerFrame") &&
            st.indexOf(f) >= skipFrames
    }
    return frame?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } ?: "unknown"
}

/**
 * Gemini TTS engine using a single AudioTrack.
 * - Sends responseModalities: ["AUDIO"], speechConfig voice ("Kore"), role: "user",
 *   and explicit read-aloud instruction wrapper.
 * - On HTTP 400, logs full response body and retries ONCE with a stricter wrapper,
 *   then immediately returns false to fall through to Android TTS.
 */
class GeminiTtsEngine(
    private val client: OkHttpClient,
    private val rateLimitManager: RateLimitManager,
    private val focusCoordinator: AudioFocusCoordinator
) : TtsEngine {
    override val engineId: String = "gemini_tts"
    override val displayName: String = "Gemini"

    private val cancelled = AtomicBoolean(false)
    @Volatile private var cancelReason: String = "unknown"
    @Volatile private var activeTrack: AudioTrack? = null

    private val _activeModel = MutableStateFlow(AgentConfig.DEFAULT_GEMINI_TTS_MODEL)
    val activeModel: StateFlow<String> = _activeModel.asStateFlow()

    private val _lastError = MutableStateFlow("")
    val lastError: StateFlow<String> = _lastError.asStateFlow()

    /** Per-model capability flag recorded when a model rejects developer/system instructions. */
    private val noDeveloperInstructionModels = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 10-minute failure cache keyed by model name to avoid wasting HTTP calls on broken models. */
    private val modelFailureUntilMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Volatile private var lastHttpStatus: Int = 0
    @Volatile private var lastHttpBody: String = ""

    fun isModelCoolingDown(model: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val until = modelFailureUntilMs[model] ?: return false
        if (nowMs >= until) {
            modelFailureUntilMs.remove(model)
            return false
        }
        return true
    }

    fun hasNoDeveloperInstructionFlag(model: String): Boolean =
        model in noDeveloperInstructionModels

    fun clearFailureCache() {
        modelFailureUntilMs.clear()
        _lastError.value = ""
    }

    private fun recordModelFailure(model: String, code: Int, body: String) {
        val isDevInstructionErr = code == 400 &&
            (body.contains("developer instruction", ignoreCase = true) ||
                body.contains("system instruction", ignoreCase = true) ||
                body.contains("systemInstruction", ignoreCase = true) ||
                body.contains("system_instruction", ignoreCase = true))
        if (isDevInstructionErr) {
            noDeveloperInstructionModels.add(model)
            DebugLog.warn("GeminiTTS", "Flagged model=$model with noDeveloperInstruction=true")
        }
        if (isDevInstructionErr || code == 400 || code == 404) {
            modelFailureUntilMs[model] = System.currentTimeMillis() + FAILURE_CACHE_MS
            val shortBody = body.replace("\n", " ").take(160)
            _lastError.value = "HTTP $code on $model (skipped 10m): $shortBody"
            DebugLog.warn("GeminiTTS", "Cached failure for $model for 10m (HTTP $code)")
        } else {
            _lastError.value = "HTTP $code on $model"
        }
    }

    override suspend fun speak(text: String, language: String, settings: KairosSettings): Boolean =
        withContext(Dispatchers.IO) {
            cancelled.set(false)
            cancelReason = "unknown"
            if (rateLimitManager.isBlocked(engineId)) {
                DebugLog.info("GeminiTTS", "Skipped (rate-limited ${rateLimitManager.remainingSeconds(engineId)}s)")
                return@withContext false
            }
            val apiKey = settings.geminiApiKey.trim()
            val primaryModel = settings.effectiveGeminiTtsModel()
            val baseUrl = settings.effectiveGeminiBaseUrl().trimEnd('/')
            if (apiKey.isEmpty() || primaryModel.isEmpty() || baseUrl.isEmpty()) {
                return@withContext false
            }
            _activeModel.value = primaryModel

            if (SpeechCoordinator.containsLeakedPrompt(text)) {
                DebugLog.warn("GeminiTTS", "Blocked leaked prompt string from TTS playback")
                return@withContext false
            }

            val voice = AgentConfig.DEFAULT_GEMINI_TTS_VOICE
            val candidates = listOf(
                primaryModel,
                "gemini-3.8-flash-tts",
                "gemini-3.8-flash-lite-tts",
                "gemini-2.5-flash-preview-tts"
            ).distinct()
            val styledPrompt = "Say in a calm voice: $text"

            var pcmBytes: PcmAudio? = null
            for (model in candidates) {
                if (cancelled.get()) break
                if (isModelCoolingDown(model)) {
                    val remSec = ((modelFailureUntilMs[model] ?: 0L) - System.currentTimeMillis()).coerceAtLeast(0L) / 1000L
                    DebugLog.info("GeminiTTS", "Skipping $model (failure cache active ${remSec}s left)")
                    continue
                }
                val url = "$baseUrl/models/$model:generateContent?key=$apiKey"
                // Never send any systemInstruction / system_instruction / developer instruction field.
                pcmBytes = requestAudioPcm(url, model, voice, styledPrompt, attempt = 1)
                if (pcmBytes != null) {
                    _activeModel.value = model
                    _lastError.value = ""
                    break
                }
                if (lastHttpStatus == 400 || lastHttpStatus == 404) {
                    recordModelFailure(model, lastHttpStatus, lastHttpBody)
                    continue
                }
                break
            }
            if (pcmBytes == null || cancelled.get()) return@withContext false
            playPcm24kMono(pcmBytes)
        }

    suspend fun synthesizeToWavFile(
        text: String,
        settings: KairosSettings,
        outFile: java.io.File,
        isCancelled: () -> Boolean = { false }
    ): Boolean = withContext(Dispatchers.IO) {
        cancelled.set(false)
        if (text.isBlank() || SpeechCoordinator.containsLeakedPrompt(text)) {
            DebugLog.warn("GeminiTTS", "synthesizeToWavFile rejected blank or leaked-prompt text")
            return@withContext false
        }
        if (isCancelled() || rateLimitManager.isBlocked(engineId)) return@withContext false
        val apiKey = settings.geminiApiKey.trim()
        val primaryModel = settings.effectiveGeminiTtsModel()
        val baseUrl = settings.effectiveGeminiBaseUrl().trimEnd('/')
        if (apiKey.isEmpty() || primaryModel.isEmpty() || baseUrl.isEmpty()) return@withContext false
        _activeModel.value = primaryModel
        val voice = AgentConfig.DEFAULT_GEMINI_TTS_VOICE
        val candidates = listOf(
            primaryModel,
            "gemini-3.8-flash-tts",
            "gemini-3.8-flash-lite-tts",
            "gemini-2.5-flash-preview-tts"
        ).distinct()
        var pcm: PcmAudio? = null
        for (model in candidates) {
            if (cancelled.get() || isCancelled()) return@withContext false
            if (isModelCoolingDown(model)) {
                val remSec = ((modelFailureUntilMs[model] ?: 0L) - System.currentTimeMillis()).coerceAtLeast(0L) / 1000L
                DebugLog.info("GeminiTTS", "synthesizeToWavFile skipping $model (failure cache ${remSec}s left)")
                continue
            }
            val url = "$baseUrl/models/$model:generateContent?key=$apiKey"
            // Pure plain text with zero system/developer instruction fields.
            pcm = requestAudioPcm(url, model, voice, text, attempt = 1)
            if (pcm != null) {
                _activeModel.value = model
                _lastError.value = ""
                break
            }
            if (lastHttpStatus == 400 || lastHttpStatus == 404) {
                recordModelFailure(model, lastHttpStatus, lastHttpBody)
                continue
            }
            break
        }
        if (cancelled.get() || isCancelled()) return@withContext false
        val audio = pcm ?: return@withContext false
        runCatching {
            outFile.parentFile?.mkdirs()
            val wav = wrapPcm16MonoAsWav(audio.bytes, audio.sampleRateHz.coerceIn(8_000, 48_000))
            outFile.writeBytes(wav)
            outFile.exists() && outFile.length() > 44L
        }.getOrElse {
            DebugLog.warn("GeminiTTS", "synthesizeToWavFile failed: ${it.message}")
            false
        }
    }

    private fun wrapPcm16MonoAsWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val totalDataLen = pcm.size + 36
        val byteRate = sampleRate * 2
        val header = ByteArray(44)
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte(); header[5] = ((totalDataLen shr 8) and 0xff).toByte()
        header[6] = ((totalDataLen shr 16) and 0xff).toByte(); header[7] = ((totalDataLen shr 24) and 0xff).toByte()
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0 // Subchunk1Size (PCM)
        header[20] = 1; header[21] = 0 // AudioFormat (PCM)
        header[22] = 1; header[23] = 0 // NumChannels (Mono)
        header[24] = (sampleRate and 0xff).toByte(); header[25] = ((sampleRate shr 8) and 0xff).toByte()
        header[26] = ((sampleRate shr 16) and 0xff).toByte(); header[27] = ((sampleRate shr 24) and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte(); header[29] = ((byteRate shr 8) and 0xff).toByte()
        header[30] = ((byteRate shr 16) and 0xff).toByte(); header[31] = ((byteRate shr 24) and 0xff).toByte()
        header[32] = 2; header[33] = 0 // BlockAlign
        header[34] = 16; header[35] = 0 // BitsPerSample
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        header[40] = (pcm.size and 0xff).toByte(); header[41] = ((pcm.size shr 8) and 0xff).toByte()
        header[42] = ((pcm.size shr 16) and 0xff).toByte(); header[43] = ((pcm.size shr 24) and 0xff).toByte()
        return header + pcm
    }

    private suspend fun requestAudioPcm(
        url: String,
        model: String,
        voiceName: String,
        promptText: String,
        attempt: Int
    ): PcmAudio? {
        lastHttpStatus = 0
        lastHttpBody = ""
        val payload = buildTtsRequestJson(voiceName, promptText)

        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                lastHttpStatus = response.code
                val bodyStr = response.body?.string().orEmpty()
                lastHttpBody = bodyStr
                if (response.code == 429) {
                    rateLimitManager.recordRateLimit(engineId, response.header("Retry-After"))
                    _lastError.value = "Rate-limited (429) on $model"
                    return null
                }
                if (!response.isSuccessful) {
                    DebugLog.warn(
                        "GeminiTTS",
                        "HTTP ${response.code} attempt=$attempt (model=$model, voice=$voiceName) body=$bodyStr"
                    )
                    return null
                }
                val audio = extractAudioPcm(bodyStr)
                if (audio == null) {
                    _lastError.value = "No inline audio returned from $model"
                    DebugLog.warn(
                        "GeminiTTS",
                        "No inline audio returned attempt=$attempt (model=$model) body=${bodyStr.take(400)}"
                    )
                }
                audio
            }
        } catch (t: Throwable) {
            _lastError.value = "Exception on $model: ${t.message ?: "unknown"}"
            DebugLog.warn("GeminiTTS", "TTS CUT reason=exception(${t.message}) played=0ms expected=0ms")
            null
        }
    }

    companion object {
        const val FAILURE_CACHE_MS = 10L * 60L * 1000L

        /**
         * Builds the Gemini TTS request payload with zero system/developer instruction fields
         * in any spelling (no systemInstruction, system_instruction, or developerInstruction).
         */
        fun buildTtsRequestJson(voiceName: String, promptText: String): JSONObject =
            JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", promptText)))
                    )
                )
                put(
                    "generationConfig",
                    JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put(
                            "speechConfig",
                            JSONObject().put(
                                "voiceConfig",
                                JSONObject().put(
                                    "prebuiltVoiceConfig",
                                    JSONObject().put("voiceName", voiceName)
                                )
                            )
                        )
                )
            }
    }

    private data class PcmAudio(val bytes: ByteArray, val sampleRateHz: Int)

    private suspend fun playPcm24kMono(audio: PcmAudio): Boolean {
        val pcmBytes = audio.bytes
        val sampleRate = audio.sampleRateHz.coerceIn(8_000, 48_000)
        val expectedFrames = pcmBytes.size / 2
        if (expectedFrames <= 0) return false
        val expectedMs = (expectedFrames * 1000L) / sampleRate

        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(pcmBytes.size.coerceAtMost(48_000))

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        activeTrack = track
        focusCoordinator.requestSpeechFocus()
        return try {
            track.play()
            val startWait = System.currentTimeMillis()
            var offset = 0
            while (offset < pcmBytes.size && !cancelled.get()) {
                val chunk = (pcmBytes.size - offset).coerceAtMost(4096)
                val written = track.write(pcmBytes, offset, chunk)
                if (written <= 0) break
                offset += written
            }
            val maxWaitMs = expectedMs + 1_200L
            while (!cancelled.get() && track.playbackHeadPosition < expectedFrames &&
                System.currentTimeMillis() - startWait < maxWaitMs
            ) {
                val volume = if (focusCoordinator.focusState.value == FocusState.DUCKED) 0.25f else 1.0f
                track.setVolume(volume)
                delay(40L)
            }
            val playedFrames = track.playbackHeadPosition
            val playedMs = (playedFrames * 1000L) / sampleRate
            if (cancelled.get()) {
                DebugLog.warn("GeminiTTS", "TTS CUT reason=$cancelReason played=${playedMs}ms expected=${expectedMs}ms")
            } else {
                DebugLog.info("GeminiTTS", "TTS done played=${playedMs}ms/expected=${expectedMs}ms (${sampleRate}Hz)")
            }
            !cancelled.get()
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
            activeTrack = null
            focusCoordinator.abandonFocus()
        }
    }

    private fun extractAudioPcm(raw: String): PcmAudio? = runCatching {
        val parts = JSONObject(raw)
            .optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts") ?: return null
        for (i in 0 until parts.length()) {
            val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
            val data = inline.optString("data")
            val mime = inline.optString("mimeType")
            if (data.isNotBlank()) {
                val decoded = Base64.decode(data, Base64.DEFAULT)
                val isWav = decoded.size > 44 &&
                    decoded[0] == 'R'.code.toByte() && decoded[1] == 'I'.code.toByte() &&
                    decoded[2] == 'F'.code.toByte() && decoded[3] == 'F'.code.toByte()
                val pcm = if (isWav) decoded.copyOfRange(44, decoded.size) else decoded
                val parsedRate = Regex("rate=(\\d+)").find(mime)?.groupValues?.get(1)?.toIntOrNull()
                    ?: 24_000
                return PcmAudio(pcm, parsedRate)
            }
        }
        null
    }.getOrNull()

    override fun stop(reason: String) {
        val caller = callerFrame()
        if (!cancelled.get()) cancelReason = "$reason@$caller"
        val wasPlaying = activeTrack != null
        cancelled.set(true)
        if (wasPlaying) {
            DebugLog.warn("GeminiTTS", "TTS STOP reason=$reason caller=$caller")
        }
        runCatching {
            activeTrack?.pause()
            activeTrack?.flush()
        }
    }
}

/**
 * Offline Android TTS engine (en-IN / ml-IN), initialized in the background.
 * Fixes premature TTS CUT by:
 * 1. Removing concurrent synthesizeToFile() calls on the active TextToSpeech instance.
 * 2. Filtering UtteranceProgressListener callbacks strictly by activeUtteranceId.
 * 3. Logging exact reason AND caller stack frame on every stop().
 */
class AndroidTtsEngine(
    private val context: Context,
    scope: CoroutineScope,
    private val focusCoordinator: AudioFocusCoordinator
) : TtsEngine {
    override val engineId: String = "android_tts"
    override val displayName: String = "Android"

    private val ready = CompletableDeferred<Boolean>()
    private val engineMutex = Mutex()
    private var tts: TextToSpeech? = null
    private val pendingUtterances = mutableMapOf<String, CompletableDeferred<Boolean>>()
    @Volatile private var activeUtteranceId: String? = null
    @Volatile private var lastStopReason: String = "none"
    @Volatile private var lastStopCaller: String = "none"
    @Volatile private var currentStartedMs: Long = 0L
    @Volatile private var currentExpectedMs: Long = 0L

    init {
        if ("robolectric".equals(Build.FINGERPRINT, ignoreCase = true)) {
            ready.complete(false)
        } else {
            scope.launch(Dispatchers.Default) {
                runCatching {
                    val instance = TextToSpeech(context.applicationContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                if (utteranceId == activeUtteranceId) {
                                    currentStartedMs = System.currentTimeMillis()
                                }
                            }
                            override fun onDone(utteranceId: String?) {
                                if (utteranceId != activeUtteranceId) return
                                val playedMs = (System.currentTimeMillis() - currentStartedMs).coerceAtLeast(0L)
                                DebugLog.info("AndroidTTS", "TTS done played=${playedMs}ms/expected=${currentExpectedMs}ms")
                                activeUtteranceId = null
                                pendingUtterances.remove(utteranceId)?.complete(true)
                            }
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                if (utteranceId != activeUtteranceId) return
                                val playedMs = (System.currentTimeMillis() - currentStartedMs).coerceAtLeast(0L)
                                DebugLog.warn("AndroidTTS", "TTS CUT reason=android_error played=${playedMs}ms expected=${currentExpectedMs}ms")
                                activeUtteranceId = null
                                pendingUtterances.remove(utteranceId)?.complete(false)
                            }
                            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                                if (utteranceId != activeUtteranceId) return
                                val playedMs = (System.currentTimeMillis() - currentStartedMs).coerceAtLeast(0L)
                                DebugLog.warn(
                                    "AndroidTTS",
                                    "TTS CUT reason=$lastStopReason caller=$lastStopCaller interrupted=$interrupted played=${playedMs}ms expected=${currentExpectedMs}ms"
                                )
                                activeUtteranceId = null
                                pendingUtterances.remove(utteranceId)?.complete(false)
                            }
                        })
                        ready.complete(true)
                        DebugLog.info("AndroidTTS", "Initialized in background (en-IN / ml-IN)")
                    } else {
                        ready.complete(false)
                        DebugLog.warn("AndroidTTS", "Initialization failed status=$status")
                    }
                }
                    tts = instance
                }.onFailure {
                    ready.complete(false)
                    DebugLog.warn("AndroidTTS", "Init exception: ${it.message}")
                }
            }
        }
    }

    override suspend fun speak(text: String, language: String, settings: KairosSettings): Boolean =
        engineMutex.withLock {
            if (SpeechCoordinator.containsLeakedPrompt(text)) {
                DebugLog.warn("AndroidTTS", "Blocked leaked prompt string from speak()")
                return@withLock false
            }
            val isReady = withTimeoutOrNull(4_000L) { ready.await() } ?: false
            val engine = tts ?: return@withLock false
            if (!isReady) return@withLock false

            val locale = if (language == "ml") {
                Locale.forLanguageTag(AgentConfig.ANDROID_TTS_ML_LOCALE)
            } else {
                Locale.forLanguageTag(AgentConfig.ANDROID_TTS_EN_LOCALE)
            }
            val langResult = engine.setLanguage(locale)
            if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.forLanguageTag(AgentConfig.ANDROID_TTS_EN_LOCALE))
            }

            val id = "kairos_${UUID.randomUUID()}"
            val done = CompletableDeferred<Boolean>()
            activeUtteranceId = id
            pendingUtterances[id] = done
            lastStopReason = "external_interrupt"
            lastStopCaller = "unknown"
            currentStartedMs = System.currentTimeMillis()
            currentExpectedMs = (text.length * 65L).coerceAtLeast(600L)
            focusCoordinator.requestSpeechFocus()

            val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
            if (result != TextToSpeech.SUCCESS) {
                activeUtteranceId = null
                pendingUtterances.remove(id)
                focusCoordinator.abandonFocus()
                DebugLog.warn("AndroidTTS", "TTS CUT reason=speak_returned_$result played=0ms expected=${currentExpectedMs}ms")
                return@withLock false
            }

            val finished = withTimeoutOrNull(14_000L) { done.await() } ?: false
            if (!finished && pendingUtterances.containsKey(id)) {
                val playedMs = (System.currentTimeMillis() - currentStartedMs).coerceAtLeast(0L)
                DebugLog.warn("AndroidTTS", "TTS CUT reason=timeout played=${playedMs}ms expected=${currentExpectedMs}ms")
                activeUtteranceId = null
                pendingUtterances.remove(id)
            }
            focusCoordinator.abandonFocus()
            finished
        }

    suspend fun synthesizeToWavFile(
        text: String,
        language: String,
        outFile: java.io.File
    ): Boolean = engineMutex.withLock {
        if (text.isBlank() || SpeechCoordinator.containsLeakedPrompt(text)) {
            DebugLog.warn("AndroidTTS", "synthesizeToWavFile rejected blank or leaked-prompt text")
            return@withLock false
        }
        // Ensure no live speak() overlaps or leaks into synthesis
        stop("synth_isolation")
        val isReady = withTimeoutOrNull(4_000L) { ready.await() } ?: false
        val engine = tts ?: return@withLock false
        if (!isReady) return@withLock false

        val locale = if (language == "ml") {
            Locale.forLanguageTag(AgentConfig.ANDROID_TTS_ML_LOCALE)
        } else {
            Locale.forLanguageTag(AgentConfig.ANDROID_TTS_EN_LOCALE)
        }
        val langResult = engine.setLanguage(locale)
        if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            engine.setLanguage(Locale.forLanguageTag(AgentConfig.ANDROID_TTS_EN_LOCALE))
        }
        outFile.parentFile?.mkdirs()
        val id = "kairos_synth_${UUID.randomUUID()}"
        val done = CompletableDeferred<Boolean>()
        activeUtteranceId = id
        pendingUtterances[id] = done
        val res = engine.synthesizeToFile(text, null, outFile, id)
        if (res != TextToSpeech.SUCCESS) {
            activeUtteranceId = null
            pendingUtterances.remove(id)
            return@withLock false
        }
        val ok = withTimeoutOrNull(14_000L) { done.await() } ?: false
        activeUtteranceId = null
        pendingUtterances.remove(id)
        val fileBytes = if (outFile.exists()) outFile.length() else 0L
        DebugLog.info(
            "AndroidTTS",
            "synthesizeToWavFile done ok=$ok textLen=${text.length} bytes=$fileBytes id=$id"
        )
        ok && fileBytes > 44L
    }

    override fun stop(reason: String) {
        val caller = callerFrame()
        lastStopReason = reason
        lastStopCaller = caller
        if (activeUtteranceId != null) {
            DebugLog.warn("AndroidTTS", "TTS STOP reason=$reason caller=$caller activeId=$activeUtteranceId")
        }
        runCatching { tts?.stop() }
        activeUtteranceId = null
        pendingUtterances.values.forEach { it.complete(false) }
        pendingUtterances.clear()
        focusCoordinator.abandonFocus()
    }

    override fun release() {
        stop("release")
        runCatching { tts?.shutdown() }
        tts = null
    }
}

/**
 * Ordered TTS chain used by BOTH router and UI:
 * Gemini TTS (first when geminiApiKey is set) -> Android TTS -> Sherpa (v1.x, OFF until self-test passes).
 * Caps spoken replies to at most 25 words (full text always stays in chat).
 */
class TtsChain(
    context: Context,
    scope: CoroutineScope,
    rateLimitManager: RateLimitManager,
    val focusCoordinator: AudioFocusCoordinator = AudioFocusCoordinator(context),
    client: OkHttpClient = defaultVoiceHttpClient()
) {
    val speechCoordinator: SpeechCoordinator = SpeechCoordinator()
    val sherpaEngine: SherpaTtsEngine = SherpaTtsEngine()
    val geminiEngine: GeminiTtsEngine = GeminiTtsEngine(client, rateLimitManager, focusCoordinator)

    val engines: List<TtsEngine> = listOf(
        geminiEngine,
        AndroidTtsEngine(context, scope, focusCoordinator),
        sherpaEngine
    )

    val activeTtsModel: StateFlow<String> = geminiEngine.activeModel
    val lastTtsError: StateFlow<String> = geminiEngine.lastError

    init {
        scope.launch(Dispatchers.Default) {
            sherpaEngine.warmUpAndSelfTest()
        }
    }

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _lastEngineUsed = MutableStateFlow("Gem→And")
    val lastEngineUsed: StateFlow<String> = _lastEngineUsed.asStateFlow()

    fun chainLabel(): String = if (sherpaEngine.selfTestPassed.value) "Gem→And→Shp" else "Gem→And"

    suspend fun speak(fullText: String, language: String, settings: KairosSettings): String =
        speak(
            fullText = fullText,
            language = language,
            settings = settings,
            sessionId = speechCoordinator.currentSessionId(),
            localOnly = false
        )

    /**
     * Single serialized speech entry point guarded by SpeechCoordinator mutex + sessionId.
     * Always stops any active Android TTS, Gemini TTS, Sherpa, or media player before speaking,
     * and drops stale utterances whose sessionId no longer matches.
     */
    suspend fun speak(
        fullText: String,
        language: String,
        settings: KairosSettings,
        sessionId: Long,
        localOnly: Boolean = false,
        utteranceId: String = "utt_${UUID.randomUUID()}"
    ): String {
        val spoken = trimToWordLimit(fullText, AgentConfig.MAX_SPOKEN_WORDS)
        if (spoken.isBlank()) return "none"
        if (SpeechCoordinator.containsLeakedPrompt(spoken)) {
            DebugLog.warn("TtsChain", "Dropped utterance=$utteranceId containing leaked prompt text")
            return "blocked_prompt"
        }
        val candidateEngines = if (localOnly) {
            engines.filterIsInstance<AndroidTtsEngine>()
        } else {
            engines
        }
        return speechCoordinator.runExclusive(
            sessionId = sessionId,
            utteranceId = utteranceId,
            sourceTag = if (localOnly) "android_only" else "chain",
            onStopAll = { stopEnginesOnly("preempt_$utteranceId") }
        ) {
            _isSpeaking.value = true
            try {
                for (engine in candidateEngines) {
                    if (!speechCoordinator.isSessionActive(sessionId)) {
                        return@runExclusive SpeechCoordinator.DROPPED_STALE
                    }
                    if (engine.speak(spoken, language, settings)) {
                        _lastEngineUsed.value = engine.displayName
                        return@runExclusive engine.displayName
                    }
                }
                "none"
            } finally {
                _isSpeaking.value = false
            }
        }
    }

    /** Synthesizes text to a WAV file (Gemini TTS first, Android TextToSpeech fallback) after silencing live playback. */
    suspend fun synthesizeToFile(
        text: String,
        language: String,
        settings: KairosSettings,
        outFile: java.io.File,
        isCancelled: () -> Boolean = { false }
    ): Pair<Boolean, String> {
        if (text.isBlank() || SpeechCoordinator.containsLeakedPrompt(text)) {
            DebugLog.warn("TtsChain", "synthesizeToFile rejected blank or leaked-prompt text")
            return false to "blocked_prompt"
        }
        stopEnginesOnly("pre_synthesize_isolation")
        val gem = engines.filterIsInstance<GeminiTtsEngine>().firstOrNull()
        if (gem != null && !isCancelled() && gem.synthesizeToWavFile(text, settings, outFile, isCancelled)) {
            return true to "Gemini TTS"
        }
        val and = engines.filterIsInstance<AndroidTtsEngine>().firstOrNull()
        if (and != null && !isCancelled() && and.synthesizeToWavFile(text, language, outFile)) {
            return true to "Android TTS"
        }
        return false to "none"
    }

    fun stop(reason: String = "user_stop", maxSessionToCancel: Long = Long.MAX_VALUE) {
        speechCoordinator.cancelActiveSession(reason, maxSessionToCancel = maxSessionToCancel) {
            stopEnginesOnly(reason)
        }
    }

    /** Silences active TTS engines without invalidating the current session ID. */
    fun stopAudioOnly(reason: String = "silence_active") {
        speechCoordinator.stopAudioOnly(reason) {
            stopEnginesOnly(reason)
        }
    }

    private fun stopEnginesOnly(reason: String) {
        val caller = callerFrame()
        if (_isSpeaking.value) {
            DebugLog.warn("TtsChain", "TTS STOP reason=$reason caller=$caller")
        }
        engines.forEach { it.stop(reason) }
        _isSpeaking.value = false
    }

    fun release() {
        speechCoordinator.cancelActiveSession("release") {
            engines.forEach { it.release() }
        }
    }

    companion object {
        fun trimToWordLimit(text: String, maxWords: Int = AgentConfig.MAX_SPOKEN_WORDS): String {
            val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.size <= maxWords) return words.joinToString(" ")
            return words.take(maxWords).joinToString(" ")
        }
    }
}
