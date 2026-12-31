package com.kairos.agent.core

import androidx.annotation.StringRes
import com.example.R

enum class OrbState(@param:StringRes val labelRes: Int, val statusHint: String) {
    IDLE(R.string.state_idle, "Standing by · say \"Hey Kairos\" or tap Start Mic"),
    LISTENING(R.string.state_listening, "Listening continuously (16 kHz · no beeps)"),
    THINKING(R.string.state_thinking, "Planning next step…"),
    ACTING(R.string.state_acting, "Dispatching device action…"),
    SPEAKING(R.string.state_speaking, "Streaming voice reply…"),
    LIMITED(R.string.state_limited, "Provider rate limit active · fallback engaged")
}

enum class MessageRole {
    USER,
    AGENT,
    SYSTEM
}

data class ChatMessage(
    val id: String,
    val role: MessageRole,
    val text: String,
    val timestampMs: Long,
    val toolTag: String? = null,
    val engineTag: String? = null,
    val techniqueTag: String? = null,
    val choices: List<String> = emptyList(),
    val offerSaveSkill: Boolean = false,
    val skillGoal: String = "",
    val undoCount: Int = 0
)

data class HudStatus(
    val micLevel: Float = 0f,
    val micDbFs: Float = -60f,
    val sttEngine: String = "Groq→SpeechRec→Gem",
    val ttsEngine: String = "Gem→And",
    val isOnline: Boolean = true,
    val quotaCountdownSec: Int = 0,
    val quotaLabel: String = "",
    val memoryEnabled: Boolean = true,
    val isPaused: Boolean = false
)

enum class PersonaStyle(val label: String) {
    CONCISE("Concise"),
    FRIENDLY("Friendly"),
    FORMAL("Formal")
}

enum class WakeWordMode(val label: String) {
    ALWAYS_REQUIRED("Always required"),
    IDLE_N_MINUTES("When idle N min"),
    OFF("Off")
}

enum class SttLanguage(val code: String, val label: String) {
    AUTO("auto", "Auto (Gem first)"),
    EN("en", "English"),
    ML("ml", "Malayalam")
}

enum class MicAudioSource(val label: String) {
    VOICE_RECOGNITION("VOICE_RECOGNITION"),
    UNPROCESSED("UNPROCESSED")
}

enum class ProviderOrderMode(val label: String) {
    AUTO("Auto (health & speed)"),
    MANUAL("Manual order")
}

enum class CallSpeakMode(val wire: String, val label: String) {
    CALL_ONLY("none", "Call only"),
    ON_DEVICE_SPEAKERPHONE("speaker", "On-device speakerphone"),
    CLOUD_TTS("cloud", "Cloud TTS (silent)")
}

enum class CloudCallProvider(val wire: String, val label: String) {
    TWILIO("twilio", "Twilio"),
    VOBIZ("vobiz", "Vobiz"),
    CUSTOM("custom", "Custom Webhook")
}

data class KairosSettings(
    val assistantName: String = AgentConfig.DEFAULT_ASSISTANT_NAME,
    val cerebrasEnabled: Boolean = true,
    val cerebrasApiKey: String = "",
    val cerebrasBaseUrl: String = AgentConfig.DEFAULT_CEREBRAS_BASE_URL,
    val cerebrasModel: String = AgentConfig.DEFAULT_CEREBRAS_MODEL,
    val mistralEnabled: Boolean = true,
    val mistralApiKey: String = "",
    val mistralBaseUrl: String = AgentConfig.DEFAULT_MISTRAL_BASE_URL,
    val mistralModel: String = AgentConfig.DEFAULT_MISTRAL_MODEL,
    val groqEnabled: Boolean = true,
    val geminiEnabled: Boolean = true,
    val openRouterEnabled: Boolean = true,
    val groqApiKey: String = "",
    val geminiApiKey: String = "",
    val openRouterApiKey: String = "",
    val groqBaseUrl: String = AgentConfig.DEFAULT_GROQ_BASE_URL,
    val groqSttModel: String = AgentConfig.DEFAULT_GROQ_STT_MODEL,
    val groqTextModel: String = AgentConfig.DEFAULT_GROQ_TEXT_MODEL,
    val groqVisionModel: String = AgentConfig.DEFAULT_GROQ_VISION_MODEL,
    val geminiBaseUrl: String = AgentConfig.DEFAULT_GEMINI_BASE_URL,
    val geminiTextModel: String = AgentConfig.DEFAULT_GEMINI_TEXT_MODEL,
    val geminiVisionModel: String = AgentConfig.DEFAULT_GEMINI_VISION_MODEL,
    val geminiPlannerModel: String = AgentConfig.DEFAULT_GEMINI_PLANNER_MODEL,
    val geminiSttModel: String = AgentConfig.DEFAULT_GEMINI_STT_MODEL,
    val geminiTtsModel: String = AgentConfig.DEFAULT_GEMINI_TTS_MODEL,
    val geminiEmbeddingModel: String = AgentConfig.DEFAULT_GEMINI_EMBEDDING_MODEL,
    val geminiLiveModel: String = AgentConfig.DEFAULT_GEMINI_LIVE_MODEL,
    val openRouterBaseUrl: String = AgentConfig.DEFAULT_OPENROUTER_BASE_URL,
    val openRouterModel: String = AgentConfig.DEFAULT_OPENROUTER_MODEL,
    val localLlmEnabled: Boolean = false,
    val localLlmBaseUrl: String = AgentConfig.DEFAULT_LOCAL_LLM_BASE_URL,
    val localLlmModel: String = AgentConfig.DEFAULT_LOCAL_LLM_MODEL,
    val sttLanguage: SttLanguage = SttLanguage.AUTO,
    val sttCustomWords: String = "",
    val wakeWordEnabled: Boolean = false,
    val wakeWordMode: WakeWordMode = WakeWordMode.OFF,
    val wakePhrase: String = AgentConfig.DEFAULT_WAKE_PHRASE,
    val wakeVariants: String = AgentConfig.DEFAULT_WAKE_VARIANTS,
    val wakeLenientMode: Boolean = AgentConfig.DEFAULT_WAKE_LENIENT_MODE,
    val wakeIdleMinutes: Int = AgentConfig.DEFAULT_WAKE_IDLE_MINUTES,
    val followUpWindowSec: Int = AgentConfig.DEFAULT_FOLLOW_UP_WINDOW_SEC,
    val bargeInEnabled: Boolean = AgentConfig.BARGE_IN_DEFAULT_ENABLED,
    val micAudioSource: MicAudioSource = MicAudioSource.VOICE_RECOGNITION,
    val calibratedStartGate: Float = 0f,
    val calibratedGain: Float = 0f,
    val calibratedNoiseFloor: Float = 0f,
    val autoSaveMemory: Boolean = true,
    val memoryEnabled: Boolean = true,
    val liveScreenEnabled: Boolean = true,
    val geminiLiveExperimental: Boolean = false,
    val shizukuExperimental: Boolean = false,
    val localOnlyMode: Boolean = false,
    val noiseCleanupEnabled: Boolean = true,
    val speakerLockEnabled: Boolean = false,
    val speakerThreshold: Float = 0.78f,
    val personaStyle: PersonaStyle = PersonaStyle.CONCISE,
    val webhookUrl: String = "",
    val webhookToken: String = "",
    val reduceMotion: Boolean = false,
    val uiTestMode: Boolean = false,
    val passiveSkillSuggestions: Boolean = false,
    val defaultCallApp: String = "",
    val defaultSimSlot: String = "",
    val callShizukuFallback: Boolean = false,
    val providerOrderMode: ProviderOrderMode = ProviderOrderMode.MANUAL,
    val manualProviderOrder: String = AgentConfig.DEFAULT_PROVIDER_FAILOVER_ORDER,
    val callSpeakMode: CallSpeakMode = CallSpeakMode.ON_DEVICE_SPEAKERPHONE,
    val cloudCallProvider: CloudCallProvider = CloudCallProvider.TWILIO,
    val cloudCallBaseUrl: String = "",
    val cloudCallFromNumber: String = "",
    val speakerSettleDelayMs: Int = AgentConfig.DEFAULT_SPEAKER_SETTLE_DELAY_MS.toInt(),
    val speakerVolumePercent: Int = AgentConfig.DEFAULT_SPEAKER_VOLUME_PERCENT,
    val autoEndOneWayCall: Boolean = false,
    val gestureScreenshotEnabled: Boolean = false,
    val alwaysOnGuardianEnabled: Boolean = false
) {
    fun effectiveAssistantName(): String = assistantName.trim().ifBlank { AgentConfig.DEFAULT_ASSISTANT_NAME }
    fun effectiveCerebrasBaseUrl(): String = cerebrasBaseUrl.trim().ifBlank { AgentConfig.DEFAULT_CEREBRAS_BASE_URL }
    fun effectiveCerebrasModel(): String = cerebrasModel.trim().ifBlank { AgentConfig.DEFAULT_CEREBRAS_MODEL }
    fun effectiveMistralBaseUrl(): String = mistralBaseUrl.trim().ifBlank { AgentConfig.DEFAULT_MISTRAL_BASE_URL }
    fun effectiveMistralModel(): String = mistralModel.trim().ifBlank { AgentConfig.DEFAULT_MISTRAL_MODEL }
    fun effectiveGroqBaseUrl(): String = groqBaseUrl.trim().ifBlank { AgentConfig.DEFAULT_GROQ_BASE_URL }
    fun effectiveGeminiBaseUrl(): String = geminiBaseUrl.trim().ifBlank { AgentConfig.DEFAULT_GEMINI_BASE_URL }
    fun effectiveGeminiTtsModel(): String = geminiTtsModel.trim().ifBlank { AgentConfig.DEFAULT_GEMINI_TTS_MODEL }
    fun effectiveGeminiEmbeddingModel(): String = geminiEmbeddingModel.trim().ifBlank { AgentConfig.DEFAULT_GEMINI_EMBEDDING_MODEL }
    fun effectiveGeminiLiveModel(): String = geminiLiveModel.trim().ifBlank { AgentConfig.DEFAULT_GEMINI_LIVE_MODEL }
    fun effectiveGeminiSttModel(): String = geminiSttModel.trim().ifBlank { AgentConfig.DEFAULT_GEMINI_STT_MODEL }
    fun effectiveGeminiTextModel(): String = geminiTextModel.trim().ifBlank { AgentConfig.DEFAULT_GEMINI_TEXT_MODEL }
    fun effectiveGeminiVisionModel(): String = geminiVisionModel.trim().ifBlank { AgentConfig.DEFAULT_GEMINI_VISION_MODEL }
    fun effectiveGeminiPlannerModel(): String = geminiPlannerModel.trim().ifBlank { AgentConfig.DEFAULT_GEMINI_PLANNER_MODEL }
    fun effectiveGroqSttModel(): String = groqSttModel.trim().ifBlank { AgentConfig.DEFAULT_GROQ_STT_MODEL }
    fun effectiveGroqTextModel(): String = groqTextModel.trim().ifBlank { AgentConfig.DEFAULT_GROQ_TEXT_MODEL }
    fun effectiveGroqVisionModel(): String = groqVisionModel.trim().ifBlank { AgentConfig.DEFAULT_GROQ_VISION_MODEL }
    fun effectiveOpenRouterBaseUrl(): String = openRouterBaseUrl.trim().ifBlank { AgentConfig.DEFAULT_OPENROUTER_BASE_URL }
    fun effectiveOpenRouterModel(): String = openRouterModel.trim().ifBlank { AgentConfig.DEFAULT_OPENROUTER_MODEL }
    fun effectiveLocalLlmBaseUrl(): String = localLlmBaseUrl.trim().ifBlank { AgentConfig.DEFAULT_LOCAL_LLM_BASE_URL }
    fun effectiveLocalLlmModel(): String = localLlmModel.trim().ifBlank { AgentConfig.DEFAULT_LOCAL_LLM_MODEL }
    fun isLocalLlmConfigured(): Boolean = localLlmEnabled && isLoopbackUrl(effectiveLocalLlmBaseUrl())
    fun parsedWakeVariants(): List<String> = wakeVariants
        .split(",", "\n")
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
}

fun isLoopbackUrl(rawUrl: String): Boolean = runCatching {
    val uri = java.net.URI(rawUrl.trim())
    val scheme = uri.scheme?.lowercase() ?: return false
    if (scheme != "http" && scheme != "https") return false
    val host = uri.host?.lowercase()?.trim('[', ']') ?: return false
    host == "127.0.0.1" || host == "localhost" || host == "::1"
}.getOrDefault(false)
