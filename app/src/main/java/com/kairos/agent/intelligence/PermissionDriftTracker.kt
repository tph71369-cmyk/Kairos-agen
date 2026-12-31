package com.kairos.agent.intelligence

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class PermissionChangeKind(val label: String) {
    GRANTED("Granted"),
    REVOKED("Revoked"),
    ENABLED("Enabled"),
    DISABLED("Disabled"),
    SERVICE_CHANGED("Service Changed"),
    SETTING_CHANGED("Setting Changed")
}

data class PermissionChangeEvent(
    val id: String = UUID.randomUUID().toString(),
    val targetId: String,
    val targetName: String,
    val kind: PermissionChangeKind,
    val previousState: String,
    val currentState: String,
    val unusual: Boolean,
    val reason: String,
    val detectedAtMs: Long = System.currentTimeMillis()
)

data class PermissionDriftReport(
    val isBaselineInitialized: Boolean,
    val lastCheckedAtMs: Long,
    val newChanges: List<PermissionChangeEvent>,
    val totalHistoryCount: Int,
    val unusualChangeCount: Int
)

/**
 * Tracks permission, special-access, service-binding, and local-only mode changes
 * between read-only PrivacySentinel snapshots.
 *
 * Never modifies or revokes Android permissions. Stores only coarse state labels
 * (e.g., "Granted", "Disabled", "Active") locally in SharedPreferences.
 */
object PermissionDriftTracker {
    const val PREFS_NAME = "kairos_permission_drift"
    private const val KEY_BASELINE = "baseline_v1"
    private const val KEY_EVENTS = "events_v1"
    private const val KEY_LAST_CHECK = "last_check_ms"
    private const val MAX_EVENTS = 120

    private val SENSITIVE_IDS = setOf(
        "perm_mic",
        "perm_cam",
        "perm_location",
        "perm_a11y",
        "perm_overlay",
        "perm_usage",
        "perm_notif_listener",
        "perm_vpn",
        "perm_sms",
        "perm_call",
        "setting_local_only"
    )

    private val _events = MutableStateFlow<List<PermissionChangeEvent>>(emptyList())
    val events: StateFlow<List<PermissionChangeEvent>> = _events.asStateFlow()

    private val _lastCheckedMs = MutableStateFlow(0L)
    val lastCheckedMs: StateFlow<Long> = _lastCheckedMs.asStateFlow()

    @Volatile
    private var loaded = false

    @Volatile
    private var baseline: Map<String, Pair<String, String>> = emptyMap() // id -> (name, state)

    fun load(context: Context) {
        if (loaded) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        baseline = prefs.getString(KEY_BASELINE, null)?.let { decodeBaseline(it) }.orEmpty()
        _events.value = prefs.getString(KEY_EVENTS, null)?.let { decodeEvents(it) }.orEmpty()
        _lastCheckedMs.value = prefs.getLong(KEY_LAST_CHECK, 0L)
        loaded = true
    }

    fun invalidateCache() {
        loaded = false
        baseline = emptyMap()
        _events.value = emptyList()
        _lastCheckedMs.value = 0L
    }

    /**
     * Compares [snapshot] against the stored baseline, records any state transitions,
     * and updates the stored baseline.
     */
    fun recordSnapshot(
        context: Context,
        snapshot: PrivacySentinelSnapshot
    ): PermissionDriftReport {
        load(context)
        val currentMap = buildStateMap(snapshot)
        val nowMs = snapshot.checkedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        val wasInitialized = baseline.isNotEmpty()
        val detected = if (wasInitialized) {
            diffStates(previous = baseline, current = currentMap, nowMs = nowMs)
        } else {
            emptyList()
        }

        baseline = currentMap
        _lastCheckedMs.value = nowMs
        if (detected.isNotEmpty()) {
            _events.value = (detected + _events.value).take(MAX_EVENTS)
        }
        persist(context)

        return PermissionDriftReport(
            isBaselineInitialized = wasInitialized,
            lastCheckedAtMs = nowMs,
            newChanges = detected,
            totalHistoryCount = _events.value.size,
            unusualChangeCount = _events.value.count { it.unusual }
        )
    }

    fun clearHistory(context: Context) {
        load(context)
        _events.value = emptyList()
        persist(context)
    }

    fun diffStates(
        previous: Map<String, Pair<String, String>>,
        current: Map<String, Pair<String, String>>,
        nowMs: Long = System.currentTimeMillis()
    ): List<PermissionChangeEvent> = buildList {
        for ((id, curPair) in current) {
            val prevPair = previous[id] ?: continue
            val prevState = prevPair.second
            val curState = curPair.second
            if (prevState == curState) continue

            val (kind, unusual, reason) = classifyTransition(id, curPair.first, prevState, curState)
            add(
                PermissionChangeEvent(
                    targetId = id,
                    targetName = curPair.first,
                    kind = kind,
                    previousState = prevState,
                    currentState = curState,
                    unusual = unusual,
                    reason = reason,
                    detectedAtMs = nowMs
                )
            )
        }
    }

    private fun classifyTransition(
        id: String,
        name: String,
        prevState: String,
        curState: String
    ): Triple<PermissionChangeKind, Boolean, String> {
        if (id == "setting_local_only") {
            val turnedOff = prevState == "ON" && curState == "OFF"
            return Triple(
                PermissionChangeKind.SETTING_CHANGED,
                turnedOff,
                if (turnedOff) {
                    "Local-Only Mode was turned OFF; cloud AI requests may now leave the device when triggered."
                } else {
                    "Local-Only Mode changed from $prevState to $curState."
                }
            )
        }
        if (id.startsWith("svc_")) {
            val unexpectedActive = curState == "Active" && prevState == "Restricted by Android"
            return Triple(
                PermissionChangeKind.SERVICE_CHANGED,
                unexpectedActive,
                "$name service state changed from $prevState to $curState."
            )
        }
        val kind = when {
            curState == "Granted" -> PermissionChangeKind.GRANTED
            prevState == "Granted" && curState == "Denied" -> PermissionChangeKind.REVOKED
            curState == "Enabled" -> PermissionChangeKind.ENABLED
            prevState == "Enabled" && curState == "Disabled" -> PermissionChangeKind.DISABLED
            else -> PermissionChangeKind.SETTING_CHANGED
        }
        val isSensitive = id in SENSITIVE_IDS ||
            id.contains("accessibility") ||
            id.contains("overlay") ||
            id.contains("usage") ||
            id.contains("notification_listener") ||
            id.contains("microphone") ||
            id.contains("camera") ||
            id.contains("vpn")
        val unusual = isSensitive && (kind == PermissionChangeKind.GRANTED ||
            kind == PermissionChangeKind.ENABLED ||
            kind == PermissionChangeKind.REVOKED ||
            kind == PermissionChangeKind.DISABLED)
        val reason = if (unusual) {
            "Sensitive access '$name' changed from $prevState to $curState. Verify this change was intentional."
        } else {
            "$name changed from $prevState to $curState."
        }
        return Triple(kind, unusual, reason)
    }

    private fun buildStateMap(snapshot: PrivacySentinelSnapshot): Map<String, Pair<String, String>> {
        val map = linkedMapOf<String, Pair<String, String>>()
        snapshot.permissions.forEach { perm ->
            map["perm_${perm.id}"] = perm.name to perm.state.label
        }
        snapshot.services.forEach { svc ->
            map["svc_${svc.id}"] = svc.name to svc.state.label
        }
        map["setting_local_only"] = "Local-Only Mode" to (if (snapshot.localOnlyModeEnabled) "ON" else "OFF")
        return map
    }

    fun exportJson(context: Context): JSONObject {
        load(context)
        return JSONObject().apply {
            put("lastCheckedMs", _lastCheckedMs.value)
            put("baseline", encodeBaseline(baseline))
            put("events", encodeEvents(_events.value))
        }
    }

    fun importJson(context: Context, obj: JSONObject) {
        baseline = obj.optJSONObject("baseline")?.let { decodeBaselineObj(it) }.orEmpty()
        _events.value = obj.optJSONArray("events")?.let { decodeEvents(it.toString()) }.orEmpty().take(MAX_EVENTS)
        _lastCheckedMs.value = obj.optLong("lastCheckedMs", 0L)
        loaded = true
        persist(context)
    }

    fun hasPersistedData(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.contains(KEY_BASELINE) || prefs.contains(KEY_EVENTS)
    }

    private fun persist(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BASELINE, encodeBaseline(baseline).toString())
            .putString(KEY_EVENTS, encodeEvents(_events.value).toString())
            .putLong(KEY_LAST_CHECK, _lastCheckedMs.value)
            .apply()
    }

    private fun encodeBaseline(map: Map<String, Pair<String, String>>): JSONObject = JSONObject().apply {
        map.forEach { (id, pair) ->
            put(id, JSONObject().put("n", pair.first).put("s", pair.second))
        }
    }

    private fun decodeBaseline(raw: String): Map<String, Pair<String, String>>? =
        runCatching { decodeBaselineObj(JSONObject(raw)) }.getOrNull()

    private fun decodeBaselineObj(obj: JSONObject): Map<String, Pair<String, String>> {
        val out = linkedMapOf<String, Pair<String, String>>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val entry = obj.optJSONObject(k) ?: continue
            val name = entry.optString("n").ifBlank { k }
            val state = entry.optString("s")
            if (state.isNotBlank()) out[k] = name to state
        }
        return out
    }

    private fun encodeEvents(list: List<PermissionChangeEvent>): JSONArray = JSONArray().apply {
        list.take(MAX_EVENTS).forEach { e ->
            put(
                JSONObject().apply {
                    put("id", e.id)
                    put("targetId", e.targetId)
                    put("targetName", e.targetName)
                    put("kind", e.kind.name)
                    put("previousState", e.previousState)
                    put("currentState", e.currentState)
                    put("unusual", e.unusual)
                    put("reason", e.reason)
                    put("detectedAtMs", e.detectedAtMs)
                }
            )
        }
    }

    private fun decodeEvents(raw: String): List<PermissionChangeEvent>? = runCatching {
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val targetName = o.optString("targetName").trim()
                if (targetName.isEmpty()) continue
                val kind = runCatching {
                    PermissionChangeKind.valueOf(o.optString("kind", PermissionChangeKind.SETTING_CHANGED.name))
                }.getOrDefault(PermissionChangeKind.SETTING_CHANGED)
                add(
                    PermissionChangeEvent(
                        id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                        targetId = o.optString("targetId", targetName),
                        targetName = targetName,
                        kind = kind,
                        previousState = o.optString("previousState"),
                        currentState = o.optString("currentState"),
                        unusual = o.optBoolean("unusual", false),
                        reason = o.optString("reason"),
                        detectedAtMs = o.optLong("detectedAtMs", 0L)
                    )
                )
            }
        }
    }.getOrNull()
}
