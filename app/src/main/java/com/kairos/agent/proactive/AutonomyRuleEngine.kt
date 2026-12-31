package com.kairos.agent.proactive

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.kairos.agent.skills.AmbientAudioEngine
import com.kairos.agent.skills.AmbientTrack
import com.kairos.agent.skills.BlockingProfile
import com.kairos.agent.skills.DistractionMonitor
import com.kairos.agent.skills.LockdownPolicyEngine
import com.kairos.agent.skills.StudyDnsFirewallService
import com.kairos.agent.skills.StudySessionManager
import com.kairos.agent.skills.StudyWellnessEngine
import com.kairos.agent.tasks.TaskRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class AutonomyTier(val label: String) {
    OBSERVE("Observe only"),
    AUTO_SAFE("Auto-execute"),
    APPROVE_1TAP("1-tap approve"),
    PIN_REQUIRED("PIN confirm")
}

enum class AutonomyTriggerType(val label: String) {
    BATTERY_LOW("Battery < 20%"),
    REPEATED_BLOCK("3+ blocked taps"),
    EXAM_SOON("Exam ≤ 5 days"),
    FOCUS_STARTED("Focus started"),
    FOCUS_ENDED("Focus ended")
}

enum class AutonomyActionType(val label: String) {
    POWER_SAVE_NOTE("Throttle background checks"),
    ENABLE_EXAM_MODE("Switch to Exam Mode"),
    ENABLE_READING_MODE("Switch to Reading Mode"),
    START_BROWN_NOISE("Play Brown Noise"),
    STOP_AUDIO("Stop Ambient Audio"),
    START_FIREWALL("Enable Study Firewall"),
    STOP_FIREWALL("Disable Study Firewall"),
    LOG_ONLY("Log suggestion")
}

data class AutonomyRule(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val trigger: AutonomyTriggerType,
    val action: AutonomyActionType,
    val tier: AutonomyTier = AutonomyTier.AUTO_SAFE,
    val enabled: Boolean = true
)

data class AutonomyActionLog(
    val id: String = UUID.randomUUID().toString(),
    val tsMs: Long = System.currentTimeMillis(),
    val ruleName: String,
    val action: AutonomyActionType,
    val tier: AutonomyTier,
    val status: String, // "executed" | "pending_approval" | "undone" | "logged"
    val detail: String,
    val undoProfilePrev: String = ""
)

data class MacroProtocol(
    val id: String,
    val name: String,
    val summary: String,
    val actions: List<String>
)

data class PowerAutopilotState(
    val batteryPercent: Int = 100,
    val isCharging: Boolean = false,
    val temperatureC: Float = 28f,
    val throttleActive: Boolean = false,
    val reason: String = "Normal performance"
)

/**
 * Complete self-driven Autonomy Engine:
 * - IF -> THEN rules with 4-tier approval policy
 * - Multi-step Macro Protocols (Lecture Mode, Exam Sprint, Stand Down)
 * - Reversible action timeline with one-tap Undo
 * - Battery & thermal autopilot
 */
object AutonomyRuleEngine {
    private const val PREFS = "kairos_autonomy_engine"
    private const val KEY_RULES = "rules_json"
    private const val KEY_LOGS = "logs_json"
    private const val MAX_LOGS = 40

    val DEFAULT_RULES = listOf(
        AutonomyRule("r_batt", "Low-Battery Autopilot", AutonomyTriggerType.BATTERY_LOW, AutonomyActionType.POWER_SAVE_NOTE, AutonomyTier.AUTO_SAFE, true),
        AutonomyRule("r_exam", "Exam Week Escalation", AutonomyTriggerType.EXAM_SOON, AutonomyActionType.ENABLE_EXAM_MODE, AutonomyTier.APPROVE_1TAP, true),
        AutonomyRule("r_focus_audio", "Deep Focus Soundscape", AutonomyTriggerType.FOCUS_STARTED, AutonomyActionType.START_BROWN_NOISE, AutonomyTier.AUTO_SAFE, false),
        AutonomyRule("r_focus_end", "Silence Audio After Focus", AutonomyTriggerType.FOCUS_ENDED, AutonomyActionType.STOP_AUDIO, AutonomyTier.AUTO_SAFE, true),
        AutonomyRule("r_repeat_block", "Drift Guard Firewall", AutonomyTriggerType.REPEATED_BLOCK, AutonomyActionType.START_FIREWALL, AutonomyTier.APPROVE_1TAP, true)
    )

    val BUILTIN_PROTOCOLS = listOf(
        MacroProtocol(
            id = "exam_sprint",
            name = "Exam Sprint",
            summary = "Exam Mode blocker • 45m focus • Brown Noise • Firewall",
            actions = listOf("exam_mode", "focus_45", "brown_noise", "firewall_on")
        ),
        MacroProtocol(
            id = "lecture_mode",
            name = "Lecture Mode",
            summary = "Reading Mode • Silence audio • Focus 60m",
            actions = listOf("reading_mode", "audio_off", "focus_60")
        ),
        MacroProtocol(
            id = "stand_down",
            name = "Stand Down",
            summary = "Stop focus & audio • Disable firewall • Reschedule tasks",
            actions = listOf("focus_end", "audio_off", "firewall_off", "reschedule")
        )
    )

    private val _rules = MutableStateFlow<List<AutonomyRule>>(DEFAULT_RULES)
    val rules: StateFlow<List<AutonomyRule>> = _rules.asStateFlow()

    private val _logs = MutableStateFlow<List<AutonomyActionLog>>(emptyList())
    val logs: StateFlow<List<AutonomyActionLog>> = _logs.asStateFlow()

    private val _power = MutableStateFlow(PowerAutopilotState())
    val power: StateFlow<PowerAutopilotState> = _power.asStateFlow()

    @Volatile private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val rawRules = prefs.getString(KEY_RULES, null)
        _rules.value = if (rawRules.isNullOrBlank()) DEFAULT_RULES else parseRules(rawRules).ifEmpty { DEFAULT_RULES }
        val rawLogs = prefs.getString(KEY_LOGS, null)
        _logs.value = if (rawLogs.isNullOrBlank()) emptyList() else parseLogs(rawLogs)
        loaded = true
    }

    fun invalidateCache() {
        loaded = false
    }

    fun updateRuleTier(context: Context, ruleId: String, tier: AutonomyTier) {
        load(context)
        val next = _rules.value.map { if (it.id == ruleId) it.copy(tier = tier) else it }
        saveRules(context, next)
    }

    fun toggleRule(context: Context, ruleId: String, enabled: Boolean) {
        load(context)
        val next = _rules.value.map { if (it.id == ruleId) it.copy(enabled = enabled) else it }
        saveRules(context, next)
    }

    fun addCustomRule(context: Context, name: String, trigger: AutonomyTriggerType, action: AutonomyActionType, tier: AutonomyTier) {
        load(context)
        val next = listOf(AutonomyRule(name = name.trim().ifBlank { "${trigger.label} → ${action.label}" }, trigger = trigger, action = action, tier = tier)) + _rules.value
        saveRules(context, next)
    }

    /** Evaluates matching enabled rules for a trigger and respects each rule's autonomy tier. */
    fun fireTrigger(context: Context, trigger: AutonomyTriggerType, nowMs: Long = System.currentTimeMillis()): List<AutonomyActionLog> {
        load(context)
        val matched = _rules.value.filter { it.enabled && it.trigger == trigger }
        val emitted = mutableListOf<AutonomyActionLog>()
        for (rule in matched) {
            val prevProfile = LockdownPolicyEngine.loadConfig(context).blockingProfile.name
            val entry = when (rule.tier) {
                AutonomyTier.OBSERVE -> AutonomyActionLog(
                    tsMs = nowMs, ruleName = rule.name, action = rule.action, tier = rule.tier,
                    status = "logged", detail = "Observed ${trigger.label}; no action taken."
                )
                AutonomyTier.APPROVE_1TAP, AutonomyTier.PIN_REQUIRED -> AutonomyActionLog(
                    tsMs = nowMs, ruleName = rule.name, action = rule.action, tier = rule.tier,
                    status = "pending_approval", detail = "Awaiting approval: ${rule.action.label}", undoProfilePrev = prevProfile
                )
                AutonomyTier.AUTO_SAFE -> {
                    val outcome = executeAction(context, rule.action)
                    AutonomyActionLog(
                        tsMs = nowMs, ruleName = rule.name, action = rule.action, tier = rule.tier,
                        status = "executed", detail = outcome, undoProfilePrev = prevProfile
                    )
                }
            }
            emitted.add(entry)
            prependLog(context, entry)
        }
        return emitted
    }

    fun approvePending(context: Context, logId: String): String {
        load(context)
        val item = _logs.value.firstOrNull { it.id == logId && it.status == "pending_approval" } ?: return "No pending action found."
        val outcome = executeAction(context, item.action)
        val updated = _logs.value.map {
            if (it.id == logId) it.copy(status = "executed", detail = outcome) else it
        }
        saveLogs(context, updated)
        return outcome
    }

    fun undoAction(context: Context, logId: String): String {
        load(context)
        val item = _logs.value.firstOrNull { it.id == logId && it.status == "executed" } ?: return "Nothing to undo."
        val msg = when (item.action) {
            AutonomyActionType.ENABLE_EXAM_MODE, AutonomyActionType.ENABLE_READING_MODE -> {
                val restore = runCatching { BlockingProfile.valueOf(item.undoProfilePrev) }.getOrDefault(BlockingProfile.CUSTOM)
                LockdownPolicyEngine.applyBlockingProfile(context, restore)
                "Restored blocking profile to ${restore.label}."
            }
            AutonomyActionType.START_BROWN_NOISE -> {
                AmbientAudioEngine.stop()
                "Stopped ambient audio."
            }
            AutonomyActionType.START_FIREWALL -> {
                StudyDnsFirewallService.stop(context)
                "Stopped Study Firewall."
            }
            else -> "Marked as undone."
        }
        val updated = _logs.value.map {
            if (it.id == logId) it.copy(status = "undone", detail = "Undone: $msg") else it
        }
        saveLogs(context, updated)
        return msg
    }

    fun runProtocol(context: Context, protocolId: String): String {
        val proto = BUILTIN_PROTOCOLS.firstOrNull { it.id == protocolId } ?: return "Protocol not found."
        val done = mutableListOf<String>()
        proto.actions.forEach { step ->
            when (step) {
                "exam_mode" -> {
                    LockdownPolicyEngine.applyBlockingProfile(context, BlockingProfile.EXAM)
                    done.add("Exam Mode")
                }
                "reading_mode" -> {
                    LockdownPolicyEngine.applyBlockingProfile(context, BlockingProfile.READING)
                    done.add("Reading Mode")
                }
                "focus_45" -> {
                    StudySessionManager.startFocus(context, minutes = 45, activateBlocker = true)
                    done.add("45m focus")
                }
                "focus_60" -> {
                    StudySessionManager.startFocus(context, minutes = 60, activateBlocker = true)
                    done.add("60m focus")
                }
                "focus_end" -> {
                    StudySessionManager.endSession(context, completed = false)
                    done.add("Session ended")
                }
                "brown_noise" -> {
                    AmbientAudioEngine.start(AmbientTrack.BROWN_NOISE)
                    done.add("Brown Noise")
                }
                "audio_off" -> {
                    AmbientAudioEngine.stop()
                    done.add("Audio off")
                }
                "firewall_on" -> {
                    StudyDnsFirewallService.start(context)
                    done.add("Firewall ON")
                }
                "firewall_off" -> {
                    StudyDnsFirewallService.stop(context)
                    done.add("Firewall OFF")
                }
                "reschedule" -> {
                    val moved = TaskRepository.getInstance(context).rescheduleUnfinishedToToday()
                    done.add("Rescheduled $moved")
                }
            }
        }
        val summary = "${proto.name}: ${done.joinToString(" • ")}"
        prependLog(
            context,
            AutonomyActionLog(
                ruleName = proto.name,
                action = AutonomyActionType.LOG_ONLY,
                tier = AutonomyTier.AUTO_SAFE,
                status = "executed",
                detail = summary
            )
        )
        return summary
    }

    /** Evaluates tablet battery/thermal state to throttle background gesture polling when needed. */
    fun refreshPowerState(context: Context): PowerAutopilotState {
        val intent = runCatching {
            context.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) ?: 100
        val scale = (intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100).coerceAtLeast(1)
        val pct = ((level * 100f) / scale).toInt().coerceIn(0, 100)
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val tempC = (intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 280) ?: 280) / 10f
        val state = evaluatePowerPolicy(pct, charging, tempC)
        _power.value = state
        return state
    }

    fun evaluatePowerPolicy(batteryPct: Int, isCharging: Boolean, tempC: Float): PowerAutopilotState {
        val throttle = (!isCharging && batteryPct <= 20) || tempC >= 41f
        val reason = when {
            tempC >= 41f -> "Warm device (${tempC}°C) — throttling background checks"
            !isCharging && batteryPct <= 20 -> "Low battery (${batteryPct}%) — power-save polling active"
            else -> "Normal (${batteryPct}% • ${tempC}°C)"
        }
        return PowerAutopilotState(batteryPct, isCharging, tempC, throttle, reason)
    }

    private fun executeAction(context: Context, action: AutonomyActionType): String = when (action) {
        AutonomyActionType.POWER_SAVE_NOTE -> {
            val p = refreshPowerState(context)
            p.reason
        }
        AutonomyActionType.ENABLE_EXAM_MODE -> {
            LockdownPolicyEngine.applyBlockingProfile(context, BlockingProfile.EXAM)
            "Switched to Exam Mode."
        }
        AutonomyActionType.ENABLE_READING_MODE -> {
            LockdownPolicyEngine.applyBlockingProfile(context, BlockingProfile.READING)
            "Switched to Reading Mode."
        }
        AutonomyActionType.START_BROWN_NOISE -> {
            AmbientAudioEngine.start(AmbientTrack.BROWN_NOISE)
            "Started Brown Noise focus audio."
        }
        AutonomyActionType.STOP_AUDIO -> {
            AmbientAudioEngine.stop()
            "Stopped ambient audio."
        }
        AutonomyActionType.START_FIREWALL -> {
            StudyDnsFirewallService.start(context)
            "Enabled on-device Study Firewall."
        }
        AutonomyActionType.STOP_FIREWALL -> {
            StudyDnsFirewallService.stop(context)
            "Disabled Study Firewall."
        }
        AutonomyActionType.LOG_ONLY -> "Logged event."
    }

    private fun saveRules(context: Context, next: List<AutonomyRule>) {
        _rules.value = next
        val arr = JSONArray()
        next.forEach { r ->
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("name", r.name)
                    .put("trigger", r.trigger.name)
                    .put("action", r.action.name)
                    .put("tier", r.tier.name)
                    .put("enabled", r.enabled)
            )
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_RULES, arr.toString()).apply()
    }

    private fun prependLog(context: Context, entry: AutonomyActionLog) {
        val next = (listOf(entry) + _logs.value).take(MAX_LOGS)
        saveLogs(context, next)
    }

    private fun saveLogs(context: Context, next: List<AutonomyActionLog>) {
        _logs.value = next
        val arr = JSONArray()
        next.forEach { l ->
            arr.put(
                JSONObject()
                    .put("id", l.id)
                    .put("ts", l.tsMs)
                    .put("rule", l.ruleName)
                    .put("action", l.action.name)
                    .put("tier", l.tier.name)
                    .put("status", l.status)
                    .put("detail", l.detail)
                    .put("undoPrev", l.undoProfilePrev)
            )
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_LOGS, arr.toString()).apply()
    }

    private fun parseRules(raw: String): List<AutonomyRule> = runCatching {
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    AutonomyRule(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        name = o.optString("name", "Rule"),
                        trigger = runCatching { AutonomyTriggerType.valueOf(o.optString("trigger")) }.getOrDefault(AutonomyTriggerType.FOCUS_STARTED),
                        action = runCatching { AutonomyActionType.valueOf(o.optString("action")) }.getOrDefault(AutonomyActionType.LOG_ONLY),
                        tier = runCatching { AutonomyTier.valueOf(o.optString("tier")) }.getOrDefault(AutonomyTier.AUTO_SAFE),
                        enabled = o.optBoolean("enabled", true)
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun parseLogs(raw: String): List<AutonomyActionLog> = runCatching {
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    AutonomyActionLog(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        tsMs = o.optLong("ts", 0L),
                        ruleName = o.optString("rule", ""),
                        action = runCatching { AutonomyActionType.valueOf(o.optString("action")) }.getOrDefault(AutonomyActionType.LOG_ONLY),
                        tier = runCatching { AutonomyTier.valueOf(o.optString("tier")) }.getOrDefault(AutonomyTier.OBSERVE),
                        status = o.optString("status", "logged"),
                        detail = o.optString("detail", ""),
                        undoProfilePrev = o.optString("undoPrev", "")
                    )
                )
            }
        }
    }.getOrDefault(emptyList())
}
