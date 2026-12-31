package com.kairos.agent.brain

import android.content.Context
import android.content.SharedPreferences
import com.kairos.agent.device.UiSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class VoiceMacro(
    val id: String,
    val triggerPhrase: String,
    val steps: List<String>
)

/**
 * Persistent zero-LLM Voice Macro bundles (e.g. "study mode", "bedtime", "gaming mode").
 * Runs chained ShizukuPresetRegistry commands directly with zero cloud calls.
 * Also provides fast screen-diff hashing so autonomous loops spot stuck screens immediately.
 */
class VoiceMacroStore(context: Context? = null) {
    private val prefs: SharedPreferences? =
        context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _macros = MutableStateFlow(loadMacros())
    val macros: StateFlow<List<VoiceMacro>> = _macros.asStateFlow()

    fun findMatch(rawInput: String): VoiceMacro? {
        val norm = rawInput.trim().lowercase().trimEnd('.', '!', '?')
        return _macros.value.firstOrNull { macro ->
            val trig = macro.triggerPhrase.trim().lowercase()
            norm == trig || norm == "run $trig" || norm == "enable $trig" || norm == "start $trig"
        }
    }

    fun addOrUpdate(triggerPhrase: String, steps: List<String>): VoiceMacro? {
        val cleanTrigger = triggerPhrase.trim().lowercase()
        val cleanSteps = steps.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleanTrigger.isEmpty() || cleanSteps.isEmpty()) return null
        val id = cleanTrigger.replace(Regex("[^a-z0-9]+"), "_").trim('_').ifBlank { "macro_${System.currentTimeMillis()}" }
        val macro = VoiceMacro(id = id, triggerPhrase = cleanTrigger, steps = cleanSteps)
        val updated = _macros.value.filterNot { it.id == id } + macro
        _macros.value = updated
        persist(updated)
        return macro
    }

    fun delete(id: String) {
        val updated = _macros.value.filterNot { it.id == id }
        _macros.value = updated
        persist(updated)
    }

    private fun loadMacros(): List<VoiceMacro> {
        val raw = prefs?.getString(KEY_MACROS, null) ?: return defaultMacros()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    val trigger = o.optString("trigger")
                    val stepsArr = o.optJSONArray("steps") ?: continue
                    val steps = buildList {
                        for (j in 0 until stepsArr.length()) {
                            stepsArr.optString(j).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                        }
                    }
                    if (trigger.isNotBlank() && steps.isNotEmpty()) {
                        add(VoiceMacro(id, trigger, steps))
                    }
                }
            }.ifEmpty { defaultMacros() }
        }.getOrElse { defaultMacros() }
    }

    private fun persist(list: List<VoiceMacro>) {
        val p = prefs ?: return
        val arr = JSONArray()
        list.forEach { m ->
            val stepsArr = JSONArray()
            m.steps.forEach { stepsArr.put(it) }
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("trigger", m.triggerPhrase)
                    .put("steps", stepsArr)
            )
        }
        p.edit().putString(KEY_MACROS, arr.toString()).apply()
    }

    companion object {
        const val PREFS_NAME = "kairos_voice_macros"
        private const val KEY_MACROS = "macros_json"

        fun defaultMacros(): List<VoiceMacro> = listOf(
            VoiceMacro(
                id = "study_mode",
                triggerPhrase = "study mode",
                steps = listOf("wifi on", "volume down", "volume down")
            ),
            VoiceMacro(
                id = "bedtime",
                triggerPhrase = "bedtime",
                steps = listOf("hotspot off", "wifi off", "lock screen")
            ),
            VoiceMacro(
                id = "gaming_mode",
                triggerPhrase = "gaming mode",
                steps = listOf("wifi on", "volume up")
            )
        )

        /** Lightweight structural hash to detect unchanged/stuck screens after an autonomous action. */
        fun computeTreeHash(snapshot: UiSnapshot?): Int {
            if (snapshot == null) return 0
            var h = 17
            h = 31 * h + snapshot.packageName.hashCode()
            h = 31 * h + snapshot.windowTitle.hashCode()
            h = 31 * h + snapshot.scrollSignature.hashCode()
            h = 31 * h + snapshot.nodes.size
            snapshot.nodes.take(25).forEach { n ->
                h = 31 * h + n.label.take(20).hashCode()
            }
            return h
        }
    }
}
