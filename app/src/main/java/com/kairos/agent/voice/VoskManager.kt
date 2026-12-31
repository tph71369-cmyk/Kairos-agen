package com.kairos.agent.voice

import android.content.Context
import android.os.Build
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File

/**
 * Offline Vosk STT & wake-word engine backed by the official small English model
 * (vosk-model-small-en-us-0.15), copied from assets -> filesDir off the main thread.
 */
class VoskManager(
    private val context: Context,
    scope: CoroutineScope
) {
    private val _isReady = MutableStateFlow(false)
    val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    private val _status = MutableStateFlow("Preparing offline Vosk model…")
    val status: StateFlow<String> = _status.asStateFlow()

    @Volatile
    private var model: Model? = null

    init {
        if (!"robolectric".equals(Build.FINGERPRINT, ignoreCase = true)) {
            scope.launch(Dispatchers.IO) {
                prepareModel()
            }
        }
    }

    suspend fun prepareModel(): Boolean = withContext(Dispatchers.IO) {
        if (model != null) {
            _isReady.value = true
            return@withContext true
        }
        val targetDir = File(context.filesDir, AgentConfig.VOSK_ASSET_DIR)
        val confFile = File(targetDir, "conf/model.conf")

        if (!confFile.exists()) {
            val assetList = runCatching { context.assets.list(AgentConfig.VOSK_ASSET_DIR) }.getOrNull()
            if (assetList.isNullOrEmpty()) {
                val msg = "Vosk model missing in assets/${AgentConfig.VOSK_ASSET_DIR} (bundled automatically by GitHub Actions CI)"
                _status.value = msg
                _isReady.value = false
                DebugLog.warn("Vosk", msg)
                return@withContext false
            }
            _status.value = "Copying Vosk model to device storage…"
            val copied = runCatching {
                copyAssetFolder(AgentConfig.VOSK_ASSET_DIR, targetDir)
                confFile.exists()
            }.getOrElse {
                _status.value = "Vosk asset copy failed: ${it.message}"
                DebugLog.error("Vosk", _status.value)
                false
            }
            if (!copied) return@withContext false
        }

        return@withContext runCatching {
            val loaded = Model(targetDir.absolutePath)
            model = loaded
            _isReady.value = true
            _status.value = "Ready (${AgentConfig.VOSK_MODEL_NAME})"
            DebugLog.info("Vosk", "Offline model loaded from ${targetDir.absolutePath}")
            true
        }.getOrElse {
            _isReady.value = false
            _status.value = "Vosk Model load failed: ${it.message}"
            DebugLog.error("Vosk", _status.value)
            false
        }
    }

    suspend fun transcribeWav(wavBytes: ByteArray): SttOutcome = withContext(Dispatchers.IO) {
        val m = model ?: run {
            prepareModel()
            model
        } ?: return@withContext SttOutcome.Unavailable(_status.value)

        val pcmBytes = if (wavBytes.size > 44) {
            wavBytes.copyOfRange(44, wavBytes.size)
        } else {
            return@withContext SttOutcome.Failed("WAV clip too short (${wavBytes.size} bytes)")
        }

        return@withContext runCatching {
            val recognizer = Recognizer(m, AgentConfig.AUDIO_SAMPLE_RATE_HZ.toFloat())
            recognizer.use { rec ->
                rec.acceptWaveForm(pcmBytes, pcmBytes.size)
                val jsonStr = rec.finalResult
                val text = JSONObject(jsonStr).optString("text").trim()
                if (text.isBlank()) {
                    SttOutcome.Failed("Vosk returned empty transcript")
                } else {
                    SttOutcome.Success(SttResult(text = text, language = "en", engineId = "Vosk"))
                }
            }
        }.getOrElse {
            SttOutcome.Failed("Vosk error: ${it.message}")
        }
    }

    /**
     * Unfiltered raw Vosk hypothesis for the "Test wake word" 5s diagnostic button.
     */
    suspend fun rawHypothesis(wavBytes: ByteArray): String = withContext(Dispatchers.IO) {
        val m = model ?: run {
            prepareModel()
            model
        } ?: return@withContext ""
        if (wavBytes.size <= 44) return@withContext ""
        val pcmBytes = wavBytes.copyOfRange(44, wavBytes.size)
        runCatching {
            Recognizer(m, AgentConfig.AUDIO_SAMPLE_RATE_HZ.toFloat()).use { rec ->
                rec.acceptWaveForm(pcmBytes, pcmBytes.size)
                JSONObject(rec.finalResult).optString("text").trim()
            }
        }.getOrDefault("")
    }

    /**
     * Builds dynamic Vosk grammar from configured wake phrase, variants, lenient "hey okay",
     * and fast commands so non-wake speech is blocked before cloud STT upload.
     */
    fun quickGrammarCheck(wavBytes: ByteArray, settings: KairosSettings): String? {
        val m = model ?: return null
        if (wavBytes.size <= 44) return null
        val pcmBytes = wavBytes.copyOfRange(44, wavBytes.size)

        val entries = linkedSetOf<String>()
        val mainPhrase = settings.wakePhrase.trim().lowercase()
        if (mainPhrase.isNotEmpty()) entries.add(mainPhrase)

        settings.parsedWakeVariants().forEach { variant ->
            entries.add(variant)
            if (!variant.startsWith("hey ") && !variant.startsWith("hi ") && !variant.startsWith("okay ")) {
                entries.add("hey $variant")
                entries.add("okay $variant")
                entries.add("ok $variant")
            }
        }
        if (settings.wakeLenientMode) {
            entries.add("hey okay")
            entries.add("okay hey")
            entries.add("hey ok")
            entries.add("okay")
        }
        entries.addAll(listOf("stop", "pause", "resume", "open", "call", "[unk]"))

        val grammarJson = JSONArray().apply { entries.forEach { put(it) } }.toString()
        return runCatching {
            Recognizer(m, AgentConfig.AUDIO_SAMPLE_RATE_HZ.toFloat(), grammarJson).use { rec ->
                rec.acceptWaveForm(pcmBytes, pcmBytes.size)
                val text = JSONObject(rec.finalResult).optString("text").trim()
                text.takeIf { it.isNotBlank() && it != "[unk]" }
            }
        }.getOrNull()
    }

    private fun copyAssetFolder(assetPath: String, destDir: File) {
        val children = context.assets.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            destDir.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                destDir.outputStream().use { output -> input.copyTo(output) }
            }
        } else {
            destDir.mkdirs()
            for (child in children) {
                copyAssetFolder("$assetPath/$child", File(destDir, child))
            }
        }
    }
}
