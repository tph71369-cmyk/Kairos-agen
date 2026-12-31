package com.kairos.agent.mission

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent Mission Control store backed by its own dedicated SharedPreferences bucket.
 * Intentionally does NOT modify or migrate any existing Kairos preference stores.
 */
object MissionStore {
    const val PREFS_NAME = "kairos_missions"
    const val KEY_MISSIONS_JSON = "missions_v1"
    private const val MAX_MISSIONS = 60

    private val lock = Any()
    @Volatile private var loaded = false
    private val _missions = MutableStateFlow<List<Mission>>(emptyList())
    val missions: StateFlow<List<Mission>> = _missions.asStateFlow()

    fun load(context: Context): List<Mission> {
        synchronized(lock) {
            if (loaded) return _missions.value
            val raw = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_MISSIONS_JSON, null)
            val parsed = if (raw.isNullOrBlank()) emptyList() else parseList(raw)
            _missions.value = parsed.sortedByDescending { it.updatedAtMs }
            loaded = true
            return _missions.value
        }
    }

    fun getById(context: Context, missionId: String): Mission? =
        load(context).firstOrNull { it.id == missionId }

    fun upsert(context: Context, mission: Mission): Mission {
        synchronized(lock) {
            val current = load(context)
            val stamped = mission.copy(updatedAtMs = System.currentTimeMillis())
            val next = (listOf(stamped) + current.filterNot { it.id == stamped.id })
                .sortedByDescending { it.updatedAtMs }
                .take(MAX_MISSIONS)
            persistLocked(context, next)
            return stamped
        }
    }

    fun updateMission(
        context: Context,
        missionId: String,
        transform: (Mission) -> Mission
    ): Mission? {
        synchronized(lock) {
            val current = load(context)
            val existing = current.firstOrNull { it.id == missionId } ?: return null
            val updated = transform(existing).copy(updatedAtMs = System.currentTimeMillis())
            val next = (listOf(updated) + current.filterNot { it.id == missionId })
                .sortedByDescending { it.updatedAtMs }
                .take(MAX_MISSIONS)
            persistLocked(context, next)
            return updated
        }
    }

    fun delete(context: Context, missionId: String): Boolean {
        synchronized(lock) {
            val current = load(context)
            val next = current.filterNot { it.id == missionId }
            if (next.size == current.size) return false
            persistLocked(context, next)
            return true
        }
    }

    fun exportJsonArray(context: Context): JSONArray {
        val arr = JSONArray()
        load(context).forEach { arr.put(it.toJson()) }
        return arr
    }

    fun importJsonArray(context: Context, array: JSONArray): Int {
        synchronized(lock) {
            val imported = buildList {
                for (i in 0 until array.length()) {
                    array.optJSONObject(i)?.let { obj ->
                        runCatching { Mission.fromJson(obj) }.getOrNull()?.let { add(it) }
                    }
                }
            }
            val merged = (imported + load(context))
                .associateBy { it.id }
                .values
                .sortedByDescending { it.updatedAtMs }
                .take(MAX_MISSIONS)
            persistLocked(context, merged)
            return imported.size
        }
    }

    fun invalidateCache() {
        synchronized(lock) {
            loaded = false
            _missions.value = emptyList()
        }
    }

    private fun persistLocked(context: Context, list: List<Mission>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MISSIONS_JSON, arr.toString())
            .apply()
        _missions.value = list
        loaded = true
    }

    private fun parseList(raw: String): List<Mission> = runCatching {
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { obj ->
                    runCatching { add(Mission.fromJson(obj)) }
                }
            }
        }
    }.getOrDefault(emptyList())
}
