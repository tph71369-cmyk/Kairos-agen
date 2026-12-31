package com.kairos.agent.workflow

import android.content.Context
import com.kairos.agent.brain.ToolRiskLevel
import com.kairos.agent.intelligence.LearningEngineStore
import com.kairos.agent.intelligence.PatternCategory
import com.kairos.agent.mission.Mission
import com.kairos.agent.mission.MissionPriority
import com.kairos.agent.mission.MissionStep
import com.kairos.agent.skills.AmbientAudioEngine
import com.kairos.agent.skills.AmbientTrack
import com.kairos.agent.skills.BlockingProfile
import com.kairos.agent.skills.LockdownPolicyEngine
import com.kairos.agent.skills.StudyDnsFirewallService
import com.kairos.agent.skills.StudySessionManager
import com.kairos.agent.tasks.TaskPriority
import com.kairos.agent.tasks.TaskRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class WorkflowStepKind(val label: String) {
    BLOCKING_PROFILE("Blocking Profile"),
    FOCUS_TIMER("Focus Timer"),
    FIREWALL("Study Firewall"),
    AMBIENT_AUDIO("Ambient Audio"),
    CREATE_TASK("Create Task"),
    LOG_PATTERN("Log Learning Pattern")
}

data class WorkflowStep(
    val id: String = UUID.randomUUID().toString(),
    val kind: WorkflowStepKind,
    val label: String,
    val param: String = "",
    val requiresApproval: Boolean = false
)

data class WorkflowTemplate(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val description: String,
    val steps: List<WorkflowStep>,
    val builtIn: Boolean = false,
    val runCount: Int = 0,
    val lastRunAtMs: Long = 0L
)

data class WorkflowRunResult(
    val workflowName: String,
    val completedSteps: List<String>,
    val awaitingApprovalSteps: List<String>,
    val failedSteps: List<String>
)

/**
 * Composable multi-step Workflow Engine reusing existing Study, Firewall, Audio,
 * Task, and Learning Engine subsystems — and able to enqueue any workflow into
 * Stage 2's Mission Control queue.
 */
object WorkflowComposer {
    const val PREFS_NAME = "kairos_workflows"
    private const val KEY_CUSTOM = "custom_workflows_v1"

    val BUILTIN_WORKFLOWS: List<WorkflowTemplate> = listOf(
        WorkflowTemplate(
            id = "wf_deep_study",
            name = "Deep Study Sprint",
            description = "Exam profile → Firewall ON → 45m focus → Brown Noise",
            builtIn = true,
            steps = listOf(
                WorkflowStep("s1", WorkflowStepKind.BLOCKING_PROFILE, "Switch to Exam Mode", "EXAM"),
                WorkflowStep("s2", WorkflowStepKind.FIREWALL, "Enable Study Firewall", "ON"),
                WorkflowStep("s3", WorkflowStepKind.FOCUS_TIMER, "Start 45m focus timer", "45"),
                WorkflowStep("s4", WorkflowStepKind.AMBIENT_AUDIO, "Play Brown Noise", "BROWN_NOISE")
            )
        ),
        WorkflowTemplate(
            id = "wf_revision_wrap",
            name = "Revision Wrap-Up",
            description = "End focus → Stop audio → Log habit",
            builtIn = true,
            steps = listOf(
                WorkflowStep("s1", WorkflowStepKind.FOCUS_TIMER, "Complete active focus", "END"),
                WorkflowStep("s2", WorkflowStepKind.AMBIENT_AUDIO, "Stop ambient audio", "OFF"),
                WorkflowStep("s3", WorkflowStepKind.LOG_PATTERN, "Log completed revision", "Completed structured study wrap-up")
            )
        ),
        WorkflowTemplate(
            id = "wf_morning_launch",
            name = "Morning Launch",
            description = "Reading profile → Create daily review task",
            builtIn = true,
            steps = listOf(
                WorkflowStep("s1", WorkflowStepKind.BLOCKING_PROFILE, "Switch to Reading Mode", "READING"),
                WorkflowStep("s2", WorkflowStepKind.CREATE_TASK, "Add morning review task", "Review top 3 priorities today")
            )
        )
    )

    private val _workflows = MutableStateFlow(BUILTIN_WORKFLOWS)
    val workflows: StateFlow<List<WorkflowTemplate>> = _workflows.asStateFlow()

    @Volatile
    private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CUSTOM, null)
        val custom = raw?.let { parseWorkflows(it) }.orEmpty()
        _workflows.value = BUILTIN_WORKFLOWS + custom
        loaded = true
    }

    fun invalidateCache() {
        loaded = false
        _workflows.value = BUILTIN_WORKFLOWS
    }

    fun saveCustomWorkflow(context: Context, template: WorkflowTemplate): WorkflowTemplate {
        load(context)
        val clean = template.copy(
            name = template.name.trim().take(80).ifBlank { "Custom Workflow" },
            description = template.description.trim().take(180),
            builtIn = false
        )
        val custom = _workflows.value.filterNot { it.builtIn || it.id == clean.id }
        _workflows.value = BUILTIN_WORKFLOWS + listOf(clean) + custom
        persistCustom(context)
        return clean
    }

    fun deleteCustomWorkflow(context: Context, id: String): Boolean {
        load(context)
        val before = _workflows.value
        val next = before.filterNot { !it.builtIn && it.id == id }
        if (next.size == before.size) return false
        _workflows.value = next
        persistCustom(context)
        return true
    }

    fun runWorkflow(
        context: Context,
        template: WorkflowTemplate,
        approvedStepIds: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis()
    ): WorkflowRunResult {
        load(context)
        val completed = mutableListOf<String>()
        val awaiting = mutableListOf<String>()
        val failed = mutableListOf<String>()

        template.steps.forEach { step ->
            if (step.requiresApproval && step.id !in approvedStepIds) {
                awaiting += step.label
                return@forEach
            }
            val ok = executeStep(context, step)
            if (ok) completed += step.label else failed += step.label
        }

        if (!template.builtIn && completed.isNotEmpty()) {
            _workflows.value = _workflows.value.map { wf ->
                if (wf.id == template.id) wf.copy(runCount = wf.runCount + 1, lastRunAtMs = nowMs) else wf
            }
            persistCustom(context)
        }

        return WorkflowRunResult(
            workflowName = template.name,
            completedSteps = completed,
            awaitingApprovalSteps = awaiting,
            failedSteps = failed
        )
    }

    /** Converts any composed workflow into a Stage 2 Mission Control mission (DAG chain). */
    fun toMission(template: WorkflowTemplate): Mission {
        var prevId: String? = null
        val missionSteps = template.steps.mapIndexed { idx, step ->
            val sid = "wf_${idx + 1}"
            val ms = MissionStep(
                id = sid,
                title = step.label,
                toolName = "workflow.${step.kind.name.lowercase()}",
                argsJson = JSONObject().put("param", step.param).toString(),
                riskLevel = if (step.requiresApproval) ToolRiskLevel.HIGH else ToolRiskLevel.LOW,
                dependsOnStepIds = if (prevId != null) listOf(prevId!!) else emptyList()
            )
            prevId = sid
            ms
        }
        return Mission(
            title = template.name,
            goal = template.description.ifBlank { "Run workflow ${template.name}" },
            priority = MissionPriority.NORMAL,
            steps = missionSteps
        )
    }

    fun exportJson(context: Context): JSONObject {
        load(context)
        val custom = _workflows.value.filterNot { it.builtIn }
        return JSONObject().put("workflows", encodeWorkflows(custom))
    }

    fun importJson(context: Context, obj: JSONObject) {
        val custom = obj.optJSONArray("workflows")?.let { decodeWorkflows(it) }.orEmpty()
        _workflows.value = BUILTIN_WORKFLOWS + custom
        loaded = true
        persistCustom(context)
    }

    fun hasPersistedData(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).contains(KEY_CUSTOM)

    private fun executeStep(context: Context, step: WorkflowStep): Boolean = runCatching {
        when (step.kind) {
            WorkflowStepKind.BLOCKING_PROFILE -> {
                val profile = runCatching { BlockingProfile.valueOf(step.param.uppercase()) }
                    .getOrDefault(BlockingProfile.CUSTOM)
                LockdownPolicyEngine.applyBlockingProfile(context, profile)
            }
            WorkflowStepKind.FOCUS_TIMER -> {
                if (step.param.equals("END", ignoreCase = true)) {
                    StudySessionManager.endSession(context, completed = false)
                } else {
                    val mins = step.param.toIntOrNull()?.coerceIn(5, 180) ?: 25
                    StudySessionManager.startFocus(context, minutes = mins, activateBlocker = true)
                }
            }
            WorkflowStepKind.FIREWALL -> {
                if (step.param.equals("OFF", ignoreCase = true)) {
                    StudyDnsFirewallService.stop(context)
                } else {
                    StudyDnsFirewallService.start(context)
                }
            }
            WorkflowStepKind.AMBIENT_AUDIO -> {
                if (step.param.equals("OFF", ignoreCase = true)) {
                    AmbientAudioEngine.stop()
                } else {
                    val track = runCatching { AmbientTrack.valueOf(step.param.uppercase()) }
                        .getOrDefault(AmbientTrack.BROWN_NOISE)
                    AmbientAudioEngine.start(track)
                }
            }
            WorkflowStepKind.CREATE_TASK -> {
                TaskRepository.getInstance(context).addTask(
                    title = step.param.ifBlank { step.label },
                    notes = "Created by workflow",
                    priority = TaskPriority.MEDIUM
                )
            }
            WorkflowStepKind.LOG_PATTERN -> {
                LearningEngineStore.recordObservation(
                    context = context,
                    category = PatternCategory.STUDY_HABIT,
                    summary = step.param.ifBlank { step.label },
                    source = "workflow"
                )
            }
        }
        true
    }.getOrDefault(false)

    private fun persistCustom(context: Context) {
        val custom = _workflows.value.filterNot { it.builtIn }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM, encodeWorkflows(custom).toString())
            .apply()
    }

    private fun encodeWorkflows(list: List<WorkflowTemplate>): JSONArray = JSONArray().apply {
        list.forEach { wf ->
            put(
                JSONObject().apply {
                    put("id", wf.id)
                    put("name", wf.name)
                    put("description", wf.description)
                    put("runCount", wf.runCount)
                    put("lastRunAtMs", wf.lastRunAtMs)
                    put(
                        "steps",
                        JSONArray().apply {
                            wf.steps.forEach { s ->
                                put(
                                    JSONObject()
                                        .put("id", s.id)
                                        .put("kind", s.kind.name)
                                        .put("label", s.label)
                                        .put("param", s.param)
                                        .put("requiresApproval", s.requiresApproval)
                                )
                            }
                        }
                    )
                }
            )
        }
    }

    private fun decodeWorkflows(arr: JSONArray): List<WorkflowTemplate> = buildList {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            if (name.isEmpty()) continue
            val sArr = o.optJSONArray("steps") ?: JSONArray()
            val steps = buildList {
                for (j in 0 until sArr.length()) {
                    val so = sArr.optJSONObject(j) ?: continue
                    val kind = runCatching {
                        WorkflowStepKind.valueOf(so.optString("kind", WorkflowStepKind.CREATE_TASK.name))
                    }.getOrDefault(WorkflowStepKind.CREATE_TASK)
                    add(
                        WorkflowStep(
                            id = so.optString("id").ifBlank { UUID.randomUUID().toString() },
                            kind = kind,
                            label = so.optString("label", kind.label),
                            param = so.optString("param"),
                            requiresApproval = so.optBoolean("requiresApproval", false)
                        )
                    )
                }
            }
            if (steps.isEmpty()) continue
            add(
                WorkflowTemplate(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    name = name,
                    description = o.optString("description"),
                    steps = steps,
                    builtIn = false,
                    runCount = o.optInt("runCount", 0),
                    lastRunAtMs = o.optLong("lastRunAtMs", 0L)
                )
            )
        }
    }

    private fun parseWorkflows(raw: String): List<WorkflowTemplate>? =
        runCatching { decodeWorkflows(JSONArray(raw)) }.getOrNull()
}
