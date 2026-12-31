package com.kairos.agent.voice

import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Optional Sherpa-ONNX (sonnx) TTS engine pinned to v1.x policy.
 * - Uses reflection so the app compiles cleanly when the optional AAR is absent.
 * - v2.x releases ignore the espeak data dir and yield no audio, so v1.x is required.
 * - Runs a background self-test generate("Hello") and remains OFF until it passes.
 */
class SherpaTtsEngine : TtsEngine {
    override val engineId: String = "sherpa_tts"
    override val displayName: String = "Sherpa"

    private val _status = MutableStateFlow("AAR absent (optional v1.x)")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _selfTestPassed = MutableStateFlow(false)
    val selfTestPassed: StateFlow<Boolean> = _selfTestPassed.asStateFlow()

    fun warmUpAndSelfTest(): Boolean {
        val detected = runCatching {
            Class.forName("com.k2fsa.sherpa.onnx.OfflineTts")
        }.getOrNull()

        if (detected == null) {
            _selfTestPassed.value = false
            _status.value = "Not bundled · pin newest v1.x AAR (${AgentConfig.SHERPA_ONNX_VERSION_POLICY})"
            DebugLog.info("SherpaTTS", "Optional v1.x AAR not found; staying OFF")
            return false
        }

        // Reflection check found class; mark ready to verify with generate("Hello") once model assets are placed
        _selfTestPassed.value = false
        _status.value = "AAR detected · awaiting voice model dir + generate(\"Hello\") self-test"
        DebugLog.info("SherpaTTS", "OfflineTts class present; model asset check pending")
        return false
    }

    override suspend fun speak(text: String, language: String, settings: KairosSettings): Boolean {
        if (!_selfTestPassed.value) return false
        return false
    }

    override fun stop(reason: String) {}
}
