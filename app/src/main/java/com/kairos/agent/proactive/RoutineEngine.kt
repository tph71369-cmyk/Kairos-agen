package com.kairos.agent.proactive

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.routinesDataStore: DataStore<Preferences> by preferencesDataStore(name = "kairos_routines")

data class AgentRoutine(
    val id: String,
    val name: String,
    val triggerHour: Int,
    val triggerMinute: Int,
    val command: String,
    val enabled: Boolean = true
)

/**
 * Persists and manages user-defined recurring routines (Good Morning, Focus Mode,
 * nightly DND, smart-home webhooks).
 */
class RoutineEngine(private val context: Context) {

    private val keyJson = stringPreferencesKey("routines_json")

    val routines: Flow<List<AgentRoutine>> = context.routinesDataStore.data.map { prefs ->
        val raw = prefs[keyJson]
        if (raw.isNullOrBlank()) defaultRoutines() else parseRoutines(raw)
    }

    suspend fun saveRoutine(routine: AgentRoutine, current: List<AgentRoutine>) {
        val updated = (current.filterNot { it.id == routine.id } + routine)
            .sortedBy { it.triggerHour * 60 + it.triggerMinute }
        persist(updated)
        if (routine.enabled) {
            RoutineScheduler.scheduleDaily(context, routine)
        } else {
            RoutineScheduler.cancel(context, routine.id)
        }
        DebugLog.info("Routines", "Saved routine \"${routine.name}\" (${routine.triggerHour}:${"%02d".format(routine.triggerMinute)})")
    }

    suspend fun toggleRoutine(id: String, enabled: Boolean, current: List<AgentRoutine>) {
        val target = current.firstOrNull { it.id == id } ?: return
        saveRoutine(target.copy(enabled = enabled), current)
    }

    suspend fun deleteRoutine(id: String, current: List<AgentRoutine>) {
        RoutineScheduler.cancel(context, id)
        persist(current.filterNot { it.id == id })
    }

    private suspend fun persist(list: List<AgentRoutine>) {
        val arr = JSONArray()
        list.forEach { r ->
            arr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("name", r.name)
                    .put("hour", r.triggerHour)
                    .put("minute", r.triggerMinute)
                    .put("command", r.command)
                    .put("enabled", r.enabled)
            )
        }
        context.routinesDataStore.edit { it[keyJson] = arr.toString() }
    }

    private fun parseRoutines(raw: String): List<AgentRoutine> = runCatching {
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    AgentRoutine(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        triggerHour = o.optInt("hour", 7),
                        triggerMinute = o.optInt("minute", 30),
                        command = o.optString("command"),
                        enabled = o.optBoolean("enabled", true)
                    )
                )
            }
        }
    }.getOrElse { defaultRoutines() }

    companion object {
        fun defaultRoutines(): List<AgentRoutine> = listOf(
            AgentRoutine(
                id = "good_morning",
                name = "Good Morning Briefing",
                triggerHour = 7,
                triggerMinute = 30,
                command = "good morning",
                enabled = false
            ),
            AgentRoutine(
                id = "focus_mode",
                name = "Focus Mode",
                triggerHour = 9,
                triggerMinute = 0,
                command = "focus mode",
                enabled = false
            ),
            AgentRoutine(
                id = "night_summary",
                name = "End-of-Day Summary",
                triggerHour = 22,
                triggerMinute = 30,
                command = "anything important?",
                enabled = false
            )
        )
    }
}
