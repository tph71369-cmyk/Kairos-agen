package com.kairos.agent.core

import android.content.Context
import com.kairos.agent.brain.ChatTurnMessage
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class PersistedChatTurn(
    val id: String,
    val conversationId: String,
    val role: String, // "user" or "assistant"
    val content: String,
    val timestampMs: Long,
    val toolTag: String = "",
    val providerTag: String = ""
)

/**
 * Persistent multi-turn conversation memory shared by assistant chat, voice turns, and overlay.
 *
 * Keeps conversation IDs and bounded turn history across screen navigation and process restarts,
 * and constructs clean, alternating role arrays suitable for Groq/OpenAI-compatible providers
 * and Gemini (`user`/`model` mapping happens in GeminiLlmProvider).
 */
class ConversationContextManager(context: Context? = null) {

    private val prefs = context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    private var activeConversationId: String = ""
    private val turns = mutableListOf<PersistedChatTurn>()

    init {
        loadFromDisk()
        if (activeConversationId.isBlank()) {
            activeConversationId = "conv-${UUID.randomUUID().toString().take(8)}"
        }
    }

    fun currentConversationId(): String = synchronized(lock) { activeConversationId }

    fun startNewConversation(): String = synchronized(lock) {
        activeConversationId = "conv-${UUID.randomUUID().toString().take(8)}"
        turns.clear()
        saveToDiskLocked()
        activeConversationId
    }

    fun clearHistory() = synchronized(lock) {
        turns.clear()
        saveToDiskLocked()
    }

    fun recordUserTurn(text: String, id: String = UUID.randomUUID().toString(), timestampMs: Long = System.currentTimeMillis()) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        synchronized(lock) {
            // Avoid duplicating identical back-to-back user retry inside 2 seconds
            val last = turns.lastOrNull()
            if (last != null && last.role == "user" && last.content == clean && (timestampMs - last.timestampMs) < 2_000L) {
                return
            }
            turns.add(
                PersistedChatTurn(
                    id = id,
                    conversationId = activeConversationId,
                    role = "user",
                    content = clean.take(MAX_TURN_CHARS),
                    timestampMs = timestampMs
                )
            )
            trimLocked()
            saveToDiskLocked()
        }
    }

    fun recordAssistantTurn(
        text: String,
        toolTag: String = "",
        providerTag: String = "",
        id: String = UUID.randomUUID().toString(),
        timestampMs: Long = System.currentTimeMillis()
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        synchronized(lock) {
            turns.add(
                PersistedChatTurn(
                    id = id,
                    conversationId = activeConversationId,
                    role = "assistant",
                    content = clean.take(MAX_TURN_CHARS),
                    timestampMs = timestampMs,
                    toolTag = toolTag,
                    providerTag = providerTag
                )
            )
            trimLocked()
            saveToDiskLocked()
        }
    }

    fun getRecentTurns(maxTurns: Int = DEFAULT_PROMPT_HISTORY_TURNS): List<PersistedChatTurn> = synchronized(lock) {
        if (turns.size <= maxTurns) turns.toList() else turns.takeLast(maxTurns)
    }

    fun toUiMessages(maxMessages: Int = MAX_STORED_TURNS): List<ChatMessage> = synchronized(lock) {
        turns.takeLast(maxMessages).map { t ->
            ChatMessage(
                id = t.id,
                role = if (t.role == "user") MessageRole.USER else MessageRole.AGENT,
                text = t.content,
                timestampMs = t.timestampMs,
                toolTag = t.toolTag.ifBlank { null },
                engineTag = t.providerTag.ifBlank { null }
            )
        }
    }

    /**
     * Builds a sanitized, role-alternating message list starting with `system` and ending with `user`
     * containing `currentInput`. Safe for both OpenAI-compatible (Groq/Cerebras/Mistral/OpenRouter)
     * and Gemini APIs.
     */
    fun buildLlmMessages(
        systemPrompt: String,
        currentInput: String,
        maxHistoryTurns: Int = DEFAULT_PROMPT_HISTORY_TURNS
    ): List<ChatTurnMessage> {
        val cleanCurrent = currentInput.trim()
        val historySnapshot = synchronized(lock) {
            val raw = turns.takeLast(maxHistoryTurns)
            // If currentInput was just appended as the final user turn, don't duplicate it.
            if (raw.isNotEmpty() && raw.last().role == "user" && raw.last().content == cleanCurrent) {
                raw.dropLast(1)
            } else {
                raw
            }
        }

        val merged = mutableListOf<ChatTurnMessage>()
        for (turn in historySnapshot) {
            val normalizedRole = if (turn.role == "assistant") "assistant" else "user"
            val prev = merged.lastOrNull()
            if (prev != null && prev.role == normalizedRole) {
                merged[merged.lastIndex] = prev.copy(content = "${prev.content}\n${turn.content}")
            } else {
                merged.add(ChatTurnMessage(normalizedRole, turn.content))
            }
        }

        // Drop leading assistant message so providers like Gemini always see user first.
        while (merged.isNotEmpty() && merged.first().role != "user") {
            merged.removeAt(0)
        }

        // Append current user turn cleanly.
        val last = merged.lastOrNull()
        if (last != null && last.role == "user") {
            merged[merged.lastIndex] = last.copy(content = "${last.content}\n$cleanCurrent")
        } else {
            merged.add(ChatTurnMessage("user", cleanCurrent))
        }

        return buildList {
            if (systemPrompt.isNotBlank()) add(ChatTurnMessage("system", systemPrompt))
            addAll(merged)
        }
    }

    /** Formats a compact recent-transcript summary for prompt injection in planner loops. */
    fun formatCompactTranscript(maxTurns: Int = 6): String = synchronized(lock) {
        turns.takeLast(maxTurns).joinToString("\n") { t ->
            val speaker = if (t.role == "user") "User" else "Assistant"
            "$speaker: ${t.content.take(260)}"
        }
    }

    private fun trimLocked() {
        while (turns.size > MAX_STORED_TURNS) {
            turns.removeAt(0)
        }
    }

    private fun loadFromDisk() {
        val raw = prefs?.getString(KEY_HISTORY_JSON, null) ?: return
        runCatching {
            val obj = JSONObject(raw)
            activeConversationId = obj.optString("conversationId", "")
            val arr = obj.optJSONArray("turns") ?: JSONArray()
            turns.clear()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val content = item.optString("content", "").trim()
                if (content.isEmpty()) continue
                turns.add(
                    PersistedChatTurn(
                        id = item.optString("id", UUID.randomUUID().toString()),
                        conversationId = item.optString("conversationId", activeConversationId),
                        role = if (item.optString("role") == "assistant") "assistant" else "user",
                        content = content,
                        timestampMs = item.optLong("timestampMs", 0L),
                        toolTag = item.optString("toolTag", ""),
                        providerTag = item.optString("providerTag", "")
                    )
                )
            }
            trimLocked()
        }.onFailure { err ->
            DebugLog.warn("ConvCtx", "Failed loading conversation history: ${err.message}")
        }
    }

    private fun saveToDiskLocked() {
        val p = prefs ?: return
        runCatching {
            val arr = JSONArray()
            turns.forEach { t ->
                arr.put(
                    JSONObject()
                        .put("id", t.id)
                        .put("conversationId", t.conversationId)
                        .put("role", t.role)
                        .put("content", t.content)
                        .put("timestampMs", t.timestampMs)
                        .put("toolTag", t.toolTag)
                        .put("providerTag", t.providerTag)
                )
            }
            val root = JSONObject()
                .put("conversationId", activeConversationId)
                .put("turns", arr)
            p.edit().putString(KEY_HISTORY_JSON, root.toString()).apply()
        }.onFailure { err ->
            DebugLog.warn("ConvCtx", "Failed saving conversation history: ${err.message}")
        }
    }

    companion object {
        private const val PREFS_NAME = "kairos_conversation_context"
        private const val KEY_HISTORY_JSON = "active_history_v1"
        const val MAX_STORED_TURNS = 40
        const val DEFAULT_PROMPT_HISTORY_TURNS = 16
        private const val MAX_TURN_CHARS = 1800

        /**
         * Detects conversational follow-ups, clarifications, and Manglish/informal replies that
         * MUST be answered in the context of the active conversation rather than re-asking
         * "what specific feature are you asking about?".
         */
        fun isFollowUpReference(input: String): Boolean {
            val low = input.trim().lowercase()
            if (low.isEmpty()) return false
            val patterns = listOf(
                "why did it", "why it happen", "why did that", "how did that",
                "only need to know", "that one", "that part", "explain simpler",
                "explain again", "what about that", "same thing", "continue",
                "more detail", "elaborate", "not that", "i meant", "i mean",
                "entha", "enthukond", "athu", "ithu", "manasilayilla", "simply explain"
            )
            if (patterns.any { it in low }) return true
            val words = low.split(Regex("\\s+")).filter { it.isNotBlank() }
            return words.size <= 5 && words.any { it in setOf("it", "that", "this", "why", "how", "more", "again", "simpler") }
        }
    }
}
