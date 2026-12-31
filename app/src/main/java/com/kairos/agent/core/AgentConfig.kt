package com.kairos.agent.core

/**
 * Single editable source of truth for Kairos Agent model IDs, endpoints,
 * audio/VAD tuning, perception budgets, memory limits, and UI accent color.
 *
 * Update defaults here or override runtime values in Settings (persisted to DataStore).
 */
object AgentConfig {

    // --- Visual Identity ---
    const val APP_NAME = "Kairos Agent"
    const val DEFAULT_ASSISTANT_NAME = "ORIN"
    const val USER_NAME = "Hisham"
    const val ACCENT_COLOR_HEX: Long = 0xFF22D3EEL
    const val ACCENT_DIM_HEX: Long = 0xFF0E7490L

    // --- Model IDs & Endpoints (blank Settings fields fall back to these defaults) ---
    const val DEFAULT_CEREBRAS_BASE_URL = "https://api.cerebras.ai/v1"
    const val DEFAULT_CEREBRAS_MODEL = "gpt-oss-120b"

    const val DEFAULT_MISTRAL_BASE_URL = "https://api.mistral.ai/v1"
    const val DEFAULT_MISTRAL_MODEL = "mistral-small-latest"

    const val DEFAULT_GROQ_BASE_URL = "https://api.groq.com/openai/v1"
    const val DEFAULT_GROQ_STT_MODEL = "whisper-large-v3"
    const val DEFAULT_GROQ_TEXT_MODEL = "openai/gpt-oss-120b"
    const val DEFAULT_GROQ_VISION_MODEL = ""

    const val DEFAULT_GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    const val DEFAULT_GEMINI_TEXT_MODEL = "gemini-2.5-flash-lite"
    const val DEFAULT_GEMINI_VISION_MODEL = "gemini-2.5-flash"
    const val DEFAULT_GEMINI_PLANNER_MODEL = "gemini-3.5-flash"
    const val DEFAULT_GEMINI_STT_MODEL = "gemini-2.5-flash"
    const val DEFAULT_GEMINI_TTS_MODEL = "gemini-3.8-flash-tts"
    const val DEFAULT_GEMINI_TTS_VOICE = "Kore"
    const val DEFAULT_GEMINI_EMBEDDING_MODEL = "gemini-embedding-001"
    const val DEFAULT_GEMINI_LIVE_MODEL = "gemini-3.1-flash-live-preview"
    const val DEFAULT_GEMINI_LIVE_WS_URL = ""
    const val DEFAULT_OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1"
    const val DEFAULT_OPENROUTER_MODEL = "openrouter/free"
    const val DEFAULT_LOCAL_LLM_BASE_URL = "http://127.0.0.1:8080/v1"
    const val DEFAULT_LOCAL_LLM_MODEL = "qwen2.5:0.5b"
    const val DEFAULT_PROVIDER_FAILOVER_ORDER = "cerebras_llm,mistral_llm,groq_llm,gemini_llm,openrouter_llm"
    const val LOCAL_LLM_CONNECT_TIMEOUT_MS = 1_500L
    const val LOCAL_LLM_READ_TIMEOUT_MS = 8_000L
    const val LOCAL_LLM_CALL_TIMEOUT_MS = 10_000L
    const val LOCAL_LLM_FAILURE_COOLDOWN_MS = 15_000L
    const val HTTP_CONNECT_TIMEOUT_SEC = 5L
    const val HTTP_CALL_TIMEOUT_SEC = 10L
    const val TEXT_PROVIDER_TIMEOUT_MS = 8_000L
    const val PLANNER_PROVIDER_TIMEOUT_MS = 12_000L
    const val VISION_PROVIDER_TIMEOUT_MS = 12_000L
    const val GEMINI_PLANNER_TIMEOUT_SEC = 12L
    const val HEDGE_DELAY_MS = 6_000L
    const val STUCK_AFTER_OPEN_MS = 8_000L
    const val TEACH_PLANNER_TIMEOUT_MS = 8_000L
    const val TEACH_DEFAULT_STEP_TIMEOUT_MS = 5_000L
    val TEACH_BLOCKED_PACKAGES: Set<String> = setOf(
        "com.miui.securitycenter",
        "com.miui.cleanmaster",
        "com.miui.guardprovider",
        "com.xiaomi.mipicks",
        "com.miui.msa.global",
        "com.miui.analytics"
    )
    val TEACH_TRANSIENT_SYSTEM_PACKAGES: Set<String> = setOf(
        "android",
        "com.android.intentresolver",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.miui.securityadd"
    )
    /** Packages treated as off-task drift during recording/export unless explicitly targeted by the skill. */
    val TEACH_DRIFT_PACKAGES: Set<String> = setOf(
        "com.google.android.googlequicksearchbox",
        "com.google.android.searchbox",
        "org.telegram.messenger",
        "org.telegram.plus",
        "org.thunderdog.challegram",
        "com.android.vending"
    )
    /** Packages stripped from recorded macro step 1 / guard expectations unless explicitly targeted. */
    val TEACH_ACCIDENTAL_LAUNCH_PACKAGES: Set<String> = setOf(
        "com.google.android.googlequicksearchbox",
        "com.google.android.searchbox",
        "com.miui.securitycenter",
        "com.miui.cleanmaster"
    )
    const val TEACH_MODEL_ASSET_PATH = "models/kairos_teach_router.json"
    const val TEACH_MODEL_TFLITE_ASSET_PATH = "models/kairos_teach_router.tflite"
    const val TEACH_MODEL_ONNX_ASSET_PATH = "models/kairos_teach_router.onnx"
    const val TEACH_MODEL_MIN_CONFIDENCE = 0.65f
    const val GROQ_SLOW_MEDIAN_MS = 8_000L
    const val GROQ_PLANNER_MAX_COMPLETION_TOKENS = 600
    const val DEFAULT_SPEAKER_SETTLE_DELAY_MS = 2_500L
    const val DEFAULT_SPEAKER_VOLUME_PERCENT = 80
    const val TURN_WATCHDOG_MS = 30_000L
    const val CIRCUIT_BREAKER_FAILURE_THRESHOLD = 3
    const val CIRCUIT_BREAKER_COOLDOWN_SEC = 120
    const val RATE_LIMIT_DEFAULT_FALLBACK_SEC = 60
    const val MIN_SPEECH_ACTIVE_FRAMES_RATIO = 0.35f
    const val SHORT_REPLY_CACHE_ENABLED = true
    const val MAX_TOOL_ITERATIONS = 25

    // Sherpa-ONNX release pin note: use newest v1.x release containing an AAR (v2.x skips espeak data dir)
    const val SHERPA_ONNX_VERSION_POLICY = "latest-v1.x-with-aar"

    // Official Vosk small English model (bundled into assets by CI)
    const val VOSK_ASSET_DIR = "vosk-model-small-en-us"
    const val VOSK_MODEL_NAME = "vosk-model-small-en-us-0.15"

    // --- Wake Word Defaults (Vosk small EN often hears "kairos" as "okay") ---
    const val DEFAULT_WAKE_PHRASE = "hey kairos"
    const val DEFAULT_WAKE_VARIANTS = "kairos, kyros, kai ross, chaos, cairo, kairo, kiros"
    const val DEFAULT_WAKE_LENIENT_MODE = true

    // --- Language & Persona Policy ---
    val ACCEPTED_LANGUAGES = listOf("en", "ml")
    const val DEFAULT_LANGUAGE = "en"
    const val MAX_SPOKEN_WORDS = 25
    const val WHISPER_TEMPERATURE = 0.0
    const val FOLLOW_UP_WINDOW_MS = 30_000L
    const val DEFAULT_FOLLOW_UP_WINDOW_SEC = 30
    const val DEFAULT_WAKE_IDLE_MINUTES = 5

    // --- Audio Capture & Adaptive VAD ---
    const val AUDIO_SAMPLE_RATE_HZ = 16_000
    const val AUDIO_PRE_ROLL_MS = 500
    const val VAD_MIN_START_GATE = 120
    const val VAD_START_FLOOR_MULTIPLIER = 5.0f
    const val VAD_END_FLOOR_MULTIPLIER = 1.8f
    const val VAD_MIN_END_GATE = 80
    const val VAD_SILENCE_END_MS = 900L
    const val VAD_MIN_CLIP_MS = 350L
    const val VAD_BASE_MAX_CLIP_MS = 5_000L
    const val VAD_MAX_CLIP_MS = 8_000L
    const val AUDIO_MAX_SOFTWARE_GAIN = 12.0f
    const val AUDIO_TARGET_PEAK_FS = 0.3f

    // --- TTS & Barge-In Policy ---
    const val BARGE_IN_DEFAULT_ENABLED = false
    const val BARGE_IN_GRACE_MS = 800L
    const val BARGE_IN_HOLD_MS = 600L
    const val BARGE_IN_GATE_MULTIPLIER = 3.0f
    const val BARGE_IN_LEAK_MULTIPLIER = 2.5f
    const val ANDROID_TTS_EN_LOCALE = "en-IN"
    const val ANDROID_TTS_ML_LOCALE = "ml-IN"

    // --- Live Screen Perception & Memory Budgets ---
    const val LIVE_TARGET_WIDTH_PX = 1280
    const val LIVE_TARGET_HEIGHT_PX = 720
    const val LIVE_FRAME_TARGET_FPS = 5
    const val LIVE_FRAME_RING_SIZE = 10
    const val LIVE_FRAME_LONG_SIDE_PX = 1000
    const val LIVE_FRAME_JPEG_QUALITY = 70
    const val SCREEN_SETTLED_DEBOUNCE_MS = 300L
    const val A11Y_EVENT_DEBOUNCE_MS = 150L
    const val SETTLE_TIMEOUT_MS = 4_000L
    const val SCREENSHOT_MIN_INTERVAL_MS = 1_100L
    const val LIVE_VIEW_IDLE_STOP_MS = 5 * 60 * 1_000L
    const val APP_RAM_BUDGET_MB = 300

    // --- Phase 5c Goal-Driven Agent Loop Limits ---
    const val MAX_AGENT_STEPS = 25
    const val MAX_AGENT_FAILURES = 3
    const val MAX_AUTONOMOUS_STEPS = 25
    const val MAX_SUBGOAL_STEPS = 15
    const val MAX_TASK_SECONDS = 240
    const val SUBGOAL_TIMEOUT_MS = 45_000L
    const val NON_UI_SUBGOAL_TIMEOUT_MS = 5_000L
    const val STALL_UNCHANGED_STEPS = 2
    const val STALL_SUBGOAL_STEPS = 6
    const val NO_PROGRESS_REPLAN_STEPS = 2
    const val NO_PROGRESS_ASK_STEPS = 3
    const val LOOP_REPEAT_LIMIT = 3
    const val VERIFY_RETRY_LIMIT = 2
    const val TASK_TRACE_MAX_COUNT = 20

    // --- Memory Layer Limits ---
    const val WORKING_MEMORY_TURNS = 10
    const val WORKING_MEMORY_IDLE_MS = 10 * 60 * 1_000L
    const val MEMORY_MAX_INJECTED_FACTS = 8
    const val MEMORY_MAX_INJECTED_EPISODES = 3
    const val MEMORY_TOKEN_BUDGET = 400

    // --- Logging ---
    const val DEBUG_LOG_MAX_EVENTS = 200
    const val DEBUG_LOG_FILE_NAME = "kairos.log"
    const val DEBUG_LOG_MAX_FILE_BYTES = 512 * 1024L
}
