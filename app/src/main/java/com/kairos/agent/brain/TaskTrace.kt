package com.kairos.agent.brain

import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class TraceStep(
    val stepNumber: Int,
    val thought: String,
    val actionJson: String,
    val actionSignature: String,
    val toolOk: Boolean,
    val toolDetail: String,
    val verifyState: VerifyState,
    val verifyNote: String,
    val treeExcerpt: String,
    val thumbnailJpeg: ByteArray? = null,
    val latencyMs: Long = 0L,
    val modelUsed: String = "deterministic",
    val usedVision: Boolean = false,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val packageName: String = "",
    val outcome: String = "",
    val gateState: String = "",
    val qualityReason: String = ""
)

data class TaskTraceRecord(
    val id: String = UUID.randomUUID().toString(),
    val goal: String,
    val startedAtMs: Long = System.currentTimeMillis(),
    val durationMs: Long = 0L,
    val status: String = "RUNNING", // PASSED, PARTIAL, FAILED, ASK_USER, STOPPED
    val modelSummary: String = "",
    val frameSummary: String = "",
    val slotsSummary: String = "",
    val targetPackage: String = "",
    val allowedPackages: List<String> = emptyList(),
    val steps: List<TraceStep> = emptyList()
)

/**
 * Keeps the last 20 planner task traces in memory for debugging, thumbnails,
 * latency inspection, and one-tap "Copy trace".
 */
class TaskTraceStore(
    private val maxTasks: Int = AgentConfig.TASK_TRACE_MAX_COUNT
) {
    private val _traces = MutableStateFlow<List<TaskTraceRecord>>(emptyList())
    val traces: StateFlow<List<TaskTraceRecord>> = _traces.asStateFlow()

    fun addTrace(record: TaskTraceRecord) {
        val next = (listOf(record) + _traces.value).take(maxTasks)
        _traces.value = next
        val verifiedCount = record.steps.count { it.verifyState == VerifyState.VERIFIED }
        val unverifiedCount = record.steps.count { it.verifyState == VerifyState.UNVERIFIED }
        val failedCount = record.steps.count { it.verifyState == VerifyState.FAILED }
        val failReason = record.steps.lastOrNull { it.verifyState == VerifyState.FAILED || !it.toolOk }
            ?.toolDetail?.take(100)
            ?.takeIf { it.isNotBlank() }
        DebugLog.info(
            "TaskTrace",
            "Saved trace \"${record.goal.take(40)}\" [${record.status}] steps=${record.steps.size} (V=$verifiedCount U=$unverifiedCount F=$failedCount) ${record.durationMs}ms" +
                (if (failReason != null) " reason=\"$failReason\"" else "")
        )
    }

    fun clear() {
        _traces.value = emptyList()
    }

    fun formatTraceAsText(record: TaskTraceRecord): String {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        return buildString {
            appendLine("=== KAIROS TASK TRACE ===")
            appendLine("Goal: ${record.goal}")
            if (record.frameSummary.isNotBlank()) appendLine("Frame: ${record.frameSummary}")
            if (record.slotsSummary.isNotBlank()) appendLine("Slots: ${record.slotsSummary}")
            appendLine("Status: ${record.status} | Time: ${fmt.format(Date(record.startedAtMs))} | Duration: ${record.durationMs}ms")
            if (record.modelSummary.isNotBlank()) appendLine("Model: ${record.modelSummary}")
            appendLine("Steps (${record.steps.size}):")
            record.steps.forEach { s ->
                val tokSuffix = if (s.promptTokens > 0 || s.completionTokens > 0) ", tok=${s.promptTokens}in/${s.completionTokens}out" else ""
                appendLine("  #${s.stepNumber} [${s.verifyState.name}] ${s.actionSignature} (${s.latencyMs}ms, ${s.modelUsed}${if (s.usedVision) "+vision" else ""}$tokSuffix)")
                if (s.thought.isNotBlank()) appendLine("    thought: ${s.thought}")
                appendLine("    json: ${s.actionJson}")
                appendLine("    result: ok=${s.toolOk} ${s.toolDetail}")
                appendLine("    verify: ${s.verifyNote}")
                if (s.treeExcerpt.isNotBlank()) {
                    appendLine("    tree: ${s.treeExcerpt.replace("\n", " | ").take(240)}")
                }
            }
        }.trim()
    }
}
