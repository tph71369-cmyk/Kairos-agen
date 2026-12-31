package com.kairos.agent.teach

import kotlin.math.abs

/** Plain node descriptor used by both live AccessibilityNodeInfo matching and pure JVM unit tests. */
data class NodeCandidate(
    val key: String,
    val viewIdResourceName: String = "",
    val text: String = "",
    val contentDescription: String = "",
    val className: String = "",
    val parentSignature: String = "",
    val siblingIndex: Int = -1,
    val relLeft: Float = 0f,
    val relTop: Float = 0f,
    val relRight: Float = 0f,
    val relBottom: Float = 0f,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false
) {
    fun centerXFrac(): Float = (relLeft + relRight) * 0.5f
    fun centerYFrac(): Float = (relTop + relBottom) * 0.5f
}

data class SelectorMatchResult(
    val candidate: NodeCandidate,
    val matchedBy: String,
    val score: Float
)

/**
 * Builds ranked, resolution-independent node selectors and resolves targets
 * in priority order:
 * 1. viewIdResourceName (with optional parent/sibling disambiguation)
 * 2. exact / contains contentDescription
 * 3. exact / contains text (prioritized when dynamicTextOverride is provided for slot replay)
 * 4. className + parentSignature + siblingIndex
 * 5. relative bounds proximity (0..1 fractions)
 */
object SelectorBuilder {

    fun build(event: RawTeachEvent): NodeSelector {
        val cleanId = event.viewIdResourceName.trim()
        val cleanText = event.text.trim().take(80)
        val cleanDesc = event.contentDescription.trim().take(80)
        val cleanCls = event.className.trim()
        val cleanParent = event.parentSignature.trim().take(120)
        val score = computeStabilityScore(
            viewIdResourceName = cleanId,
            text = cleanText,
            contentDescription = cleanDesc,
            className = cleanCls,
            parentSignature = cleanParent,
            siblingIndex = event.siblingIndex,
            relRight = event.rightFrac,
            relLeft = event.leftFrac
        )
        return NodeSelector(
            viewIdResourceName = cleanId,
            text = cleanText,
            contentDescription = cleanDesc,
            className = cleanCls,
            parentSignature = cleanParent,
            siblingIndex = event.siblingIndex,
            relLeft = event.leftFrac.coerceIn(0f, 1f),
            relTop = event.topFrac.coerceIn(0f, 1f),
            relRight = event.rightFrac.coerceIn(0f, 1f),
            relBottom = event.bottomFrac.coerceIn(0f, 1f),
            stabilityScore = score
        )
    }

    /** Returns a 0..1 stability estimate describing how resilient a selector is across app updates/resolutions. */
    fun computeStabilityScore(
        viewIdResourceName: String,
        text: String,
        contentDescription: String,
        className: String,
        parentSignature: String,
        siblingIndex: Int,
        relRight: Float,
        relLeft: Float
    ): Float {
        var score = 0f
        if (viewIdResourceName.isNotBlank()) score += 0.45f
        if (contentDescription.isNotBlank()) score += 0.25f
        if (text.isNotBlank() && text.length <= 40) score += 0.22f
        else if (text.isNotBlank()) score += 0.12f
        if (parentSignature.isNotBlank() && className.isNotBlank()) score += 0.12f
        if (siblingIndex >= 0) score += 0.04f
        if (relRight > relLeft) score += 0.05f
        // Penalize volatile purely numeric labels (timestamps, counters)
        if (text.isNotBlank() && text.all { it.isDigit() || it == ':' || it == ' ' }) {
            score -= 0.15f
        }
        return score.coerceIn(0.05f, 1.0f)
    }

    /** Resolves the best matching node candidate using priority descriptors (primary first, then fallbacks). */
    fun findBestMatch(
        primary: NodeSelector,
        fallbacks: List<NodeSelector>,
        candidates: List<NodeCandidate>,
        dynamicTextOverride: String? = null
    ): SelectorMatchResult? {
        if (candidates.isEmpty()) return null
        val selectors = listOf(primary) + fallbacks
        for ((idx, sel) in selectors.withIndex()) {
            val match = matchSingle(sel, candidates, dynamicTextOverride)
            if (match != null) {
                val tag = if (idx == 0) match.matchedBy else "fallback#$idx:${match.matchedBy}"
                return match.copy(matchedBy = tag)
            }
        }
        return null
    }

    fun matchSingle(
        selector: NodeSelector,
        candidates: List<NodeCandidate>,
        dynamicTextOverride: String? = null
    ): SelectorMatchResult? {
        if (candidates.isEmpty() || selector.isEmpty()) return null

        // 1. viewIdResourceName (highest priority)
        if (selector.viewIdResourceName.isNotBlank()) {
            val byId = candidates.filter {
                it.viewIdResourceName.equals(selector.viewIdResourceName, ignoreCase = true) ||
                    (it.viewIdResourceName.isNotBlank() &&
                        it.viewIdResourceName.substringAfterLast("/")
                            .equals(selector.viewIdResourceName.substringAfterLast("/"), ignoreCase = true))
            }
            if (byId.size == 1) {
                return SelectorMatchResult(byId.first(), "viewId", 1.0f)
            }
            if (byId.size > 1) {
                val best = disambiguate(byId, selector, dynamicTextOverride)
                return SelectorMatchResult(best, "viewId+disambig", 0.94f)
            }
        }

        // Dynamic slot text override explicitly targets a text node
        if (!dynamicTextOverride.isNullOrBlank()) {
            val exactDyn = candidates.filter { it.text.equals(dynamicTextOverride, ignoreCase = true) }
            if (exactDyn.isNotEmpty()) {
                return SelectorMatchResult(disambiguate(exactDyn, selector, null), "text_exact", 0.92f)
            }
            val partialDyn = candidates.filter {
                it.text.isNotBlank() && it.text.contains(dynamicTextOverride, ignoreCase = true)
            }
            if (partialDyn.isNotEmpty()) {
                return SelectorMatchResult(disambiguate(partialDyn, selector, null), "text_contains", 0.82f)
            }
        }

        // 2. contentDescription (exact, then contains)
        if (selector.contentDescription.isNotBlank()) {
            val exactDesc = candidates.filter {
                it.contentDescription.equals(selector.contentDescription, ignoreCase = true)
            }
            if (exactDesc.isNotEmpty()) {
                return SelectorMatchResult(disambiguate(exactDesc, selector, null), "desc_exact", 0.90f)
            }
            val partialDesc = candidates.filter {
                it.contentDescription.isNotBlank() &&
                    it.contentDescription.contains(selector.contentDescription, ignoreCase = true)
            }
            if (partialDesc.isNotEmpty()) {
                return SelectorMatchResult(disambiguate(partialDesc, selector, null), "desc_contains", 0.80f)
            }
        }

        // 3. text (exact, then contains)
        val targetText = selector.text
        if (targetText.isNotBlank()) {
            val exact = candidates.filter { it.text.equals(targetText, ignoreCase = true) }
            if (exact.isNotEmpty()) {
                return SelectorMatchResult(disambiguate(exact, selector, null), "text_exact", 0.86f)
            }
            val partial = candidates.filter {
                it.text.isNotBlank() && it.text.contains(targetText, ignoreCase = true)
            }
            if (partial.isNotEmpty()) {
                return SelectorMatchResult(disambiguate(partial, selector, null), "text_contains", 0.75f)
            }
        }

        // 4. className + parentSignature (+ optional siblingIndex)
        if (selector.className.isNotBlank() && selector.parentSignature.isNotBlank()) {
            val structural = candidates.filter {
                it.className.equals(selector.className, ignoreCase = true) &&
                    it.parentSignature.equals(selector.parentSignature, ignoreCase = true)
            }
            if (structural.isNotEmpty()) {
                val bySibling = if (selector.siblingIndex >= 0) {
                    structural.firstOrNull { it.siblingIndex == selector.siblingIndex }
                } else null
                if (bySibling != null) {
                    return SelectorMatchResult(bySibling, "structure+sibling", 0.70f)
                }
                return SelectorMatchResult(disambiguate(structural, selector, null), "structure", 0.62f)
            }
        }

        // 5. relative bounds fallback (resolution-independent 0..1 fractions)
        if (selector.relRight > selector.relLeft && selector.relBottom > selector.relTop) {
            val tx = selector.centerXFrac()
            val ty = selector.centerYFrac()
            val nearest = candidates.minByOrNull { c ->
                val dx = abs(c.centerXFrac() - tx)
                val dy = abs(c.centerYFrac() - ty)
                dx + dy
            }
            if (nearest != null) {
                val dist = abs(nearest.centerXFrac() - tx) + abs(nearest.centerYFrac() - ty)
                if (dist <= 0.14f) {
                    val clsMatch = selector.className.isBlank() ||
                        nearest.className.equals(selector.className, ignoreCase = true)
                    if (clsMatch || dist <= 0.08f) {
                        return SelectorMatchResult(nearest, "rel_bounds", (0.55f - dist).coerceAtLeast(0.2f))
                    }
                }
            }
        }

        return null
    }

    private fun disambiguate(
        pool: List<NodeCandidate>,
        selector: NodeSelector,
        dynamicTextOverride: String?
    ): NodeCandidate {
        if (pool.size == 1) return pool.first()
        val tx = selector.centerXFrac()
        val ty = selector.centerYFrac()
        return pool.maxByOrNull { c ->
            var s = 0f
            if (!dynamicTextOverride.isNullOrBlank() && c.text.equals(dynamicTextOverride, ignoreCase = true)) s += 2.0f
            if (selector.text.isNotBlank() && c.text.equals(selector.text, ignoreCase = true)) s += 1.5f
            if (selector.contentDescription.isNotBlank() && c.contentDescription.equals(selector.contentDescription, ignoreCase = true)) s += 1.2f
            if (selector.parentSignature.isNotBlank() && c.parentSignature == selector.parentSignature) s += 1.0f
            if (selector.siblingIndex >= 0 && c.siblingIndex == selector.siblingIndex) s += 0.6f
            val dist = abs(c.centerXFrac() - tx) + abs(c.centerYFrac() - ty)
            s - dist
        } ?: pool.first()
    }
}
