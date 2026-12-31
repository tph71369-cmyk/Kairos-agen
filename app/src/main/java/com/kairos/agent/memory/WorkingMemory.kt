package com.kairos.agent.memory

import com.kairos.agent.core.AgentConfig

data class WorkingTurn(
    val userText: String,
    val agentText: String,
    val toolTag: String,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Layer 1: Working Memory (in-RAM ring buffer).
 * Keeps the last 10 turns plus active task state; auto-clears after 10 minutes idle
 * or on explicit "new chat".
 */
class WorkingMemory(
    private val maxTurns: Int = AgentConfig.WORKING_MEMORY_TURNS,
    private val idleResetMs: Long = AgentConfig.WORKING_MEMORY_IDLE_MS
) {
    private val lock = Any()
    private val turns = ArrayDeque<WorkingTurn>(maxTurns)
    private var lastActivityMs: Long = 0L
    private var activeTaskState: String = ""

    fun recordTurn(userText: String, agentText: String, toolTag: String) {
        synchronized(lock) {
            pruneIfIdleLocked()
            if (turns.size >= maxTurns) turns.removeFirst()
            turns.addLast(WorkingTurn(userText, agentText, toolTag))
            lastActivityMs = System.currentTimeMillis()
        }
    }

    fun setTaskState(state: String) {
        synchronized(lock) {
            activeTaskState = state
            lastActivityMs = System.currentTimeMillis()
        }
    }

    fun snapshot(): List<WorkingTurn> = synchronized(lock) {
        pruneIfIdleLocked()
        turns.toList()
    }

    fun taskState(): String = synchronized(lock) {
        pruneIfIdleLocked()
        activeTaskState
    }

    fun clear() = synchronized(lock) {
        turns.clear()
        activeTaskState = ""
        lastActivityMs = 0L
    }

    fun formatForPrompt(): String = synchronized(lock) {
        pruneIfIdleLocked()
        if (turns.isEmpty() && activeTaskState.isBlank()) return ""
        buildString {
            if (activeTaskState.isNotBlank()) {
                appendLine("Active task: $activeTaskState")
            }
            turns.forEach { turn ->
                appendLine("User: ${turn.userText}")
                appendLine("Kairos [${turn.toolTag}]: ${turn.agentText}")
            }
        }.trim()
    }

    private fun pruneIfIdleLocked() {
        if (lastActivityMs > 0L && (System.currentTimeMillis() - lastActivityMs) > idleResetMs) {
            turns.clear()
            activeTaskState = ""
            lastActivityMs = 0L
        }
    }
}
