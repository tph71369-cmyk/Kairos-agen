package com.kairos.agent.brain

import com.kairos.agent.device.UiNode
import com.kairos.agent.device.UiSnapshot

/**
 * Compact UI-tree / prompt-trimmer helper for free-tier LLMs.
 * Keeps ONLY essential interactive elements (`id`, `text`, `contentDesc`, `resourceId`,
 * `clickable`/`editable`/`scrollable`) and strips decorative containers, empty non-interactive
 * nodes, and noisy metadata to slash token usage and latency.
 */
object UiTreePromptTrimmer {

    const val DEFAULT_MAX_NODES = 40
    const val DEFAULT_MAX_TEXT_LEN = 64

    data class TrimmedNode(
        val id: Int,
        val text: String,
        val contentDesc: String,
        val resourceId: String,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean
    ) {
        fun toCompactLine(): String = buildString {
            append('#').append(id).append(' ')
            val flags = buildList {
                if (clickable) add("click")
                if (editable) add("edit")
                if (scrollable) add("scroll")
            }
            if (flags.isNotEmpty()) {
                append('[').append(flags.joinToString(",")).append("] ")
            }
            if (text.isNotBlank()) append("t=\"").append(text).append("\" ")
            if (contentDesc.isNotBlank() && !contentDesc.equals(text, ignoreCase = true)) {
                append("d=\"").append(contentDesc).append("\" ")
            }
            if (resourceId.isNotBlank()) {
                append("id=").append(resourceId)
            }
        }.trim()
    }

    /** Returns true when a node is useful for a planner LLM (interactive or carries label text). */
    fun isEssential(node: UiNode): Boolean {
        val hasText = node.text.isNotBlank() || node.contentDescription.isNotBlank()
        val hasAction = node.clickable || node.editable || node.scrollable
        if (!hasAction && !hasText) return false
        if (hasAction) return true
        // Keep short non-interactive labels only when they carry meaningful screen context
        val t = node.text.trim().ifBlank { node.contentDescription.trim() }
        return t.length in 2..DEFAULT_MAX_TEXT_LEN
    }

    /** Converts a [UiSnapshot] into essential [TrimmedNode] entries, prioritizing interactive nodes. */
    fun trimNodes(
        snapshot: UiSnapshot,
        maxNodes: Int = DEFAULT_MAX_NODES,
        maxTextLen: Int = DEFAULT_MAX_TEXT_LEN
    ): List<TrimmedNode> {
        val essential = snapshot.nodes.filter { isEssential(it) }
        val prioritized = essential.sortedByDescending { node ->
            var score = 0
            if (node.editable) score += 4
            if (node.clickable) score += 3
            if (node.scrollable) score += 1
            if (node.text.isNotBlank()) score += 2
            if (node.contentDescription.isNotBlank()) score += 1
            score
        }
        return prioritized.take(maxNodes.coerceIn(1, 120)).map { node ->
            TrimmedNode(
                id = node.id,
                text = clean(node.text, maxTextLen),
                contentDesc = clean(node.contentDescription, maxTextLen),
                resourceId = node.viewId.substringAfterLast("/").take(40),
                clickable = node.clickable,
                editable = node.editable,
                scrollable = node.scrollable
            )
        }
    }

    /** Formats a compact token-saving screen description for free-tier planner prompts. */
    fun toCompactPrompt(
        snapshot: UiSnapshot,
        maxNodes: Int = DEFAULT_MAX_NODES,
        maxTextLen: Int = DEFAULT_MAX_TEXT_LEN
    ): String {
        val nodes = trimNodes(snapshot, maxNodes, maxTextLen)
        return buildString {
            if (snapshot.packageName.isNotBlank()) {
                appendLine("APP=${snapshot.packageName}")
            }
            if (nodes.isEmpty()) {
                append("(no interactive elements)")
            } else {
                nodes.forEach { appendLine(it.toCompactLine()) }
            }
        }.trim()
    }

    /** Compact line-level trimmer for pre-serialized prompt sections (drops empty/blank lines & caps length). */
    fun trimPromptText(raw: String, maxChars: Int = 2_400): String {
        val compacted = raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        return if (compacted.length <= maxChars) compacted else compacted.take(maxChars) + "\n…[trimmed]"
    }

    private fun clean(raw: String, maxLen: Int): String =
        raw.replace(Regex("""\s+"""), " ").trim().take(maxLen)
}
