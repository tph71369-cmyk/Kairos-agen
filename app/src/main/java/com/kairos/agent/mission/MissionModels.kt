package com.kairos.agent.mission

import com.kairos.agent.brain.ToolMetadataCatalog
import com.kairos.agent.brain.ToolRiskLevel
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class MissionStatus(val label: String) {
    QUEUED("Queued"),
    RUNNING("Running"),
    PAUSED("Paused"),
    WAITING_APPROVAL("Needs Approval"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    CANCELLED("Cancelled");

    fun isTerminal(): Boolean = this == COMPLETED || this == FAILED || this == CANCELLED
    fun isActive(): Boolean = this == QUEUED || this == RUNNING || this == WAITING_APPROVAL
}

enum class MissionStepStatus(val label: String) {
    PENDING("Pending"),
    RUNNING("Running"),
    WAITING_APPROVAL("Approval"),
    COMPLETED("Done"),
    FAILED("Failed"),
    SKIPPED("Skipped");

    fun isTerminal(): Boolean = this == COMPLETED || this == FAILED || this == SKIPPED
}

enum class MissionPriority(val label: String) {
    LOW("Low"),
    NORMAL("Normal"),
    HIGH("High")
}

data class MissionStep(
    val id: String = "step_${UUID.randomUUID().toString().take(8)}",
    val title: String,
    val toolName: String = "checkpoint",
    val argsJson: String = "{}",
    val dependsOnStepIds: List<String> = emptyList(),
    val riskLevel: ToolRiskLevel = ToolMetadataCatalog.specFor(toolName).risk,
    val status: MissionStepStatus = MissionStepStatus.PENDING,
    val retryCount: Int = 0,
    val maxRetries: Int = 2,
    val resultSummary: String = "",
    val startedAtMs: Long = 0L,
    val completedAtMs: Long = 0L,
    val requiresApproval: Boolean = riskLevel == ToolRiskLevel.HIGH,
    val approved: Boolean = false
) {
    fun needsUserApproval(): Boolean = requiresApproval && !approved

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("toolName", toolName)
        put("argsJson", argsJson)
        put("dependsOnStepIds", JSONArray().apply { dependsOnStepIds.forEach { put(it) } })
        put("riskLevel", riskLevel.name)
        put("status", status.name)
        put("retryCount", retryCount)
        put("maxRetries", maxRetries)
        put("resultSummary", resultSummary)
        put("startedAtMs", startedAtMs)
        put("completedAtMs", completedAtMs)
        put("requiresApproval", requiresApproval)
        put("approved", approved)
    }

    companion object {
        fun fromJson(o: JSONObject): MissionStep {
            val toolName = o.optString("toolName", "checkpoint").ifBlank { "checkpoint" }
            val risk = runCatching {
                ToolRiskLevel.valueOf(o.optString("riskLevel", ""))
            }.getOrDefault(ToolMetadataCatalog.specFor(toolName).risk)
            val depsArr = o.optJSONArray("dependsOnStepIds")
            val deps = buildList {
                if (depsArr != null) {
                    for (i in 0 until depsArr.length()) {
                        depsArr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                    }
                }
            }
            return MissionStep(
                id = o.optString("id", "step_${UUID.randomUUID().toString().take(8)}"),
                title = o.optString("title", "Step"),
                toolName = toolName,
                argsJson = o.optString("argsJson", "{}").ifBlank { "{}" },
                dependsOnStepIds = deps,
                riskLevel = risk,
                status = runCatching {
                    MissionStepStatus.valueOf(o.optString("status", MissionStepStatus.PENDING.name))
                }.getOrDefault(MissionStepStatus.PENDING),
                retryCount = o.optInt("retryCount", 0).coerceAtLeast(0),
                maxRetries = o.optInt("maxRetries", 2).coerceIn(0, 5),
                resultSummary = o.optString("resultSummary", ""),
                startedAtMs = o.optLong("startedAtMs", 0L),
                completedAtMs = o.optLong("completedAtMs", 0L),
                requiresApproval = o.optBoolean("requiresApproval", risk == ToolRiskLevel.HIGH),
                approved = o.optBoolean("approved", false)
            )
        }
    }
}

data class Mission(
    val id: String = "mission_${UUID.randomUUID().toString().take(8)}",
    val title: String,
    val goal: String = "",
    val status: MissionStatus = MissionStatus.QUEUED,
    val priority: MissionPriority = MissionPriority.NORMAL,
    val source: String = "manual",
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
    val completedAtMs: Long = 0L,
    val checkpointIndex: Int = 0,
    val requiresNetwork: Boolean = false,
    val requiresCharging: Boolean = false,
    val workRequestId: String = "",
    val recoveryNote: String = "",
    val steps: List<MissionStep> = emptyList()
) {
    /** Returns pending steps whose DAG dependencies are all COMPLETED. */
    fun nextRunnableSteps(): List<MissionStep> {
        val completedIds = steps
            .filter { it.status == MissionStepStatus.COMPLETED }
            .map { it.id }
            .toSet()
        return steps.filter { step ->
            (step.status == MissionStepStatus.PENDING || step.status == MissionStepStatus.WAITING_APPROVAL) &&
                step.dependsOnStepIds.all { depId -> depId in completedIds }
        }
    }

    /** True if any remaining pending step has a failed/skipped dependency and can never run. */
    fun hasDeadlockedPendingSteps(): Boolean {
        val failedOrSkipped = steps
            .filter { it.status == MissionStepStatus.FAILED || it.status == MissionStepStatus.SKIPPED }
            .map { it.id }
            .toSet()
        if (failedOrSkipped.isEmpty()) return false
        return steps.any { step ->
            step.status == MissionStepStatus.PENDING &&
                step.dependsOnStepIds.any { it in failedOrSkipped }
        }
    }

    fun progressFraction(): Float {
        if (steps.isEmpty()) return if (status == MissionStatus.COMPLETED) 1f else 0f
        val done = steps.count { it.status == MissionStepStatus.COMPLETED }
        return (done.toFloat() / steps.size.toFloat()).coerceIn(0f, 1f)
    }

    fun completedStepCount(): Int = steps.count { it.status == MissionStepStatus.COMPLETED }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("title", title)
        put("goal", goal)
        put("status", status.name)
        put("priority", priority.name)
        put("source", source)
        put("createdAtMs", createdAtMs)
        put("updatedAtMs", updatedAtMs)
        put("completedAtMs", completedAtMs)
        put("checkpointIndex", checkpointIndex)
        put("requiresNetwork", requiresNetwork)
        put("requiresCharging", requiresCharging)
        put("workRequestId", workRequestId)
        put("recoveryNote", recoveryNote)
        put("steps", JSONArray().apply { steps.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): Mission {
            val stepsArr = o.optJSONArray("steps")
            val steps = buildList {
                if (stepsArr != null) {
                    for (i in 0 until stepsArr.length()) {
                        stepsArr.optJSONObject(i)?.let { add(MissionStep.fromJson(it)) }
                    }
                }
            }
            return Mission(
                id = o.optString("id", "mission_${UUID.randomUUID().toString().take(8)}"),
                title = o.optString("title", "Mission"),
                goal = o.optString("goal", ""),
                status = runCatching {
                    MissionStatus.valueOf(o.optString("status", MissionStatus.QUEUED.name))
                }.getOrDefault(MissionStatus.QUEUED),
                priority = runCatching {
                    MissionPriority.valueOf(o.optString("priority", MissionPriority.NORMAL.name))
                }.getOrDefault(MissionPriority.NORMAL),
                source = o.optString("source", "manual"),
                createdAtMs = o.optLong("createdAtMs", 0L),
                updatedAtMs = o.optLong("updatedAtMs", 0L),
                completedAtMs = o.optLong("completedAtMs", 0L),
                checkpointIndex = o.optInt("checkpointIndex", 0).coerceAtLeast(0),
                requiresNetwork = o.optBoolean("requiresNetwork", false),
                requiresCharging = o.optBoolean("requiresCharging", false),
                workRequestId = o.optString("workRequestId", ""),
                recoveryNote = o.optString("recoveryNote", ""),
                steps = steps
            )
        }
    }
}
