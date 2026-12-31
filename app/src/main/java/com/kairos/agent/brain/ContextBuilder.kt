package com.kairos.agent.brain

import com.kairos.agent.device.UiSnapshot
import com.kairos.agent.memory.MemoryRepository

/**
 * Builds compact Phase 5c Planner observation:
 * TaskSpec + live subgoal status + evidence + scratchpad notes + budget counter +
 * last 5 steps + current UI tree + valid IDs + optional Set-of-Marks screenshot note.
 */
class ContextBuilder(
    private val memoryRepository: MemoryRepository,
    private val toolRegistry: ToolRegistry
) {
    suspend fun buildObservationPrompt(
        goal: String,
        tree: UiSnapshot,
        recentSteps: List<String>,
        useVisionHint: Boolean,
        loopWarning: String? = null,
        progressState: ProgressState? = null
    ): String {
        val trace = memoryRepository.retrieveForPrompt(goal)
        val memoryBlock = memoryRepository.formatMemoryBlock(trace)
        val validIds = tree.validIds().sorted().joinToString(",")

        return buildString {
            if (progressState != null) {
                appendLine(progressState.formatForPrompt(recentSteps.takeLast(5)))
            } else {
                appendLine("TASK: $goal")
                if (recentSteps.isNotEmpty()) {
                    appendLine()
                    appendLine("PREVIOUS_STEPS (last 5):")
                    recentSteps.takeLast(5).forEach { appendLine("- $it") }
                }
            }
            appendLine()
            appendLine(memoryBlock)
            appendLine()
            appendLine("OBSERVATION:")
            appendLine(ScreenAgentLoop.wrapScreenText(tree.toCompactText(50)))
            if (validIds.isNotBlank()) {
                appendLine("VALID_IDS: [$validIds] (NEVER invent an id outside this list)")
            }
            if (useVisionHint) {
                appendLine("SCREENSHOT: Attached Set-of-Marks JPEG; cyan badge numbers match VALID_IDS.")
            }
            if (!loopWarning.isNullOrBlank()) {
                appendLine()
                appendLine("WARNING: $loopWarning Try a DIFFERENT strategy (native node click, scroll_to_find, long_press_text, vision tap, or ask_user with choices).")
            }
            appendLine()
            appendLine("OUTPUT FORMAT (ONE strict JSON object only, no markdown):")
            val sgHint = progressState?.currentSubgoal?.id ?: "SG1"
            appendLine("""{"thought":"[$sgHint] <=20 words explaining why this advances $sgHint","action":"<tool_name>","args":{...},"expect":{"textVisible":"optional","textGone":"optional","elementAppears":"optional","screenChange":true,"packageIs":"optional"}}""")
            appendLine()
            appendLine(toolRegistry.schemaDescription())
        }.trim()
    }
}
