package com.kairos.agent.skills

import android.content.Context
import org.json.JSONObject

enum class HandGestureType(val label: String, val actionLabel: String) {
    // Existing 11 gestures (preserved)
    OPEN_PALM("Open Palm", "Pause / resume study timer"),
    V_SIGN("V Sign", "Open assistant"),
    PINCH("Pinch", "Take & save screenshot"),
    FIST("Fist", "Start focus session"),
    THUMBS_UP("Thumbs Up", "Complete current task"),
    THUMBS_DOWN("Thumbs Down", "I'm stuck assistance"),
    POINTING("Pointing Finger", "Show current task"),
    SWIPE_LEFT("Swipe Left", "Next task"),
    SWIPE_RIGHT("Swipe Right", "Previous task"),
    BOTH_HANDS_RAISED("Both Hands Raised", "Start break"),
    SCISSOR("Scissor", "Take & save screenshot"),

    // New hand gestures (zero extra ML models)
    OK_SIGN("OK Sign", "Confirm / accept action"),
    SHAKA("Shaka / Rock", "Toggle ambient focus audio"),
    THREE_FINGERS("Three Fingers", "Start 45m deep focus"),
    FOUR_FINGERS("Four Fingers", "Read current task aloud"),
    WAVE("Wave", "Dismiss overlay / cancel"),
    TWO_HAND_CROSS("Crossed Hands", "Activate lockdown"),
    PALM_PUSH("Palm Push Forward", "Silence audio & TTS"),
    SWIPE_UP("Swipe Up", "Volume up / scroll up"),
    SWIPE_DOWN("Swipe Down", "Volume down / scroll down"),
    SNAP("Finger Snap", "Start voice listening"),
    PINCH_SCROLL_UP("Pinch Drag Up", "Scroll PDF / page up"),
    PINCH_SCROLL_DOWN("Pinch Drag Down", "Scroll PDF / page down")
}

enum class EyeGestureType(val label: String, val actionLabel: String) {
    // Existing 6 gestures (preserved)
    DOUBLE_BLINK("Double Blink", "Take & save screenshot"),
    LONG_BLINK("Long Blink", "Pause / resume study timer"),
    LOOK_LEFT("Look Left", "Previous task"),
    LOOK_RIGHT("Look Right", "Next task"),
    LOOK_UP("Look Up", "Open assistant"),
    LOOK_DOWN("Look Down", "Show current task"),

    // New eye, blink & head/face gestures (zero extra ML models)
    TRIPLE_BLINK("Triple Blink", "Emergency stop / cancel"),
    LEFT_WINK("Left Wink", "Scroll page up"),
    RIGHT_WINK("Right Wink", "Scroll page down"),
    HEAD_NOD("Head Nod", "Confirm / complete task"),
    HEAD_SHAKE("Head Shake", "Dismiss / skip suggestion"),
    HEAD_TILT_LEFT("Head Tilt Left", "Previous task / card"),
    HEAD_TILT_RIGHT("Head Tilt Right", "Next task / card"),
    EYEBROW_RAISE("Eyebrow Raise", "Trigger AI tutor hint"),
    YAWN("Yawn / Mouth Open", "Suggest water & stretch break")
}

/** Actions any gesture can be rebound to via custom mapping or per-app profiles. */
enum class GestureActionType(val label: String) {
    DEFAULT("Default for gesture"),
    NONE("Disabled (do nothing)"),
    TAKE_SCREENSHOT("Take & save screenshot"),
    START_FOCUS_25("Start 25m focus session"),
    START_FOCUS_45("Start 45m deep focus"),
    PAUSE_RESUME("Pause / resume timer"),
    START_BREAK("Start 5m break"),
    COMPLETE_TASK("Complete current task"),
    NEXT_TASK("Next task"),
    PREV_TASK("Previous task"),
    SHOW_TASK("Show current task"),
    READ_TASK_ALOUD("Read current task aloud"),
    STUCK_HINT("I'm stuck hint"),
    OPEN_ASSISTANT("Open assistant overlay"),
    DISMISS_OVERLAY("Dismiss / cancel"),
    LISTEN_VOICE("Start voice listening"),
    SCROLL_UP("Scroll page up"),
    SCROLL_DOWN("Scroll page down"),
    VOLUME_UP("Volume up"),
    VOLUME_DOWN("Volume down"),
    MEDIA_PLAY_PAUSE("Media play / pause"),
    MUTE_AUDIO("Silence audio & TTS"),
    TOGGLE_AMBIENT("Toggle ambient focus audio"),
    ACTIVATE_LOCKDOWN("Activate app lockdown"),
    EMERGENCY_STOP("Emergency stop"),
    EXPLAIN_SCREENSHOT("Screenshot + AI explain"),
    QUIZ_ME("Quiz me on current task")
}

enum class GestureProfile(val label: String) {
    AUTO_BY_APP("Auto (by foreground app)"),
    STUDY("Study Mode"),
    MEDIA("Media Player Mode"),
    PDF_READER("PDF / Reading Mode")
}

data class GestureSettings(
    val handGesturesEnabled: Boolean = true,
    val eyeGesturesEnabled: Boolean = true,
    val handMinConfidence: Float = 0.45f,
    val eyeBlinkSensitivity: Float = 0.55f,
    val eyeGazeSensitivity: Float = 0.48f,
    val gestureCooldownMs: Long = 1_800L,
    val holdDebounceMs: Long = 220L,
    val gazeNeutralOffsetX: Float = 0f,
    val gazeNeutralOffsetY: Float = 0f,
    val enabledHandGestures: Set<HandGestureType> = DEFAULT_ENABLED_HAND,
    val enabledEyeGestures: Set<EyeGestureType> = DEFAULT_ENABLED_EYE,
    val profile: GestureProfile = GestureProfile.AUTO_BY_APP,
    val customHandActions: Map<HandGestureType, GestureActionType> = emptyMap(),
    val customEyeActions: Map<EyeGestureType, GestureActionType> = emptyMap()
) {
    companion object {
        val DEFAULT_ENABLED_HAND: Set<HandGestureType> = HandGestureType.entries.toSet()

        // Winks are optional and OFF by default to prevent accidental triggers during normal blinking.
        val DEFAULT_ENABLED_EYE: Set<EyeGestureType> = EyeGestureType.entries
            .filterNot { it == EyeGestureType.LEFT_WINK || it == EyeGestureType.RIGHT_WINK }
            .toSet()
    }
}

object GestureConfigStore {
    private const val PREFS_NAME = "kairos_gesture_config"
    private const val KEY_JSON = "gesture_settings_json"

    @Volatile private var cachedSettings: GestureSettings? = null
    @Volatile private var cacheKey: String = ""

    fun load(context: Context): GestureSettings {
        val appCtx = context.applicationContext
        val key = "${appCtx.packageName}:${System.identityHashCode(appCtx)}"
        cachedSettings?.let { if (cacheKey == key) return it }
        val raw = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_JSON, null)
        val loaded = if (raw == null) GestureSettings() else runCatching { fromJson(JSONObject(raw)) }.getOrDefault(GestureSettings())
        cachedSettings = loaded
        cacheKey = key
        return loaded
    }

    fun save(context: Context, settings: GestureSettings) {
        val appCtx = context.applicationContext
        cachedSettings = settings
        cacheKey = "${appCtx.packageName}:${System.identityHashCode(appCtx)}"
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_JSON, toJson(settings).toString())
            .apply()
    }

    fun invalidateCache() {
        cachedSettings = null
        cacheKey = ""
    }

    fun toJson(s: GestureSettings): JSONObject = JSONObject().apply {
        put("handGesturesEnabled", s.handGesturesEnabled)
        put("eyeGesturesEnabled", s.eyeGesturesEnabled)
        put("handMinConfidence", s.handMinConfidence.toDouble())
        put("eyeBlinkSensitivity", s.eyeBlinkSensitivity.toDouble())
        put("eyeGazeSensitivity", s.eyeGazeSensitivity.toDouble())
        put("gestureCooldownMs", s.gestureCooldownMs)
        put("holdDebounceMs", s.holdDebounceMs)
        put("gazeNeutralOffsetX", s.gazeNeutralOffsetX.toDouble())
        put("gazeNeutralOffsetY", s.gazeNeutralOffsetY.toDouble())
        put("enabledHandGestures", s.enabledHandGestures.joinToString(",") { it.name })
        put("enabledEyeGestures", s.enabledEyeGestures.joinToString(",") { it.name })
        put("profile", s.profile.name)
        val handMapObj = JSONObject()
        s.customHandActions.forEach { (k, v) -> handMapObj.put(k.name, v.name) }
        put("customHandActions", handMapObj)
        val eyeMapObj = JSONObject()
        s.customEyeActions.forEach { (k, v) -> eyeMapObj.put(k.name, v.name) }
        put("customEyeActions", eyeMapObj)
    }

    fun fromJson(obj: JSONObject): GestureSettings {
        val handRaw = obj.optString(
            "enabledHandGestures",
            GestureSettings.DEFAULT_ENABLED_HAND.joinToString(",") { it.name }
        )
        val eyeRaw = obj.optString(
            "enabledEyeGestures",
            GestureSettings.DEFAULT_ENABLED_EYE.joinToString(",") { it.name }
        )
        val handSet = handRaw.split(",")
            .mapNotNull { name -> HandGestureType.entries.firstOrNull { it.name == name.trim() } }
            .toSet()
        val eyeSet = eyeRaw.split(",")
            .mapNotNull { name -> EyeGestureType.entries.firstOrNull { it.name == name.trim() } }
            .toSet()
        val profile = runCatching { GestureProfile.valueOf(obj.optString("profile", GestureProfile.AUTO_BY_APP.name)) }
            .getOrDefault(GestureProfile.AUTO_BY_APP)

        val handMap = mutableMapOf<HandGestureType, GestureActionType>()
        obj.optJSONObject("customHandActions")?.let { hm ->
            hm.keys().forEach { k ->
                val g = HandGestureType.entries.firstOrNull { it.name == k }
                val a = GestureActionType.entries.firstOrNull { it.name == hm.optString(k) }
                if (g != null && a != null && a != GestureActionType.DEFAULT) handMap[g] = a
            }
        }
        val eyeMap = mutableMapOf<EyeGestureType, GestureActionType>()
        obj.optJSONObject("customEyeActions")?.let { em ->
            em.keys().forEach { k ->
                val g = EyeGestureType.entries.firstOrNull { it.name == k }
                val a = GestureActionType.entries.firstOrNull { it.name == em.optString(k) }
                if (g != null && a != null && a != GestureActionType.DEFAULT) eyeMap[g] = a
            }
        }

        return GestureSettings(
            handGesturesEnabled = obj.optBoolean("handGesturesEnabled", true),
            eyeGesturesEnabled = obj.optBoolean("eyeGesturesEnabled", true),
            handMinConfidence = obj.optDouble("handMinConfidence", 0.45).toFloat().coerceIn(0.2f, 0.9f),
            eyeBlinkSensitivity = obj.optDouble("eyeBlinkSensitivity", 0.55).toFloat().coerceIn(0.2f, 0.9f),
            eyeGazeSensitivity = obj.optDouble("eyeGazeSensitivity", 0.48).toFloat().coerceIn(0.2f, 0.9f),
            gestureCooldownMs = obj.optLong("gestureCooldownMs", 1_800L).coerceIn(500L, 6_000L),
            holdDebounceMs = obj.optLong("holdDebounceMs", 220L).coerceIn(80L, 800L),
            gazeNeutralOffsetX = obj.optDouble("gazeNeutralOffsetX", 0.0).toFloat().coerceIn(-0.4f, 0.4f),
            gazeNeutralOffsetY = obj.optDouble("gazeNeutralOffsetY", 0.0).toFloat().coerceIn(-0.4f, 0.4f),
            enabledHandGestures = handSet,
            enabledEyeGestures = eyeSet,
            profile = profile,
            customHandActions = handMap,
            customEyeActions = eyeMap
        )
    }
}
