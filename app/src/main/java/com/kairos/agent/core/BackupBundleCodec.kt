package com.kairos.agent.core

import android.content.Context
import com.kairos.agent.brain.VoiceMacroStore
import com.kairos.agent.files.VisualQaEngine
import com.kairos.agent.intelligence.DecisionJournalStore
import com.kairos.agent.intelligence.LearningEngineStore
import com.kairos.agent.intelligence.PermissionDriftTracker
import com.kairos.agent.planner.WorkspaceResumeEngine
import com.kairos.agent.proactive.AutonomyRuleEngine
import com.kairos.agent.research.ResearchBriefEngine
import com.kairos.agent.skills.NightShieldManager
import com.kairos.agent.workflow.WorkflowComposer
import com.kairos.agent.skills.NotificationTriageEngine
import com.kairos.agent.skills.PersonalMovieProtocol
import com.kairos.agent.skills.StudyDnsFirewallService
import com.kairos.agent.skills.WebsitePolicyStore
import org.json.JSONArray
import org.json.JSONObject

data class BackupRestoreSummary(
    val formatVersion: Int,
    val sectionsRestored: List<String>
)

/**
 * Backward-compatible, versioned JSON backup codec (`version = 2`) covering all
 * previously omitted feature stores WITHOUT migrating or deleting any existing
 * SharedPreferences files.
 *
 * v1 backups (missing any of the new keys) restore cleanly without error.
 */
object BackupBundleCodec {
    const val FORMAT_NAME = "kairos-full-backup"
    const val CURRENT_VERSION = 2

    private const val KEY_WEBSITE_POLICY = "website_policy"
    private const val KEY_NIGHT_SHIELD = "night_shield"
    private const val KEY_TOMORROW_PLAN = "tomorrow_plan"
    private const val KEY_MOVIE_PROTOCOL = "personal_movie_protocol"
    private const val KEY_MEDICATION_ROUTINE = "medication_routine"
    private const val KEY_AUTONOMY_ENGINE = "autonomy_engine"
    private const val KEY_VOICE_MACROS = "voice_macros"
    private const val KEY_CONVERSATION_CONTEXT = "conversation_context"
    private const val KEY_MISSIONS = "missions"
    private const val KEY_NOTIFICATION_TRIAGE = "notification_triage"
    private const val KEY_LEARNING_ENGINE = "learning_engine"
    private const val KEY_DECISION_JOURNAL = "decision_journal"
    private const val KEY_RESEARCH_BRIEFS = "research_briefs"
    private const val KEY_WORKFLOWS = "workflows"
    private const val KEY_WORKSPACE_CHECKPOINTS = "workspace_checkpoints"
    private const val KEY_VISUAL_QA_HISTORY = "visual_qa_history"
    private const val KEY_PERMISSION_DRIFT = "permission_drift"

    fun enrichBackup(context: Context, root: JSONObject): JSONObject {
        val appCtx = context.applicationContext
        root.put("format", FORMAT_NAME)
        root.put("version", CURRENT_VERSION)

        readJsonObjectPref(appCtx, "kairos_website_policy", "policy_v1")?.let {
            root.put(KEY_WEBSITE_POLICY, it)
        } ?: runCatching {
            root.put(KEY_WEBSITE_POLICY, JSONObject(WebsitePolicyStore.exportJson(appCtx)))
        }
        readJsonObjectPref(appCtx, "kairos_night_shield", "night_shield_cfg_v1")?.let {
            root.put(KEY_NIGHT_SHIELD, it)
        }
        readJsonObjectPref(appCtx, "kairos_tomorrow_plan", "plan_v1")?.let {
            root.put(KEY_TOMORROW_PLAN, it)
        }
        readJsonObjectPref(appCtx, "kairos_personal_movie_protocol", "movie_state_v1")?.let {
            root.put(KEY_MOVIE_PROTOCOL, it)
        }
        readJsonObjectPref(appCtx, "kairos_medication_routine", "med_routine_v1")?.let {
            root.put(KEY_MEDICATION_ROUTINE, it)
        }
        exportAutonomyEngine(appCtx)?.let {
            root.put(KEY_AUTONOMY_ENGINE, it)
        }
        readJsonArrayPref(appCtx, VoiceMacroStore.PREFS_NAME, "macros_json")?.let {
            root.put(KEY_VOICE_MACROS, it)
        }
        readJsonObjectPref(appCtx, "kairos_conversation_context", "active_history_v1")?.let {
            root.put(KEY_CONVERSATION_CONTEXT, it)
        }
        val missionsArr = com.kairos.agent.mission.MissionStore.exportJsonArray(appCtx)
        if (missionsArr.length() > 0) {
            root.put(KEY_MISSIONS, missionsArr)
        }
        if (NotificationTriageEngine.hasPersistedData(appCtx) || NotificationTriageEngine.digest.value.isNotEmpty()) {
            root.put(KEY_NOTIFICATION_TRIAGE, NotificationTriageEngine.exportJson(appCtx))
        }
        if (LearningEngineStore.hasPersistedData(appCtx) || LearningEngineStore.patterns.value.isNotEmpty()) {
            root.put(KEY_LEARNING_ENGINE, LearningEngineStore.exportJson(appCtx))
        }
        if (DecisionJournalStore.hasPersistedData(appCtx) || DecisionJournalStore.entries.value.isNotEmpty()) {
            root.put(KEY_DECISION_JOURNAL, DecisionJournalStore.exportJson(appCtx))
        }
        if (ResearchBriefEngine.hasPersistedData(appCtx) || ResearchBriefEngine.briefs.value.isNotEmpty()) {
            root.put(KEY_RESEARCH_BRIEFS, ResearchBriefEngine.exportJson(appCtx))
        }
        if (WorkflowComposer.hasPersistedData(appCtx)) {
            root.put(KEY_WORKFLOWS, WorkflowComposer.exportJson(appCtx))
        }
        if (WorkspaceResumeEngine.hasPersistedData(appCtx) || WorkspaceResumeEngine.checkpoints.value.isNotEmpty()) {
            root.put(KEY_WORKSPACE_CHECKPOINTS, WorkspaceResumeEngine.exportJson(appCtx))
        }
        if (VisualQaEngine.hasPersistedHistory(appCtx) || VisualQaEngine.history.value.isNotEmpty()) {
            root.put(KEY_VISUAL_QA_HISTORY, VisualQaEngine.exportJson(appCtx))
        }
        if (PermissionDriftTracker.hasPersistedData(appCtx) || PermissionDriftTracker.events.value.isNotEmpty()) {
            root.put(KEY_PERMISSION_DRIFT, PermissionDriftTracker.exportJson(appCtx))
        }
        return root
    }

    fun restoreExtensions(context: Context, root: JSONObject): BackupRestoreSummary {
        val appCtx = context.applicationContext
        val version = root.optInt("version", 1)
        val restored = mutableListOf<String>()

        root.optJSONObject(KEY_WEBSITE_POLICY)?.let { obj ->
            val ok = WebsitePolicyStore.importJson(appCtx, obj.toString()).isSuccess
            if (!ok) {
                writeStringPref(appCtx, "kairos_website_policy", "policy_v1", obj.toString())
                WebsitePolicyStore.invalidateCache()
            }
            restored += "website policy"
        }

        root.optJSONObject(KEY_NIGHT_SHIELD)?.let { obj ->
            writeStringPref(appCtx, "kairos_night_shield", "night_shield_cfg_v1", obj.toString())
            NightShieldManager.invalidateCache()
            restored += "night shield"
        }

        root.optJSONObject(KEY_TOMORROW_PLAN)?.let { obj ->
            writeStringPref(appCtx, "kairos_tomorrow_plan", "plan_v1", obj.toString())
            restored += "tomorrow plan"
        }

        root.optJSONObject(KEY_MOVIE_PROTOCOL)?.let { obj ->
            writeStringPref(appCtx, "kairos_personal_movie_protocol", "movie_state_v1", obj.toString())
            PersonalMovieProtocol.invalidateCache()
            restored += "movie protocol"
        }

        root.optJSONObject(KEY_MEDICATION_ROUTINE)?.let { obj ->
            writeStringPref(appCtx, "kairos_medication_routine", "med_routine_v1", obj.toString())
            restored += "medication routine"
        }

        root.optJSONObject(KEY_AUTONOMY_ENGINE)?.let { obj ->
            val prefs = appCtx.getSharedPreferences("kairos_autonomy_engine", Context.MODE_PRIVATE).edit()
            obj.optJSONArray("rules")?.let { prefs.putString("rules_json", it.toString()) }
            obj.optJSONArray("logs")?.let { prefs.putString("logs_json", it.toString()) }
            prefs.apply()
            AutonomyRuleEngine.invalidateCache()
            AutonomyRuleEngine.load(appCtx)
            restored += "autonomy rules"
        }

        root.optJSONArray(KEY_VOICE_MACROS)?.let { arr ->
            writeStringPref(appCtx, VoiceMacroStore.PREFS_NAME, "macros_json", arr.toString())
            restored += "voice macros"
        }

        root.optJSONObject(KEY_CONVERSATION_CONTEXT)?.let { obj ->
            writeStringPref(appCtx, "kairos_conversation_context", "active_history_v1", obj.toString())
            restored += "conversation history"
        }

        root.optJSONArray(KEY_MISSIONS)?.let { arr ->
            val count = com.kairos.agent.mission.MissionStore.importJsonArray(appCtx, arr)
            if (count > 0) restored += "missions"
        }

        root.optJSONObject(KEY_NOTIFICATION_TRIAGE)?.let { obj ->
            NotificationTriageEngine.importJson(appCtx, obj)
            restored += "notification triage"
        }

        root.optJSONObject(KEY_LEARNING_ENGINE)?.let { obj ->
            LearningEngineStore.importJson(appCtx, obj)
            restored += "learning engine"
        }

        root.optJSONObject(KEY_DECISION_JOURNAL)?.let { obj ->
            DecisionJournalStore.importJson(appCtx, obj)
            restored += "decision journal"
        }

        root.optJSONObject(KEY_RESEARCH_BRIEFS)?.let { obj ->
            ResearchBriefEngine.importJson(appCtx, obj)
            restored += "research briefs"
        }

        root.optJSONObject(KEY_WORKFLOWS)?.let { obj ->
            WorkflowComposer.importJson(appCtx, obj)
            restored += "workflows"
        }

        root.optJSONObject(KEY_WORKSPACE_CHECKPOINTS)?.let { obj ->
            WorkspaceResumeEngine.importJson(appCtx, obj)
            restored += "workspace checkpoints"
        }

        root.optJSONObject(KEY_VISUAL_QA_HISTORY)?.let { obj ->
            VisualQaEngine.importJson(appCtx, obj)
            restored += "visual qa history"
        }

        root.optJSONObject(KEY_PERMISSION_DRIFT)?.let { obj ->
            PermissionDriftTracker.importJson(appCtx, obj)
            restored += "permission drift history"
        }

        // Sync live DNS firewall snapshot if either policy or movie protocol changed.
        if ("website policy" in restored || "movie protocol" in restored) {
            runCatching {
                val policy = WebsitePolicyStore.load(appCtx)
                val tempAllow = PersonalMovieProtocol.activeAllowedDownloadDomain(appCtx)
                    ?.let { setOf(it) } ?: emptySet()
                StudyDnsFirewallService.applyPolicySnapshot(policy, tempAllow)
            }
        }

        return BackupRestoreSummary(formatVersion = version, sectionsRestored = restored)
    }

    private fun exportAutonomyEngine(context: Context): JSONObject? {
        val prefs = context.getSharedPreferences("kairos_autonomy_engine", Context.MODE_PRIVATE)
        val rawRules = prefs.getString("rules_json", null)
        val rawLogs = prefs.getString("logs_json", null)
        if (rawRules.isNullOrBlank() && rawLogs.isNullOrBlank()) return null
        return JSONObject().apply {
            if (!rawRules.isNullOrBlank()) {
                runCatching { put("rules", JSONArray(rawRules)) }
            }
            if (!rawLogs.isNullOrBlank()) {
                runCatching { put("logs", JSONArray(rawLogs)) }
            }
        }
    }

    private fun readJsonObjectPref(context: Context, prefsName: String, key: String): JSONObject? {
        val raw = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .getString(key, null) ?: return null
        if (raw.isBlank()) return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    private fun readJsonArrayPref(context: Context, prefsName: String, key: String): JSONArray? {
        val raw = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .getString(key, null) ?: return null
        if (raw.isBlank()) return null
        return runCatching { JSONArray(raw) }.getOrNull()
    }

    private fun writeStringPref(context: Context, prefsName: String, key: String, value: String) {
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .putString(key, value)
            .apply()
    }
}
