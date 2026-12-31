package com.kairos.agent.mission

import android.content.Context
import com.kairos.agent.brain.AgentAction
import com.kairos.agent.brain.ToolMetadataCatalog
import com.kairos.agent.brain.ToolRiskLevel
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.PersonalIntelligenceState
import org.json.JSONObject

data class MissionStepExecutionResult(
    val ok: Boolean,
    val summary: String,
    val retryable: Boolean = false
)

enum class MissionExecutionOutcome {
    COMPLETED,
    WAITING_APPROVAL,
    PAUSED,
    CANCELLED,
    RETRYABLE_FAILURE,
    FAILED
}

typealias MissionStepExecutor = suspend (Context, Mission, MissionStep) -> MissionStepExecutionResult

/**
 * Coordinates Mission creation, WorkManager scheduling, DAG dependency execution,
 * HIGH-risk approval gating, checkpointing, pause/resume, and cancellation.
 */
object MissionOrchestrator {

    fun createAndQueueMission(
        context: Context,
        title: String,
        goal: String = "",
        steps: List<MissionStep>,
        priority: MissionPriority = MissionPriority.NORMAL,
        source: String = "manual",
        requiresNetwork: Boolean = false,
        requiresCharging: Boolean = false,
        scheduleBackground: Boolean = true
    ): Mission {
        val cleanSteps = steps.ifEmpty {
            listOf(
                MissionStep(title = "Verify context & prepare", toolName = "refresh_intelligence"),
                MissionStep(title = "Record checkpoint", toolName = "checkpoint")
            )
        }
        val mission = Mission(
            title = title.trim().ifBlank { "Untitled Mission" },
            goal = goal.trim(),
            status = MissionStatus.QUEUED,
            priority = priority,
            source = source,
            requiresNetwork = requiresNetwork,
            requiresCharging = requiresCharging,
            steps = cleanSteps
        )
        val saved = MissionStore.upsert(context, mission)
        if (scheduleBackground) {
            val workId = MissionWorker.enqueueMissionWork(context, saved)
            if (!workId.isNullOrBlank()) {
                return MissionStore.updateMission(context, saved.id) { it.copy(workRequestId = workId) } ?: saved
            }
        }
        return saved
    }

    fun pauseMission(context: Context, missionId: String): Mission? {
        MissionWorker.cancelMissionWork(context, missionId)
        return MissionStore.updateMission(context, missionId) { mission ->
            if (mission.status.isTerminal()) mission
            else mission.copy(
                status = MissionStatus.PAUSED,
                recoveryNote = "Paused by user at step ${mission.completedStepCount()}/${mission.steps.size}."
            )
        }
    }

    fun resumeMission(
        context: Context,
        missionId: String,
        scheduleBackground: Boolean = true
    ): Mission? {
        val updated = MissionStore.updateMission(context, missionId) { mission ->
            if (mission.status.isTerminal()) mission
            else mission.copy(
                status = MissionStatus.QUEUED,
                recoveryNote = "Resumed from checkpoint (${mission.completedStepCount()}/${mission.steps.size})."
            )
        } ?: return null
        if (scheduleBackground && !updated.status.isTerminal()) {
            val workId = MissionWorker.enqueueMissionWork(context, updated)
            if (!workId.isNullOrBlank()) {
                return MissionStore.updateMission(context, updated.id) { it.copy(workRequestId = workId) } ?: updated
            }
        }
        return updated
    }

    fun approvePendingStep(
        context: Context,
        missionId: String,
        stepId: String,
        scheduleBackground: Boolean = false
    ): Mission? {
        val updated = MissionStore.updateMission(context, missionId) { mission ->
            val nextSteps = mission.steps.map { step ->
                if (step.id == stepId) {
                    step.copy(
                        approved = true,
                        status = if (step.status == MissionStepStatus.WAITING_APPROVAL) MissionStepStatus.PENDING else step.status,
                        resultSummary = "Approved by user."
                    )
                } else step
            }
            val stillWaiting = nextSteps.any { it.status == MissionStepStatus.WAITING_APPROVAL }
            mission.copy(
                steps = nextSteps,
                status = if (stillWaiting) MissionStatus.WAITING_APPROVAL else MissionStatus.QUEUED,
                recoveryNote = "Approved step $stepId."
            )
        } ?: return null
        if (scheduleBackground && updated.status == MissionStatus.QUEUED) {
            val workId = MissionWorker.enqueueMissionWork(context, updated)
            if (!workId.isNullOrBlank()) {
                return MissionStore.updateMission(context, updated.id) { it.copy(workRequestId = workId) } ?: updated
            }
        }
        return updated
    }

    fun cancelMission(context: Context, missionId: String): Mission? {
        MissionWorker.cancelMissionWork(context, missionId)
        return MissionStore.updateMission(context, missionId) { mission ->
            if (mission.status == MissionStatus.COMPLETED) mission
            else mission.copy(
                status = MissionStatus.CANCELLED,
                recoveryNote = "Cancelled by user."
            )
        }
    }

    /**
     * Executes runnable DAG steps sequentially, checkpointing after every step.
     * Stops cleanly on PAUSED, CANCELLED, or WAITING_APPROVAL gates.
     */
    suspend fun executeMission(
        context: Context,
        missionId: String,
        stepExecutor: MissionStepExecutor = defaultSafeExecutor()
    ): MissionExecutionOutcome {
        val initial = MissionStore.getById(context, missionId) ?: return MissionExecutionOutcome.FAILED
        when (initial.status) {
            MissionStatus.COMPLETED -> return MissionExecutionOutcome.COMPLETED
            MissionStatus.PAUSED -> return MissionExecutionOutcome.PAUSED
            MissionStatus.CANCELLED -> return MissionExecutionOutcome.CANCELLED
            else -> Unit
        }

        MissionStore.updateMission(context, missionId) { it.copy(status = MissionStatus.RUNNING) }

        while (true) {
            val current = MissionStore.getById(context, missionId) ?: return MissionExecutionOutcome.FAILED
            if (current.status == MissionStatus.PAUSED) return MissionExecutionOutcome.PAUSED
            if (current.status == MissionStatus.CANCELLED) return MissionExecutionOutcome.CANCELLED

            val runnable = current.nextRunnableSteps()
            if (runnable.isEmpty()) {
                return when {
                    current.steps.isEmpty() || current.steps.all { it.status == MissionStepStatus.COMPLETED } -> {
                        val now = System.currentTimeMillis()
                        MissionStore.updateMission(context, missionId) {
                            it.copy(
                                status = MissionStatus.COMPLETED,
                                completedAtMs = now,
                                checkpointIndex = it.steps.size,
                                recoveryNote = "All ${it.steps.size} steps completed."
                            )
                        }
                        MissionExecutionOutcome.COMPLETED
                    }
                    current.hasDeadlockedPendingSteps() || current.steps.any { it.status == MissionStepStatus.FAILED } -> {
                        MissionStore.updateMission(context, missionId) {
                            it.copy(
                                status = MissionStatus.FAILED,
                                recoveryNote = "Stopped because a prerequisite step failed."
                            )
                        }
                        MissionExecutionOutcome.FAILED
                    }
                    else -> {
                        MissionStore.updateMission(context, missionId) {
                            it.copy(
                                status = MissionStatus.FAILED,
                                recoveryNote = "No runnable steps remain (check step dependencies)."
                            )
                        }
                        MissionExecutionOutcome.FAILED
                    }
                }
            }

            val step = runnable.first()
            if (step.needsUserApproval()) {
                MissionStore.updateMission(context, missionId) { mission ->
                    mission.copy(
                        status = MissionStatus.WAITING_APPROVAL,
                        recoveryNote = "Waiting for approval on \"${step.title}\" (${step.riskLevel.name} risk).",
                        steps = mission.steps.map {
                            if (it.id == step.id) it.copy(status = MissionStepStatus.WAITING_APPROVAL) else it
                        }
                    )
                }
                return MissionExecutionOutcome.WAITING_APPROVAL
            }

            val startedMs = System.currentTimeMillis()
            MissionStore.updateMission(context, missionId) { mission ->
                mission.copy(
                    steps = mission.steps.map {
                        if (it.id == step.id) it.copy(status = MissionStepStatus.RUNNING, startedAtMs = startedMs) else it
                    }
                )
            }

            val result = runCatching { stepExecutor(context, current, step) }
                .getOrElse { err ->
                    MissionStepExecutionResult(
                        ok = false,
                        summary = err.message ?: "Unexpected step error",
                        retryable = true
                    )
                }

            val finishedMs = System.currentTimeMillis()
            if (result.ok) {
                MissionStore.updateMission(context, missionId) { mission ->
                    val nextSteps = mission.steps.map {
                        if (it.id == step.id) it.copy(
                            status = MissionStepStatus.COMPLETED,
                            completedAtMs = finishedMs,
                            resultSummary = result.summary
                        ) else it
                    }
                    mission.copy(
                        steps = nextSteps,
                        checkpointIndex = nextSteps.count { it.status == MissionStepStatus.COMPLETED }
                    )
                }
            } else {
                val nextRetry = step.retryCount + 1
                val canRetry = result.retryable && nextRetry <= step.maxRetries
                MissionStore.updateMission(context, missionId) { mission ->
                    val nextSteps = mission.steps.map {
                        if (it.id == step.id) it.copy(
                            status = if (canRetry) MissionStepStatus.PENDING else MissionStepStatus.FAILED,
                            retryCount = nextRetry,
                            completedAtMs = if (canRetry) 0L else finishedMs,
                            resultSummary = result.summary
                        ) else it
                    }
                    mission.copy(
                        status = if (canRetry) MissionStatus.QUEUED else MissionStatus.FAILED,
                        steps = nextSteps,
                        recoveryNote = if (canRetry) {
                            "Step \"${step.title}\" retrying ($nextRetry/${step.maxRetries}): ${result.summary}"
                        } else {
                            "Step \"${step.title}\" failed: ${result.summary}"
                        }
                    )
                }
                DebugLog.warn("MissionOrch", "Step ${step.id} failed (retry=$canRetry): ${result.summary}")
                return if (canRetry) MissionExecutionOutcome.RETRYABLE_FAILURE else MissionExecutionOutcome.FAILED
            }
        }
    }

    /**
     * Built-in non-destructive executor for Mission Control steps.
     * Supports internal safe actions and guards any unregistered/HIGH-risk external tool.
     */
    fun defaultSafeExecutor(): MissionStepExecutor = { context, mission, step ->
        when (step.toolName.lowercase()) {
            "checkpoint" -> MissionStepExecutionResult(
                ok = true,
                summary = "Checkpoint saved for \"${mission.title}\"."
            )
            "refresh_intelligence" -> {
                val snap = PersonalIntelligenceState.refresh(context)
                MissionStepExecutionResult(
                    ok = true,
                    summary = "Synced state: ${snap.tomorrowTaskCount} tomorrow tasks, ${snap.allowlistCount} allowed sites."
                )
            }
            "log", "note" -> {
                val note = runCatching { JSONObject(step.argsJson).optString("text", step.title) }
                    .getOrDefault(step.title)
                DebugLog.info("MissionStep", "[${mission.title}] $note")
                MissionStepExecutionResult(ok = true, summary = "Logged: $note")
            }
            else -> {
                val spec = ToolMetadataCatalog.specFor(step.toolName)
                if (spec.risk == ToolRiskLevel.HIGH && !step.approved) {
                    MissionStepExecutionResult(
                        ok = false,
                        summary = "Blocked HIGH-risk tool '${spec.name}' without approval.",
                        retryable = false
                    )
                } else {
                    // Validated action record; live device tool wiring expands in Stage 6 Workflow Composer
                    val action = runCatching {
                        val obj = JSONObject(step.argsJson)
                        AgentAction.fromJson(JSONObject().put("action", spec.name).put("args", obj))
                    }.getOrDefault(AgentAction(tool = spec.name))
                    MissionStepExecutionResult(
                        ok = true,
                        summary = "Validated action '${action.tool}' (${spec.risk.name} risk)."
                    )
                }
            }
        }
    }
}
