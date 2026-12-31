package com.kairos.agent.core

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONObject

private val Context.kairosDataStore: DataStore<Preferences> by preferencesDataStore(name = "kairos_settings")

/**
 * Local DataStore persistence for API keys, editable model IDs, STT language,
 * wake-word phrase/variants/lenient mode, OpenRouter, mic calibration, and HUD preferences.
 */
class PreferencesRepository(private val context: Context) {

    private object Keys {
        val ASSISTANT_NAME = stringPreferencesKey("assistant_name")
        val CEREBRAS_ENABLED = booleanPreferencesKey("cerebras_enabled")
        val CEREBRAS_API_KEY = stringPreferencesKey("cerebras_api_key")
        val CEREBRAS_BASE_URL = stringPreferencesKey("cerebras_base_url")
        val CEREBRAS_MODEL = stringPreferencesKey("cerebras_model")
        val MISTRAL_ENABLED = booleanPreferencesKey("mistral_enabled")
        val MISTRAL_API_KEY = stringPreferencesKey("mistral_api_key")
        val MISTRAL_BASE_URL = stringPreferencesKey("mistral_base_url")
        val MISTRAL_MODEL = stringPreferencesKey("mistral_model")
        val GROQ_ENABLED = booleanPreferencesKey("groq_enabled")
        val GEMINI_ENABLED = booleanPreferencesKey("gemini_enabled")
        val OPENROUTER_ENABLED = booleanPreferencesKey("openrouter_enabled")
        val GROQ_API_KEY = stringPreferencesKey("groq_api_key")
        val GEMINI_API_KEY = stringPreferencesKey("gemini_api_key")
        val OPENROUTER_API_KEY = stringPreferencesKey("openrouter_api_key")
        val GROQ_BASE_URL = stringPreferencesKey("groq_base_url")
        val GROQ_STT_MODEL = stringPreferencesKey("groq_stt_model")
        val GROQ_TEXT_MODEL = stringPreferencesKey("groq_text_model")
        val GROQ_VISION_MODEL = stringPreferencesKey("groq_vision_model")
        val GEMINI_BASE_URL = stringPreferencesKey("gemini_base_url")
        val GEMINI_TEXT_MODEL = stringPreferencesKey("gemini_text_model")
        val GEMINI_VISION_MODEL = stringPreferencesKey("gemini_vision_model")
        val GEMINI_PLANNER_MODEL = stringPreferencesKey("gemini_planner_model")
        val GEMINI_STT_MODEL = stringPreferencesKey("gemini_stt_model")
        val GEMINI_TTS_MODEL = stringPreferencesKey("gemini_tts_model")
        val GEMINI_EMBEDDING_MODEL = stringPreferencesKey("gemini_embedding_model")
        val GEMINI_LIVE_MODEL = stringPreferencesKey("gemini_live_model")
        val OPENROUTER_BASE_URL = stringPreferencesKey("openrouter_base_url")
        val OPENROUTER_MODEL = stringPreferencesKey("openrouter_model")
        val LOCAL_LLM_ENABLED = booleanPreferencesKey("local_llm_enabled")
        val LOCAL_LLM_BASE_URL = stringPreferencesKey("local_llm_base_url")
        val LOCAL_LLM_MODEL = stringPreferencesKey("local_llm_model")
        val STT_LANGUAGE = stringPreferencesKey("stt_language")
        val STT_CUSTOM_WORDS = stringPreferencesKey("stt_custom_words")
        val WAKE_WORD = booleanPreferencesKey("wake_word_enabled")
        val WAKE_WORD_MODE = stringPreferencesKey("wake_word_mode")
        val WAKE_PHRASE = stringPreferencesKey("wake_phrase")
        val WAKE_VARIANTS = stringPreferencesKey("wake_variants")
        val WAKE_LENIENT = booleanPreferencesKey("wake_lenient_mode")
        val WAKE_IDLE_MINUTES = intPreferencesKey("wake_idle_minutes")
        val FOLLOW_UP_WINDOW_SEC = intPreferencesKey("follow_up_window_sec")
        val BARGE_IN = booleanPreferencesKey("barge_in_enabled")
        val MIC_AUDIO_SOURCE = stringPreferencesKey("mic_audio_source")
        val CALIBRATED_GATE = floatPreferencesKey("calibrated_start_gate")
        val CALIBRATED_GAIN = floatPreferencesKey("calibrated_gain")
        val CALIBRATED_NOISE_FLOOR = floatPreferencesKey("calibrated_noise_floor")
        val AUTO_SAVE_MEMORY = booleanPreferencesKey("auto_save_memory")
        val MEMORY_ENABLED = booleanPreferencesKey("memory_enabled")
        val LIVE_SCREEN = booleanPreferencesKey("live_screen_enabled")
        val GEMINI_LIVE_EXP = booleanPreferencesKey("gemini_live_experimental")
        val SHIZUKU_EXP = booleanPreferencesKey("shizuku_experimental")
        val LOCAL_ONLY_MODE = booleanPreferencesKey("local_only_mode")
        val NOISE_CLEANUP = booleanPreferencesKey("noise_cleanup_enabled")
        val SPEAKER_LOCK = booleanPreferencesKey("speaker_lock_enabled")
        val PERSONA_STYLE = stringPreferencesKey("persona_style")
        val WEBHOOK_URL = stringPreferencesKey("webhook_url")
        val WEBHOOK_TOKEN = stringPreferencesKey("webhook_token")
        val REDUCE_MOTION = booleanPreferencesKey("reduce_motion")
        val UI_TEST_MODE = booleanPreferencesKey("ui_test_mode")
        val PASSIVE_SKILL_SUGGESTIONS = booleanPreferencesKey("passive_skill_suggestions")
        val DEFAULT_CALL_APP = stringPreferencesKey("default_call_app")
        val DEFAULT_SIM_SLOT = stringPreferencesKey("default_sim_slot")
        val CALL_SHIZUKU_FALLBACK = booleanPreferencesKey("call_shizuku_fallback")
        val PROVIDER_ORDER_MODE = stringPreferencesKey("provider_order_mode")
        val MANUAL_PROVIDER_ORDER = stringPreferencesKey("manual_provider_order")
        val CALL_SPEAK_MODE = stringPreferencesKey("call_speak_mode")
        val CLOUD_CALL_PROVIDER = stringPreferencesKey("cloud_call_provider")
        val CLOUD_CALL_BASE_URL = stringPreferencesKey("cloud_call_base_url")
        val CLOUD_CALL_FROM_NUMBER = stringPreferencesKey("cloud_call_from_number")
        val SPEAKER_SETTLE_DELAY_MS = intPreferencesKey("speaker_settle_delay_ms")
        val SPEAKER_VOLUME_PERCENT = intPreferencesKey("speaker_volume_percent")
        val AUTO_END_ONE_WAY_CALL = booleanPreferencesKey("auto_end_one_way_call")
        val GESTURE_SCREENSHOT = booleanPreferencesKey("gesture_screenshot_enabled")
        val ALWAYS_ON_GUARDIAN = booleanPreferencesKey("always_on_guardian_enabled")
    }

    val settings: Flow<KairosSettings> = context.kairosDataStore.data.map { prefs ->
        val persona = PersonaStyle.entries.firstOrNull { it.name == prefs[Keys.PERSONA_STYLE] }
            ?: PersonaStyle.CONCISE
        val wakeMode = WakeWordMode.entries.firstOrNull { it.name == prefs[Keys.WAKE_WORD_MODE] }
            ?: WakeWordMode.OFF
        val sttLang = SttLanguage.entries.firstOrNull { it.name == prefs[Keys.STT_LANGUAGE] }
            ?: SttLanguage.AUTO
        val micSrc = MicAudioSource.entries.firstOrNull { it.name == prefs[Keys.MIC_AUDIO_SOURCE] }
            ?: MicAudioSource.VOICE_RECOGNITION
        val orderMode = ProviderOrderMode.entries.firstOrNull { it.name == prefs[Keys.PROVIDER_ORDER_MODE] }
            ?: ProviderOrderMode.MANUAL
        val callSpeakMode = CallSpeakMode.entries.firstOrNull { it.name == prefs[Keys.CALL_SPEAK_MODE] }
            ?: CallSpeakMode.ON_DEVICE_SPEAKERPHONE
        val cloudCallProvider = CloudCallProvider.entries.firstOrNull { it.name == prefs[Keys.CLOUD_CALL_PROVIDER] }
            ?: CloudCallProvider.TWILIO

        fun strOrDefault(key: Preferences.Key<String>, default: String): String {
            val v = prefs[key].orEmpty().trim()
            return v.ifEmpty { default }
        }

        KairosSettings(
            assistantName = strOrDefault(Keys.ASSISTANT_NAME, AgentConfig.DEFAULT_ASSISTANT_NAME),
            cerebrasEnabled = prefs[Keys.CEREBRAS_ENABLED] ?: true,
            cerebrasApiKey = prefs[Keys.CEREBRAS_API_KEY].orEmpty(),
            cerebrasBaseUrl = strOrDefault(Keys.CEREBRAS_BASE_URL, AgentConfig.DEFAULT_CEREBRAS_BASE_URL),
            cerebrasModel = strOrDefault(Keys.CEREBRAS_MODEL, AgentConfig.DEFAULT_CEREBRAS_MODEL),
            mistralEnabled = prefs[Keys.MISTRAL_ENABLED] ?: true,
            mistralApiKey = prefs[Keys.MISTRAL_API_KEY].orEmpty(),
            mistralBaseUrl = strOrDefault(Keys.MISTRAL_BASE_URL, AgentConfig.DEFAULT_MISTRAL_BASE_URL),
            mistralModel = strOrDefault(Keys.MISTRAL_MODEL, AgentConfig.DEFAULT_MISTRAL_MODEL),
            groqEnabled = prefs[Keys.GROQ_ENABLED] ?: true,
            geminiEnabled = prefs[Keys.GEMINI_ENABLED] ?: true,
            openRouterEnabled = prefs[Keys.OPENROUTER_ENABLED] ?: true,
            groqApiKey = prefs[Keys.GROQ_API_KEY].orEmpty(),
            geminiApiKey = prefs[Keys.GEMINI_API_KEY].orEmpty(),
            openRouterApiKey = prefs[Keys.OPENROUTER_API_KEY].orEmpty(),
            groqBaseUrl = strOrDefault(Keys.GROQ_BASE_URL, AgentConfig.DEFAULT_GROQ_BASE_URL),
            groqSttModel = strOrDefault(Keys.GROQ_STT_MODEL, AgentConfig.DEFAULT_GROQ_STT_MODEL),
            groqTextModel = strOrDefault(Keys.GROQ_TEXT_MODEL, AgentConfig.DEFAULT_GROQ_TEXT_MODEL),
            groqVisionModel = strOrDefault(Keys.GROQ_VISION_MODEL, AgentConfig.DEFAULT_GROQ_VISION_MODEL),
            geminiBaseUrl = strOrDefault(Keys.GEMINI_BASE_URL, AgentConfig.DEFAULT_GEMINI_BASE_URL),
            geminiTextModel = strOrDefault(Keys.GEMINI_TEXT_MODEL, AgentConfig.DEFAULT_GEMINI_TEXT_MODEL),
            geminiVisionModel = strOrDefault(Keys.GEMINI_VISION_MODEL, AgentConfig.DEFAULT_GEMINI_VISION_MODEL),
            geminiPlannerModel = strOrDefault(Keys.GEMINI_PLANNER_MODEL, AgentConfig.DEFAULT_GEMINI_PLANNER_MODEL),
            geminiSttModel = strOrDefault(Keys.GEMINI_STT_MODEL, AgentConfig.DEFAULT_GEMINI_STT_MODEL),
            geminiTtsModel = strOrDefault(Keys.GEMINI_TTS_MODEL, AgentConfig.DEFAULT_GEMINI_TTS_MODEL),
            geminiEmbeddingModel = strOrDefault(Keys.GEMINI_EMBEDDING_MODEL, AgentConfig.DEFAULT_GEMINI_EMBEDDING_MODEL),
            geminiLiveModel = strOrDefault(Keys.GEMINI_LIVE_MODEL, AgentConfig.DEFAULT_GEMINI_LIVE_MODEL),
            openRouterBaseUrl = strOrDefault(Keys.OPENROUTER_BASE_URL, AgentConfig.DEFAULT_OPENROUTER_BASE_URL),
            openRouterModel = strOrDefault(Keys.OPENROUTER_MODEL, AgentConfig.DEFAULT_OPENROUTER_MODEL),
            localLlmEnabled = prefs[Keys.LOCAL_LLM_ENABLED] ?: false,
            localLlmBaseUrl = strOrDefault(Keys.LOCAL_LLM_BASE_URL, AgentConfig.DEFAULT_LOCAL_LLM_BASE_URL),
            localLlmModel = strOrDefault(Keys.LOCAL_LLM_MODEL, AgentConfig.DEFAULT_LOCAL_LLM_MODEL),
            sttLanguage = sttLang,
            sttCustomWords = prefs[Keys.STT_CUSTOM_WORDS].orEmpty(),
            wakeWordEnabled = prefs[Keys.WAKE_WORD] ?: false,
            wakeWordMode = wakeMode,
            wakePhrase = strOrDefault(Keys.WAKE_PHRASE, AgentConfig.DEFAULT_WAKE_PHRASE),
            wakeVariants = strOrDefault(Keys.WAKE_VARIANTS, AgentConfig.DEFAULT_WAKE_VARIANTS),
            wakeLenientMode = prefs[Keys.WAKE_LENIENT] ?: AgentConfig.DEFAULT_WAKE_LENIENT_MODE,
            wakeIdleMinutes = prefs[Keys.WAKE_IDLE_MINUTES] ?: AgentConfig.DEFAULT_WAKE_IDLE_MINUTES,
            followUpWindowSec = prefs[Keys.FOLLOW_UP_WINDOW_SEC] ?: AgentConfig.DEFAULT_FOLLOW_UP_WINDOW_SEC,
            bargeInEnabled = prefs[Keys.BARGE_IN] ?: AgentConfig.BARGE_IN_DEFAULT_ENABLED,
            micAudioSource = micSrc,
            calibratedStartGate = prefs[Keys.CALIBRATED_GATE] ?: 0f,
            calibratedGain = prefs[Keys.CALIBRATED_GAIN] ?: 0f,
            calibratedNoiseFloor = prefs[Keys.CALIBRATED_NOISE_FLOOR] ?: 0f,
            autoSaveMemory = prefs[Keys.AUTO_SAVE_MEMORY] ?: true,
            memoryEnabled = prefs[Keys.MEMORY_ENABLED] ?: true,
            liveScreenEnabled = prefs[Keys.LIVE_SCREEN] ?: true,
            geminiLiveExperimental = prefs[Keys.GEMINI_LIVE_EXP] ?: false,
            shizukuExperimental = prefs[Keys.SHIZUKU_EXP] ?: false,
            localOnlyMode = prefs[Keys.LOCAL_ONLY_MODE] ?: false,
            noiseCleanupEnabled = prefs[Keys.NOISE_CLEANUP] ?: true,
            speakerLockEnabled = prefs[Keys.SPEAKER_LOCK] ?: false,
            personaStyle = persona,
            webhookUrl = prefs[Keys.WEBHOOK_URL].orEmpty(),
            webhookToken = prefs[Keys.WEBHOOK_TOKEN].orEmpty(),
            reduceMotion = prefs[Keys.REDUCE_MOTION] ?: false,
            uiTestMode = prefs[Keys.UI_TEST_MODE] ?: false,
            passiveSkillSuggestions = prefs[Keys.PASSIVE_SKILL_SUGGESTIONS] ?: false,
            defaultCallApp = prefs[Keys.DEFAULT_CALL_APP].orEmpty(),
            defaultSimSlot = prefs[Keys.DEFAULT_SIM_SLOT].orEmpty(),
            callShizukuFallback = prefs[Keys.CALL_SHIZUKU_FALLBACK] ?: false,
            providerOrderMode = orderMode,
            manualProviderOrder = strOrDefault(Keys.MANUAL_PROVIDER_ORDER, AgentConfig.DEFAULT_PROVIDER_FAILOVER_ORDER),
            callSpeakMode = callSpeakMode,
            cloudCallProvider = cloudCallProvider,
            cloudCallBaseUrl = prefs[Keys.CLOUD_CALL_BASE_URL].orEmpty(),
            cloudCallFromNumber = prefs[Keys.CLOUD_CALL_FROM_NUMBER].orEmpty(),
            speakerSettleDelayMs = prefs[Keys.SPEAKER_SETTLE_DELAY_MS] ?: AgentConfig.DEFAULT_SPEAKER_SETTLE_DELAY_MS.toInt(),
            speakerVolumePercent = prefs[Keys.SPEAKER_VOLUME_PERCENT] ?: AgentConfig.DEFAULT_SPEAKER_VOLUME_PERCENT,
            autoEndOneWayCall = prefs[Keys.AUTO_END_ONE_WAY_CALL] ?: false,
            gestureScreenshotEnabled = prefs[Keys.GESTURE_SCREENSHOT] ?: false,
            alwaysOnGuardianEnabled = prefs[Keys.ALWAYS_ON_GUARDIAN] ?: false
        )
    }

    suspend fun updateString(key: SettingStringKey, value: String) {
        val prefKey = when (key) {
            SettingStringKey.ASSISTANT_NAME -> Keys.ASSISTANT_NAME
            SettingStringKey.CEREBRAS_API_KEY -> Keys.CEREBRAS_API_KEY
            SettingStringKey.CEREBRAS_BASE_URL -> Keys.CEREBRAS_BASE_URL
            SettingStringKey.CEREBRAS_MODEL -> Keys.CEREBRAS_MODEL
            SettingStringKey.MISTRAL_API_KEY -> Keys.MISTRAL_API_KEY
            SettingStringKey.MISTRAL_BASE_URL -> Keys.MISTRAL_BASE_URL
            SettingStringKey.MISTRAL_MODEL -> Keys.MISTRAL_MODEL
            SettingStringKey.GROQ_API_KEY -> Keys.GROQ_API_KEY
            SettingStringKey.GEMINI_API_KEY -> Keys.GEMINI_API_KEY
            SettingStringKey.OPENROUTER_API_KEY -> Keys.OPENROUTER_API_KEY
            SettingStringKey.GROQ_BASE_URL -> Keys.GROQ_BASE_URL
            SettingStringKey.GROQ_STT_MODEL -> Keys.GROQ_STT_MODEL
            SettingStringKey.GROQ_TEXT_MODEL -> Keys.GROQ_TEXT_MODEL
            SettingStringKey.GROQ_VISION_MODEL -> Keys.GROQ_VISION_MODEL
            SettingStringKey.GEMINI_BASE_URL -> Keys.GEMINI_BASE_URL
            SettingStringKey.GEMINI_TEXT_MODEL -> Keys.GEMINI_TEXT_MODEL
            SettingStringKey.GEMINI_VISION_MODEL -> Keys.GEMINI_VISION_MODEL
            SettingStringKey.GEMINI_PLANNER_MODEL -> Keys.GEMINI_PLANNER_MODEL
            SettingStringKey.GEMINI_STT_MODEL -> Keys.GEMINI_STT_MODEL
            SettingStringKey.GEMINI_TTS_MODEL -> Keys.GEMINI_TTS_MODEL
            SettingStringKey.GEMINI_EMBEDDING_MODEL -> Keys.GEMINI_EMBEDDING_MODEL
            SettingStringKey.GEMINI_LIVE_MODEL -> Keys.GEMINI_LIVE_MODEL
            SettingStringKey.OPENROUTER_BASE_URL -> Keys.OPENROUTER_BASE_URL
            SettingStringKey.OPENROUTER_MODEL -> Keys.OPENROUTER_MODEL
            SettingStringKey.LOCAL_LLM_BASE_URL -> Keys.LOCAL_LLM_BASE_URL
            SettingStringKey.LOCAL_LLM_MODEL -> Keys.LOCAL_LLM_MODEL
            SettingStringKey.WAKE_PHRASE -> Keys.WAKE_PHRASE
            SettingStringKey.WAKE_VARIANTS -> Keys.WAKE_VARIANTS
            SettingStringKey.WEBHOOK_URL -> Keys.WEBHOOK_URL
            SettingStringKey.WEBHOOK_TOKEN -> Keys.WEBHOOK_TOKEN
            SettingStringKey.DEFAULT_CALL_APP -> Keys.DEFAULT_CALL_APP
            SettingStringKey.DEFAULT_SIM_SLOT -> Keys.DEFAULT_SIM_SLOT
            SettingStringKey.MANUAL_PROVIDER_ORDER -> Keys.MANUAL_PROVIDER_ORDER
            SettingStringKey.CLOUD_CALL_BASE_URL -> Keys.CLOUD_CALL_BASE_URL
            SettingStringKey.CLOUD_CALL_FROM_NUMBER -> Keys.CLOUD_CALL_FROM_NUMBER
            SettingStringKey.STT_CUSTOM_WORDS -> Keys.STT_CUSTOM_WORDS
        }
        context.kairosDataStore.edit { it[prefKey] = value.trim() }
    }

    suspend fun updateBool(key: SettingBoolKey, value: Boolean) {
        val prefKey = when (key) {
            SettingBoolKey.CEREBRAS_ENABLED -> Keys.CEREBRAS_ENABLED
            SettingBoolKey.MISTRAL_ENABLED -> Keys.MISTRAL_ENABLED
            SettingBoolKey.GROQ_ENABLED -> Keys.GROQ_ENABLED
            SettingBoolKey.GEMINI_ENABLED -> Keys.GEMINI_ENABLED
            SettingBoolKey.OPENROUTER_ENABLED -> Keys.OPENROUTER_ENABLED
            SettingBoolKey.WAKE_WORD -> Keys.WAKE_WORD
            SettingBoolKey.WAKE_LENIENT -> Keys.WAKE_LENIENT
            SettingBoolKey.BARGE_IN -> Keys.BARGE_IN
            SettingBoolKey.AUTO_SAVE_MEMORY -> Keys.AUTO_SAVE_MEMORY
            SettingBoolKey.MEMORY_ENABLED -> Keys.MEMORY_ENABLED
            SettingBoolKey.LIVE_SCREEN -> Keys.LIVE_SCREEN
            SettingBoolKey.GEMINI_LIVE_EXP -> Keys.GEMINI_LIVE_EXP
            SettingBoolKey.SHIZUKU_EXP -> Keys.SHIZUKU_EXP
            SettingBoolKey.LOCAL_ONLY_MODE -> Keys.LOCAL_ONLY_MODE
            SettingBoolKey.LOCAL_LLM_ENABLED -> Keys.LOCAL_LLM_ENABLED
            SettingBoolKey.NOISE_CLEANUP -> Keys.NOISE_CLEANUP
            SettingBoolKey.SPEAKER_LOCK -> Keys.SPEAKER_LOCK
            SettingBoolKey.REDUCE_MOTION -> Keys.REDUCE_MOTION
            SettingBoolKey.UI_TEST_MODE -> Keys.UI_TEST_MODE
            SettingBoolKey.PASSIVE_SKILL_SUGGESTIONS -> Keys.PASSIVE_SKILL_SUGGESTIONS
            SettingBoolKey.CALL_SHIZUKU_FALLBACK -> Keys.CALL_SHIZUKU_FALLBACK
            SettingBoolKey.AUTO_END_ONE_WAY_CALL -> Keys.AUTO_END_ONE_WAY_CALL
            SettingBoolKey.GESTURE_SCREENSHOT -> Keys.GESTURE_SCREENSHOT
            SettingBoolKey.ALWAYS_ON_GUARDIAN -> Keys.ALWAYS_ON_GUARDIAN
        }
        context.kairosDataStore.edit { prefs ->
            prefs[prefKey] = value
            if (key == SettingBoolKey.WAKE_WORD) {
                prefs[Keys.WAKE_WORD_MODE] = if (value) WakeWordMode.IDLE_N_MINUTES.name else WakeWordMode.OFF.name
            }
        }
        DebugLog.info("Settings", "${key.name} = $value")
    }

    suspend fun updatePersona(style: PersonaStyle) {
        context.kairosDataStore.edit { it[Keys.PERSONA_STYLE] = style.name }
        DebugLog.info("Settings", "Persona = ${style.label}")
    }

    suspend fun updateSttLanguage(language: SttLanguage) {
        context.kairosDataStore.edit { it[Keys.STT_LANGUAGE] = language.name }
        DebugLog.info("Settings", "SttLanguage = ${language.name}")
    }

    suspend fun updateWakeWordMode(mode: WakeWordMode) {
        context.kairosDataStore.edit { prefs ->
            prefs[Keys.WAKE_WORD_MODE] = mode.name
            prefs[Keys.WAKE_WORD] = mode != WakeWordMode.OFF
        }
        DebugLog.info("Settings", "WakeWordMode = ${mode.name}")
    }

    suspend fun updateFollowUpWindowSec(seconds: Int) {
        val clamped = seconds.coerceIn(10, 120)
        context.kairosDataStore.edit { it[Keys.FOLLOW_UP_WINDOW_SEC] = clamped }
        DebugLog.info("Settings", "FollowUpWindow = ${clamped}s")
    }

    suspend fun updateWakeIdleMinutes(minutes: Int) {
        val clamped = minutes.coerceIn(1, 60)
        context.kairosDataStore.edit { it[Keys.WAKE_IDLE_MINUTES] = clamped }
        DebugLog.info("Settings", "WakeIdleMinutes = ${clamped}m")
    }

    suspend fun updateProviderOrderMode(mode: ProviderOrderMode) {
        context.kairosDataStore.edit { it[Keys.PROVIDER_ORDER_MODE] = mode.name }
        DebugLog.info("Settings", "ProviderOrderMode = ${mode.name}")
    }

    suspend fun updateCallSpeakMode(mode: CallSpeakMode) {
        context.kairosDataStore.edit { it[Keys.CALL_SPEAK_MODE] = mode.name }
        DebugLog.info("Settings", "CallSpeakMode = ${mode.name}")
    }

    suspend fun updateCloudCallProvider(provider: CloudCallProvider) {
        context.kairosDataStore.edit { it[Keys.CLOUD_CALL_PROVIDER] = provider.name }
        DebugLog.info("Settings", "CloudCallProvider = ${provider.name}")
    }

    suspend fun updateSpeakerSettleDelayMs(ms: Int) {
        val clamped = ms.coerceIn(500, 10_000)
        context.kairosDataStore.edit { it[Keys.SPEAKER_SETTLE_DELAY_MS] = clamped }
    }

    suspend fun updateSpeakerVolumePercent(percent: Int) {
        val clamped = percent.coerceIn(20, 100)
        context.kairosDataStore.edit { it[Keys.SPEAKER_VOLUME_PERCENT] = clamped }
    }

    suspend fun saveMicCalibration(
        source: MicAudioSource,
        startGate: Float,
        gain: Float,
        noiseFloor: Float
    ) {
        context.kairosDataStore.edit { prefs ->
            prefs[Keys.MIC_AUDIO_SOURCE] = source.name
            prefs[Keys.CALIBRATED_GATE] = startGate
            prefs[Keys.CALIBRATED_GAIN] = gain
            prefs[Keys.CALIBRATED_NOISE_FLOOR] = noiseFloor
        }
        DebugLog.info(
            "MicCal",
            "Saved source=${source.label} gate=${"%.0f".format(startGate)} gain=${"%.1f".format(gain)}x floor=${"%.0f".format(noiseFloor)}"
        )
    }

    suspend fun resetModelDefaults() {
        context.kairosDataStore.edit { prefs ->
            prefs[Keys.CEREBRAS_ENABLED] = true
            prefs[Keys.CEREBRAS_BASE_URL] = AgentConfig.DEFAULT_CEREBRAS_BASE_URL
            prefs[Keys.CEREBRAS_MODEL] = AgentConfig.DEFAULT_CEREBRAS_MODEL
            prefs[Keys.MISTRAL_ENABLED] = true
            prefs[Keys.MISTRAL_BASE_URL] = AgentConfig.DEFAULT_MISTRAL_BASE_URL
            prefs[Keys.MISTRAL_MODEL] = AgentConfig.DEFAULT_MISTRAL_MODEL
            prefs[Keys.GROQ_ENABLED] = true
            prefs[Keys.GEMINI_ENABLED] = true
            prefs[Keys.OPENROUTER_ENABLED] = true
            prefs[Keys.PROVIDER_ORDER_MODE] = ProviderOrderMode.MANUAL.name
            prefs[Keys.MANUAL_PROVIDER_ORDER] = AgentConfig.DEFAULT_PROVIDER_FAILOVER_ORDER
            prefs[Keys.GROQ_BASE_URL] = AgentConfig.DEFAULT_GROQ_BASE_URL
            prefs[Keys.GROQ_STT_MODEL] = AgentConfig.DEFAULT_GROQ_STT_MODEL
            prefs[Keys.GROQ_TEXT_MODEL] = AgentConfig.DEFAULT_GROQ_TEXT_MODEL
            prefs[Keys.GROQ_VISION_MODEL] = AgentConfig.DEFAULT_GROQ_VISION_MODEL
            prefs[Keys.GEMINI_BASE_URL] = AgentConfig.DEFAULT_GEMINI_BASE_URL
            prefs[Keys.GEMINI_TEXT_MODEL] = AgentConfig.DEFAULT_GEMINI_TEXT_MODEL
            prefs[Keys.GEMINI_VISION_MODEL] = AgentConfig.DEFAULT_GEMINI_VISION_MODEL
            prefs[Keys.GEMINI_PLANNER_MODEL] = AgentConfig.DEFAULT_GEMINI_PLANNER_MODEL
            prefs[Keys.GEMINI_STT_MODEL] = AgentConfig.DEFAULT_GEMINI_STT_MODEL
            prefs[Keys.GEMINI_TTS_MODEL] = AgentConfig.DEFAULT_GEMINI_TTS_MODEL
            prefs[Keys.GEMINI_EMBEDDING_MODEL] = AgentConfig.DEFAULT_GEMINI_EMBEDDING_MODEL
            prefs[Keys.GEMINI_LIVE_MODEL] = AgentConfig.DEFAULT_GEMINI_LIVE_MODEL
            prefs[Keys.OPENROUTER_BASE_URL] = AgentConfig.DEFAULT_OPENROUTER_BASE_URL
            prefs[Keys.OPENROUTER_MODEL] = AgentConfig.DEFAULT_OPENROUTER_MODEL
            prefs[Keys.LOCAL_LLM_ENABLED] = false
            prefs[Keys.LOCAL_LLM_BASE_URL] = AgentConfig.DEFAULT_LOCAL_LLM_BASE_URL
            prefs[Keys.LOCAL_LLM_MODEL] = AgentConfig.DEFAULT_LOCAL_LLM_MODEL
            prefs[Keys.STT_LANGUAGE] = SttLanguage.AUTO.name
            prefs[Keys.BARGE_IN] = AgentConfig.BARGE_IN_DEFAULT_ENABLED
            prefs[Keys.FOLLOW_UP_WINDOW_SEC] = AgentConfig.DEFAULT_FOLLOW_UP_WINDOW_SEC
            prefs[Keys.WAKE_WORD_MODE] = WakeWordMode.OFF.name
            prefs[Keys.WAKE_PHRASE] = AgentConfig.DEFAULT_WAKE_PHRASE
            prefs[Keys.WAKE_VARIANTS] = AgentConfig.DEFAULT_WAKE_VARIANTS
            prefs[Keys.WAKE_LENIENT] = AgentConfig.DEFAULT_WAKE_LENIENT_MODE
            prefs[Keys.WAKE_IDLE_MINUTES] = AgentConfig.DEFAULT_WAKE_IDLE_MINUTES
            prefs[Keys.WAKE_WORD] = false
            prefs[Keys.UI_TEST_MODE] = false
        }
        DebugLog.info("Settings", "Defaults restored (wakeWord=OFF, barge-in=OFF, sttLang=AUTO)")
    }

    suspend fun exportBackupJson(memoryJson: String? = null): String {
        val s = settings.first()
        val settingsObj = JSONObject()
            .put("assistant_name", s.effectiveAssistantName())
            .put("cerebras_enabled", s.cerebrasEnabled)
            .put("cerebras_api_key", s.cerebrasApiKey)
            .put("cerebras_base_url", s.cerebrasBaseUrl)
            .put("cerebras_model", s.cerebrasModel)
            .put("mistral_enabled", s.mistralEnabled)
            .put("mistral_api_key", s.mistralApiKey)
            .put("mistral_base_url", s.mistralBaseUrl)
            .put("mistral_model", s.mistralModel)
            .put("groq_enabled", s.groqEnabled)
            .put("gemini_enabled", s.geminiEnabled)
            .put("openrouter_enabled", s.openRouterEnabled)
            .put("groq_api_key", s.groqApiKey)
            .put("gemini_api_key", s.geminiApiKey)
            .put("openrouter_api_key", s.openRouterApiKey)
            .put("groq_base_url", s.groqBaseUrl)
            .put("groq_stt_model", s.groqSttModel)
            .put("groq_text_model", s.groqTextModel)
            .put("groq_vision_model", s.groqVisionModel)
            .put("gemini_base_url", s.geminiBaseUrl)
            .put("gemini_text_model", s.geminiTextModel)
            .put("gemini_vision_model", s.geminiVisionModel)
            .put("gemini_planner_model", s.geminiPlannerModel)
            .put("gemini_stt_model", s.geminiSttModel)
            .put("gemini_tts_model", s.geminiTtsModel)
            .put("gemini_embedding_model", s.geminiEmbeddingModel)
            .put("gemini_live_model", s.geminiLiveModel)
            .put("openrouter_base_url", s.openRouterBaseUrl)
            .put("openrouter_model", s.openRouterModel)
            .put("local_llm_enabled", s.localLlmEnabled)
            .put("local_llm_base_url", s.localLlmBaseUrl)
            .put("local_llm_model", s.localLlmModel)
            .put("stt_language", s.sttLanguage.name)
            .put("wake_word_enabled", s.wakeWordEnabled)
            .put("wake_word_mode", s.wakeWordMode.name)
            .put("wake_phrase", s.wakePhrase)
            .put("wake_variants", s.wakeVariants)
            .put("wake_lenient_mode", s.wakeLenientMode)
            .put("wake_idle_minutes", s.wakeIdleMinutes)
            .put("follow_up_window_sec", s.followUpWindowSec)
            .put("barge_in_enabled", s.bargeInEnabled)
            .put("mic_audio_source", s.micAudioSource.name)
            .put("calibrated_start_gate", s.calibratedStartGate.toDouble())
            .put("calibrated_gain", s.calibratedGain.toDouble())
            .put("calibrated_noise_floor", s.calibratedNoiseFloor.toDouble())
            .put("auto_save_memory", s.autoSaveMemory)
            .put("memory_enabled", s.memoryEnabled)
            .put("live_screen_enabled", s.liveScreenEnabled)
            .put("gemini_live_experimental", s.geminiLiveExperimental)
            .put("shizuku_experimental", s.shizukuExperimental)
            .put("local_only_mode", s.localOnlyMode)
            .put("noise_cleanup_enabled", s.noiseCleanupEnabled)
            .put("speaker_lock_enabled", s.speakerLockEnabled)
            .put("persona_style", s.personaStyle.name)
            .put("webhook_url", s.webhookUrl)
            .put("webhook_token", s.webhookToken)
            .put("reduce_motion", s.reduceMotion)
            .put("ui_test_mode", s.uiTestMode)
            .put("passive_skill_suggestions", s.passiveSkillSuggestions)
            .put("default_call_app", s.defaultCallApp)
            .put("default_sim_slot", s.defaultSimSlot)
            .put("call_shizuku_fallback", s.callShizukuFallback)
            .put("provider_order_mode", s.providerOrderMode.name)
            .put("manual_provider_order", s.manualProviderOrder)
            .put("call_speak_mode", s.callSpeakMode.name)
            .put("cloud_call_provider", s.cloudCallProvider.name)
            .put("cloud_call_base_url", s.cloudCallBaseUrl)
            .put("cloud_call_from_number", s.cloudCallFromNumber)
            .put("speaker_settle_delay_ms", s.speakerSettleDelayMs)
            .put("speaker_volume_percent", s.speakerVolumePercent)
            .put("auto_end_one_way_call", s.autoEndOneWayCall)

        val root = JSONObject()
            .put("format", "kairos-full-backup")
            .put("version", 1)
            .put("exportedAtMs", System.currentTimeMillis())
            .put("settings", settingsObj)

        if (!memoryJson.isNullOrBlank()) {
            runCatching { root.put("memory", JSONObject(memoryJson)) }
        }
        return root.toString(2)
    }

    suspend fun importSettingsJson(rawJson: String): Int {
        val root = JSONObject(rawJson)
        val obj = root.optJSONObject("settings") ?: root
        var count = 0

        context.kairosDataStore.edit { prefs ->
            fun putStr(jsonKey: String, prefKey: Preferences.Key<String>) {
                if (obj.has(jsonKey) && !obj.isNull(jsonKey)) {
                    prefs[prefKey] = obj.optString(jsonKey).trim()
                    count++
                }
            }
            fun putBool(jsonKey: String, prefKey: Preferences.Key<Boolean>) {
                if (obj.has(jsonKey) && !obj.isNull(jsonKey)) {
                    prefs[prefKey] = obj.optBoolean(jsonKey)
                    count++
                }
            }
            fun putInt(jsonKey: String, prefKey: Preferences.Key<Int>, range: IntRange) {
                if (obj.has(jsonKey) && !obj.isNull(jsonKey)) {
                    prefs[prefKey] = obj.optInt(jsonKey).coerceIn(range)
                    count++
                }
            }
            fun putFloat(jsonKey: String, prefKey: Preferences.Key<Float>) {
                if (obj.has(jsonKey) && !obj.isNull(jsonKey)) {
                    prefs[prefKey] = obj.optDouble(jsonKey).toFloat()
                    count++
                }
            }

            putStr("assistant_name", Keys.ASSISTANT_NAME)
            putBool("cerebras_enabled", Keys.CEREBRAS_ENABLED)
            putStr("cerebras_api_key", Keys.CEREBRAS_API_KEY)
            putStr("cerebras_base_url", Keys.CEREBRAS_BASE_URL)
            putStr("cerebras_model", Keys.CEREBRAS_MODEL)
            putBool("mistral_enabled", Keys.MISTRAL_ENABLED)
            putStr("mistral_api_key", Keys.MISTRAL_API_KEY)
            putStr("mistral_base_url", Keys.MISTRAL_BASE_URL)
            putStr("mistral_model", Keys.MISTRAL_MODEL)
            putBool("groq_enabled", Keys.GROQ_ENABLED)
            putBool("gemini_enabled", Keys.GEMINI_ENABLED)
            putBool("openrouter_enabled", Keys.OPENROUTER_ENABLED)
            putStr("groq_api_key", Keys.GROQ_API_KEY)
            putStr("gemini_api_key", Keys.GEMINI_API_KEY)
            putStr("openrouter_api_key", Keys.OPENROUTER_API_KEY)
            putStr("groq_base_url", Keys.GROQ_BASE_URL)
            putStr("groq_stt_model", Keys.GROQ_STT_MODEL)
            putStr("groq_text_model", Keys.GROQ_TEXT_MODEL)
            putStr("groq_vision_model", Keys.GROQ_VISION_MODEL)
            putStr("gemini_base_url", Keys.GEMINI_BASE_URL)
            putStr("gemini_text_model", Keys.GEMINI_TEXT_MODEL)
            putStr("gemini_vision_model", Keys.GEMINI_VISION_MODEL)
            putStr("gemini_planner_model", Keys.GEMINI_PLANNER_MODEL)
            putStr("gemini_stt_model", Keys.GEMINI_STT_MODEL)
            putStr("gemini_tts_model", Keys.GEMINI_TTS_MODEL)
            putStr("gemini_embedding_model", Keys.GEMINI_EMBEDDING_MODEL)
            putStr("gemini_live_model", Keys.GEMINI_LIVE_MODEL)
            putStr("openrouter_base_url", Keys.OPENROUTER_BASE_URL)
            putStr("openrouter_model", Keys.OPENROUTER_MODEL)
            putBool("local_llm_enabled", Keys.LOCAL_LLM_ENABLED)
            putStr("local_llm_base_url", Keys.LOCAL_LLM_BASE_URL)
            putStr("local_llm_model", Keys.LOCAL_LLM_MODEL)
            putStr("wake_phrase", Keys.WAKE_PHRASE)
            putStr("wake_variants", Keys.WAKE_VARIANTS)
            putStr("webhook_url", Keys.WEBHOOK_URL)
            putStr("webhook_token", Keys.WEBHOOK_TOKEN)

            if (obj.has("stt_language") && !obj.isNull("stt_language")) {
                val lang = SttLanguage.entries.firstOrNull { it.name == obj.optString("stt_language") }
                if (lang != null) {
                    prefs[Keys.STT_LANGUAGE] = lang.name
                    count++
                }
            }
            if (obj.has("wake_word_mode") && !obj.isNull("wake_word_mode")) {
                val mode = WakeWordMode.entries.firstOrNull { it.name == obj.optString("wake_word_mode") }
                if (mode != null) {
                    prefs[Keys.WAKE_WORD_MODE] = mode.name
                    prefs[Keys.WAKE_WORD] = mode != WakeWordMode.OFF
                    count++
                }
            } else {
                putBool("wake_word_enabled", Keys.WAKE_WORD)
            }
            if (obj.has("mic_audio_source") && !obj.isNull("mic_audio_source")) {
                val src = MicAudioSource.entries.firstOrNull { it.name == obj.optString("mic_audio_source") }
                if (src != null) {
                    prefs[Keys.MIC_AUDIO_SOURCE] = src.name
                    count++
                }
            }
            if (obj.has("persona_style") && !obj.isNull("persona_style")) {
                val style = PersonaStyle.entries.firstOrNull { it.name == obj.optString("persona_style") }
                if (style != null) {
                    prefs[Keys.PERSONA_STYLE] = style.name
                    count++
                }
            }

            putBool("wake_lenient_mode", Keys.WAKE_LENIENT)
            putInt("wake_idle_minutes", Keys.WAKE_IDLE_MINUTES, 1..60)
            putInt("follow_up_window_sec", Keys.FOLLOW_UP_WINDOW_SEC, 10..120)
            putBool("barge_in_enabled", Keys.BARGE_IN)
            putFloat("calibrated_start_gate", Keys.CALIBRATED_GATE)
            putFloat("calibrated_gain", Keys.CALIBRATED_GAIN)
            putFloat("calibrated_noise_floor", Keys.CALIBRATED_NOISE_FLOOR)
            putBool("auto_save_memory", Keys.AUTO_SAVE_MEMORY)
            putBool("memory_enabled", Keys.MEMORY_ENABLED)
            putBool("live_screen_enabled", Keys.LIVE_SCREEN)
            putBool("gemini_live_experimental", Keys.GEMINI_LIVE_EXP)
            putBool("shizuku_experimental", Keys.SHIZUKU_EXP)
            putBool("local_only_mode", Keys.LOCAL_ONLY_MODE)
            putBool("noise_cleanup_enabled", Keys.NOISE_CLEANUP)
            putBool("speaker_lock_enabled", Keys.SPEAKER_LOCK)
            putBool("reduce_motion", Keys.REDUCE_MOTION)
            putBool("ui_test_mode", Keys.UI_TEST_MODE)
            putBool("passive_skill_suggestions", Keys.PASSIVE_SKILL_SUGGESTIONS)
            putStr("default_call_app", Keys.DEFAULT_CALL_APP)
            putStr("default_sim_slot", Keys.DEFAULT_SIM_SLOT)
            putBool("call_shizuku_fallback", Keys.CALL_SHIZUKU_FALLBACK)
            putStr("manual_provider_order", Keys.MANUAL_PROVIDER_ORDER)
            putStr("cloud_call_base_url", Keys.CLOUD_CALL_BASE_URL)
            putStr("cloud_call_from_number", Keys.CLOUD_CALL_FROM_NUMBER)
            putInt("speaker_settle_delay_ms", Keys.SPEAKER_SETTLE_DELAY_MS, 500..10_000)
            putInt("speaker_volume_percent", Keys.SPEAKER_VOLUME_PERCENT, 20..100)
            putBool("auto_end_one_way_call", Keys.AUTO_END_ONE_WAY_CALL)
            if (obj.has("provider_order_mode") && !obj.isNull("provider_order_mode")) {
                ProviderOrderMode.entries.firstOrNull { it.name == obj.optString("provider_order_mode") }?.let {
                    prefs[Keys.PROVIDER_ORDER_MODE] = it.name; count++
                }
            }
            if (obj.has("call_speak_mode") && !obj.isNull("call_speak_mode")) {
                CallSpeakMode.entries.firstOrNull { it.name == obj.optString("call_speak_mode") }?.let {
                    prefs[Keys.CALL_SPEAK_MODE] = it.name; count++
                }
            }
            if (obj.has("cloud_call_provider") && !obj.isNull("cloud_call_provider")) {
                CloudCallProvider.entries.firstOrNull { it.name == obj.optString("cloud_call_provider") }?.let {
                    prefs[Keys.CLOUD_CALL_PROVIDER] = it.name; count++
                }
            }
        }
        DebugLog.info("Settings", "Restored $count setting(s) from backup JSON")
        return count
    }
}

enum class SettingStringKey {
    ASSISTANT_NAME,
    CEREBRAS_API_KEY,
    CEREBRAS_BASE_URL,
    CEREBRAS_MODEL,
    MISTRAL_API_KEY,
    MISTRAL_BASE_URL,
    MISTRAL_MODEL,
    GROQ_API_KEY,
    GEMINI_API_KEY,
    OPENROUTER_API_KEY,
    GROQ_BASE_URL,
    GROQ_STT_MODEL,
    GROQ_TEXT_MODEL,
    GROQ_VISION_MODEL,
    GEMINI_BASE_URL,
    GEMINI_TEXT_MODEL,
    GEMINI_VISION_MODEL,
    GEMINI_PLANNER_MODEL,
    GEMINI_STT_MODEL,
    GEMINI_TTS_MODEL,
    GEMINI_EMBEDDING_MODEL,
    GEMINI_LIVE_MODEL,
    OPENROUTER_BASE_URL,
    OPENROUTER_MODEL,
    LOCAL_LLM_BASE_URL,
    LOCAL_LLM_MODEL,
    WAKE_PHRASE,
    WAKE_VARIANTS,
    WEBHOOK_URL,
    WEBHOOK_TOKEN,
    DEFAULT_CALL_APP,
    DEFAULT_SIM_SLOT,
    MANUAL_PROVIDER_ORDER,
    CLOUD_CALL_BASE_URL,
    CLOUD_CALL_FROM_NUMBER,
    STT_CUSTOM_WORDS
}

enum class SettingBoolKey {
    CEREBRAS_ENABLED,
    MISTRAL_ENABLED,
    GROQ_ENABLED,
    GEMINI_ENABLED,
    OPENROUTER_ENABLED,
    WAKE_WORD,
    WAKE_LENIENT,
    BARGE_IN,
    AUTO_SAVE_MEMORY,
    MEMORY_ENABLED,
    LIVE_SCREEN,
    GEMINI_LIVE_EXP,
    SHIZUKU_EXP,
    LOCAL_ONLY_MODE,
    LOCAL_LLM_ENABLED,
    NOISE_CLEANUP,
    SPEAKER_LOCK,
    REDUCE_MOTION,
    UI_TEST_MODE,
    PASSIVE_SKILL_SUGGESTIONS,
    CALL_SHIZUKU_FALLBACK,
    AUTO_END_ONE_WAY_CALL,
    GESTURE_SCREENSHOT,
    ALWAYS_ON_GUARDIAN
}
