package com.kairos.agent.core

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AuditLogEntry(
    val timestamp: String,
    val rawStt: String,
    val route: String,
    val toolOrRoute: String,
    val targetApp: String,
    val result: String,
    val error: String = ""
) {
    fun toPipeLine(): String = listOf(
        clean(timestamp),
        clean(rawStt),
        clean(route),
        clean(toolOrRoute),
        clean(targetApp),
        clean(result),
        clean(error)
    ).joinToString(" | ")

    fun toSpokenSummary(): String {
        val outcome = if (error.isNotBlank()) "failed: $error" else result.ifBlank { "completed" }
        val appPart = if (targetApp.isNotBlank() && targetApp != "-") " in $targetApp" else ""
        return "Last action: $toolOrRoute$appPart, $outcome."
    }

    private fun clean(s: String): String = s.replace("|", "/").replace("\n", " ").trim().ifBlank { "-" }

    companion object {
        fun fromPipeLine(line: String): AuditLogEntry? {
            val parts = line.split("|").map { it.trim() }
            if (parts.size < 6) return null
            return AuditLogEntry(
                timestamp = parts[0],
                rawStt = parts[1],
                route = parts[2],
                toolOrRoute = parts[3],
                targetApp = parts[4],
                result = parts[5],
                error = parts.getOrElse(6) { "" }.let { if (it == "-") "" else it }
            )
        }
    }
}

/**
 * Thread-safe 20-entry ring buffer stored in SharedPreferences.
 * Entry format: timestamp | rawStt | route | toolOrRoute | targetApp | result | error
 */
class ActionAuditLog(context: Context? = null) {
    private val prefs: SharedPreferences? = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val buffer = ArrayDeque<AuditLogEntry>(MAX_ENTRIES)
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    init {
        loadFromPrefs()
    }

    fun record(
        rawStt: String,
        route: String,
        toolOrRoute: String,
        targetApp: String = "-",
        result: String = "ok",
        error: String = ""
    ): AuditLogEntry {
        val entry = AuditLogEntry(
            timestamp = synchronized(fmt) { fmt.format(Date()) },
            rawStt = PrivacyScreenGuard.redactForLog(rawStt).take(120),
            route = route.take(40),
            toolOrRoute = toolOrRoute.take(80),
            targetApp = targetApp.ifBlank { "-" }.take(40),
            result = PrivacyScreenGuard.redactForLog(result).take(120),
            error = PrivacyScreenGuard.redactForLog(error).take(120)
        )
        synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            saveToPrefsLocked()
        }
        return entry
    }

    fun latest(): AuditLogEntry? = synchronized(lock) { buffer.lastOrNull() }

    fun allEntries(): List<AuditLogEntry> = synchronized(lock) { buffer.toList() }

    fun latestSpokenSummary(language: String = "en"): String {
        val last = latest() ?: return if (language == "ml") {
            "ഇതുവരെ പ്രവർത്തനങ്ങളൊന്നും രേഖപ്പെടുത്തിയിട്ടില്ല."
        } else {
            "No actions recorded yet."
        }
        return if (language == "ml") {
            val status = if (last.error.isNotBlank()) "പിശക്: ${last.error}" else last.result
            "അവസാന പ്രവർത്തനം: ${last.toolOrRoute}. $status."
        } else {
            last.toSpokenSummary()
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            prefs?.edit()?.remove(KEY_ENTRIES)?.apply()
        }
    }

    private fun loadFromPrefs() {
        val raw = prefs?.getString(KEY_ENTRIES, null) ?: return
        synchronized(lock) {
            runCatching {
                val arr = JSONArray(raw)
                buffer.clear()
                for (i in 0 until arr.length()) {
                    AuditLogEntry.fromPipeLine(arr.getString(i))?.let {
                        if (buffer.size >= MAX_ENTRIES) buffer.removeFirst()
                        buffer.addLast(it)
                    }
                }
            }
        }
    }

    private fun saveToPrefsLocked() {
        val p = prefs ?: return
        val arr = JSONArray()
        buffer.forEach { arr.put(it.toPipeLine()) }
        p.edit().putString(KEY_ENTRIES, arr.toString()).apply()
    }

    companion object {
        const val MAX_ENTRIES = 200
        private const val PREFS_NAME = "kairos_action_audit_log"
        private const val KEY_ENTRIES = "entries_ring"
    }
}
