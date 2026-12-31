package com.kairos.agent.planner

import android.content.Context
import com.kairos.agent.files.FileAssistantEngine
import com.kairos.agent.intelligence.DecisionJournalStore
import com.kairos.agent.mission.MissionStore
import com.kairos.agent.skills.StudyIntelligenceEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class WorkspaceCheckpoint(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val taskTitle: String = "",
    val noteSnippet: String = "",
    val fileUri: String = "",
    val fileName: String = "",
    val wikiSlug: String = "",
    val routeHint: String = "",
    val activeMinutes: Int = 0,
    val savedAtMs: Long = System.currentTimeMillis()
)

data class ResumeBriefing(
    val headline: String,
    val nextStep: String,
    val activeFileName: String = "",
    val activeMissionTitle: String = "",
    val dueDecisionTitle: String = "",
    val checkpoint: WorkspaceCheckpoint? = null
)

/**
 * Richer "Where Was I?" checkpoint tracker that keeps a rolling history of
 * context snapshots in its own SharedPreferences store (`kairos_workspace_resume`)
 * while staying synchronized with [StudyIntelligenceEngine.saveWorkspaceSnapshot].
 */
object WorkspaceResumeEngine {
    const val PREFS_NAME = "kairos_workspace_resume"
    private const val KEY_CHECKPOINTS = "checkpoints_v1"
    private const val MAX_CHECKPOINTS = 12

    private val _checkpoints = MutableStateFlow<List<WorkspaceCheckpoint>>(emptyList())
    val checkpoints: StateFlow<List<WorkspaceCheckpoint>> = _checkpoints.asStateFlow()

    @Volatile
    private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CHECKPOINTS, null)
        _checkpoints.value = raw?.let { parseCheckpoints(it) }.orEmpty()
        loaded = true
    }

    fun invalidateCache() {
        loaded = false
        _checkpoints.value = emptyList()
    }

    fun saveCheckpoint(
        context: Context,
        label: String,
        taskTitle: String = "",
        noteSnippet: String = "",
        fileUri: String = "",
        fileName: String = "",
        wikiSlug: String = "",
        routeHint: String = "",
        activeMinutes: Int = 0,
        nowMs: Long = System.currentTimeMillis()
    ): WorkspaceCheckpoint {
        load(context)
        val cleanLabel = label.trim().take(100).ifBlank { taskTitle.trim().take(100).ifBlank { "Study Checkpoint" } }
        val cp = WorkspaceCheckpoint(
            label = cleanLabel,
            taskTitle = taskTitle.trim().take(120),
            noteSnippet = noteSnippet.trim().take(280),
            fileUri = fileUri.trim(),
            fileName = fileName.trim().take(100),
            wikiSlug = wikiSlug.trim().take(64),
            routeHint = routeHint.trim().take(40),
            activeMinutes = activeMinutes.coerceAtLeast(0),
            savedAtMs = nowMs
        )
        _checkpoints.value = (listOf(cp) + _checkpoints.value).take(MAX_CHECKPOINTS)
        persist(context)

        // Keep legacy WorkspaceSnapshot in sync for briefings & existing callers.
        if (cp.taskTitle.isNotBlank() || cp.noteSnippet.isNotBlank()) {
            StudyIntelligenceEngine.saveWorkspaceSnapshot(
                context = context,
                taskTitle = cp.taskTitle.ifBlank { cp.label },
                noteSnippet = cp.noteSnippet,
                appPackage = cp.routeHint
            )
        }
        return cp
    }

    fun deleteCheckpoint(context: Context, id: String) {
        load(context)
        _checkpoints.value = _checkpoints.value.filterNot { it.id == id }
        persist(context)
    }

    fun buildResumeBriefing(
        context: Context,
        nowMs: Long = System.currentTimeMillis()
    ): ResumeBriefing {
        load(context)
        val latest = _checkpoints.value.firstOrNull()
        val legacy = StudyIntelligenceEngine.loadWorkspaceSnapshot(context)
        val recentFile = runCatching { FileAssistantEngine.loadRecentFiles(context).firstOrNull()?.displayName.orEmpty() }.getOrDefault("")
        val activeMission = runCatching {
            MissionStore.load(context).firstOrNull { it.status.isActive() }?.title.orEmpty()
        }.getOrDefault("")
        val dueDecision = runCatching {
            DecisionJournalStore.dueForReview(context, nowMs).firstOrNull()?.title.orEmpty()
        }.getOrDefault("")

        val headline = when {
            latest != null -> latest.label
            legacy.taskTitle.isNotBlank() -> legacy.taskTitle
            activeMission.isNotBlank() -> "Active mission: $activeMission"
            recentFile.isNotBlank() -> "Last opened: $recentFile"
            else -> "Clean slate — ready to start"
        }

        val nextStep = when {
            latest?.noteSnippet?.isNotBlank() == true -> latest.noteSnippet
            legacy.noteSnippet.isNotBlank() -> legacy.noteSnippet
            dueDecision.isNotBlank() -> "Review due decision: $dueDecision"
            recentFile.isNotBlank() -> "Reopen $recentFile or capture a checkpoint."
            else -> "Save a checkpoint anytime so you can resume without losing focus."
        }

        return ResumeBriefing(
            headline = headline,
            nextStep = nextStep,
            activeFileName = latest?.fileName?.ifBlank { recentFile } ?: recentFile,
            activeMissionTitle = activeMission,
            dueDecisionTitle = dueDecision,
            checkpoint = latest
        )
    }

    fun exportJson(context: Context): JSONObject {
        load(context)
        return JSONObject().put("checkpoints", encodeCheckpoints(_checkpoints.value))
    }

    fun importJson(context: Context, obj: JSONObject) {
        _checkpoints.value = obj.optJSONArray("checkpoints")?.let { decodeCheckpoints(it) }.orEmpty().take(MAX_CHECKPOINTS)
        loaded = true
        persist(context)
    }

    fun hasPersistedData(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).contains(KEY_CHECKPOINTS)

    private fun persist(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CHECKPOINTS, encodeCheckpoints(_checkpoints.value).toString())
            .apply()
    }

    private fun encodeCheckpoints(list: List<WorkspaceCheckpoint>): JSONArray = JSONArray().apply {
        list.take(MAX_CHECKPOINTS).forEach { cp ->
            put(
                JSONObject().apply {
                    put("id", cp.id)
                    put("label", cp.label)
                    put("taskTitle", cp.taskTitle)
                    put("noteSnippet", cp.noteSnippet)
                    put("fileUri", cp.fileUri)
                    put("fileName", cp.fileName)
                    put("wikiSlug", cp.wikiSlug)
                    put("routeHint", cp.routeHint)
                    put("activeMinutes", cp.activeMinutes)
                    put("savedAtMs", cp.savedAtMs)
                }
            )
        }
    }

    private fun decodeCheckpoints(arr: JSONArray): List<WorkspaceCheckpoint> = buildList {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val label = o.optString("label").trim()
            if (label.isEmpty()) continue
            add(
                WorkspaceCheckpoint(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    label = label,
                    taskTitle = o.optString("taskTitle"),
                    noteSnippet = o.optString("noteSnippet"),
                    fileUri = o.optString("fileUri"),
                    fileName = o.optString("fileName"),
                    wikiSlug = o.optString("wikiSlug"),
                    routeHint = o.optString("routeHint"),
                    activeMinutes = o.optInt("activeMinutes", 0).coerceAtLeast(0),
                    savedAtMs = o.optLong("savedAtMs", 0L)
                )
            )
        }
    }

    private fun parseCheckpoints(raw: String): List<WorkspaceCheckpoint>? =
        runCatching { decodeCheckpoints(JSONArray(raw)) }.getOrNull()
}
