package com.kairos.agent.brain

import com.kairos.agent.core.AgentConfig
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.LiveScreenStream
import com.kairos.agent.device.KairosScreenshotResult
import com.kairos.agent.device.UiSnapshot
import kotlinx.coroutines.delay
import org.json.JSONObject

enum class VerifyState {
    VERIFIED,
    UNVERIFIED,
    FAILED
}

data class ExpectSpec(
    val textVisible: String? = null,
    val textGone: String? = null,
    val elementAppears: String? = null,
    val screenChange: Boolean? = null,
    val packageIs: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        textVisible?.let { put("textVisible", it) }
        textGone?.let { put("textGone", it) }
        elementAppears?.let { put("elementAppears", it) }
        screenChange?.let { put("screenChange", it) }
        packageIs?.let { put("packageIs", it) }
    }

    fun isEmpty(): Boolean =
        textVisible.isNullOrBlank() &&
            textGone.isNullOrBlank() &&
            elementAppears.isNullOrBlank() &&
            screenChange == null &&
            packageIs.isNullOrBlank()

    companion object {
        fun fromJson(json: JSONObject?): ExpectSpec? {
            if (json == null) return null
            val spec = ExpectSpec(
                textVisible = json.optString("textVisible").takeIf { it.isNotBlank() },
                textGone = json.optString("textGone").takeIf { it.isNotBlank() },
                elementAppears = json.optString("elementAppears").takeIf { it.isNotBlank() },
                screenChange = if (json.has("screenChange") && !json.isNull("screenChange")) json.optBoolean("screenChange") else null,
                packageIs = json.optString("packageIs").takeIf { it.isNotBlank() }
            )
            return if (spec.isEmpty()) null else spec
        }
    }
}

data class VerificationMarker(
    val windowEventSeq: Long,
    val contentEventSeq: Long,
    val scrollEventSeq: Long,
    val treeHash: Int,
    val scrollSignature: String,
    val packageName: String,
    val windowTitle: String,
    val capturedAtMs: Long,
    val lumaHash: Long? = null
)

data class VerificationResult(
    val state: VerifyState,
    val changed: Boolean,
    val note: String,
    val afterTree: UiSnapshot,
    val eventAdvanced: Boolean = false
)

/**
 * Accessibility-first Verifier (Phase 5b):
 * - Evaluates explicit ExpectSpec checks ({textVisible, textGone, elementAppears, screenChange, packageIs}).
 * - Uses window/content/scroll event counters + tree hash + scroll position signature.
 * - Uses API 30+ AccessibilityService.takeScreenshot luma hash ONLY when tree is inconclusive.
 * - NEVER reports "no change" based on missing MediaProjection frames.
 * - States: VERIFIED, UNVERIFIED (soft pass after one extra observation), FAILED.
 */
class Verifier(
    private val liveScreenStream: LiveScreenStream
) {
    fun captureMarker(tree: UiSnapshot, lumaHash: Long? = null): VerificationMarker = VerificationMarker(
        windowEventSeq = AgentAccessibilityService.windowEventSeq.value,
        contentEventSeq = AgentAccessibilityService.contentEventSeq.value,
        scrollEventSeq = AgentAccessibilityService.scrollEventSeq.value,
        treeHash = snapshotHash(tree),
        scrollSignature = tree.scrollSignature,
        packageName = tree.packageName,
        windowTitle = tree.windowTitle,
        capturedAtMs = System.currentTimeMillis(),
        lumaHash = lumaHash
    )

    suspend fun waitForSettled(
        marker: VerificationMarker? = null,
        timeoutMs: Long = AgentConfig.SETTLE_TIMEOUT_MS,
        stableMs: Long = AgentConfig.SCREEN_SETTLED_DEBOUNCE_MS
    ): Boolean {
        val start = System.currentTimeMillis()
        val startWin = marker?.windowEventSeq ?: AgentAccessibilityService.windowEventSeq.value
        val startContent = marker?.contentEventSeq ?: AgentAccessibilityService.contentEventSeq.value
        val startScroll = marker?.scrollEventSeq ?: AgentAccessibilityService.scrollEventSeq.value
        var sawEvent = false

        while (System.currentTimeMillis() - start < timeoutMs) {
            val winNow = AgentAccessibilityService.windowEventSeq.value
            val contentNow = AgentAccessibilityService.contentEventSeq.value
            val scrollNow = AgentAccessibilityService.scrollEventSeq.value
            if (winNow > startWin || contentNow > startContent || scrollNow > startScroll) {
                sawEvent = true
                val quietFor = System.currentTimeMillis() - AgentAccessibilityService.lastEventAtMs.value
                if (quietFor >= stableMs) return true
            } else if (System.currentTimeMillis() - start >= 1_200L) {
                return false
            }
            delay(80L)
        }
        return sawEvent
    }

    suspend fun verifyAction(
        action: AgentAction,
        beforeTree: UiSnapshot,
        typedTextBeforeSend: String?,
        marker: VerificationMarker? = null,
        expect: ExpectSpec? = action.expect
    ): VerificationResult {
        val effectiveMarker = marker ?: captureMarker(beforeTree)
        waitForSettled(effectiveMarker)

        val a11y = AgentAccessibilityService.instance
        var afterTree = a11y?.refreshTreeNow() ?: AgentAccessibilityService.liveTree.value

        val winAdvanced = AgentAccessibilityService.windowEventSeq.value > effectiveMarker.windowEventSeq
        val contentAdvanced = AgentAccessibilityService.contentEventSeq.value > effectiveMarker.contentEventSeq
        val scrollAdvanced = AgentAccessibilityService.scrollEventSeq.value > effectiveMarker.scrollEventSeq
        val eventAdvanced = winAdvanced || contentAdvanced || scrollAdvanced

        val pkgChanged = afterTree.packageName.isNotBlank() && afterTree.packageName != effectiveMarker.packageName
        val titleChanged = afterTree.windowTitle.isNotBlank() && afterTree.windowTitle != effectiveMarker.windowTitle
        val treeChanged = effectiveMarker.treeHash != snapshotHash(afterTree)
        val scrollPosChanged = afterTree.scrollSignature != effectiveMarker.scrollSignature

        // 1. Messaging zero-tap Send check
        if ((action.tool == "tap" || action.tool == "tap_send") && !typedTextBeforeSend.isNullOrBlank()) {
            val emptyInput = a11y?.isInputFieldEmpty() ?: true
            val bubblePresent = a11y?.hasOutgoingBubbleContaining(typedTextBeforeSend) ?: false
            return when {
                emptyInput && bubblePresent -> VerificationResult(
                    VerifyState.VERIFIED, true, "Input empty & outgoing bubble verified", afterTree, eventAdvanced
                )
                emptyInput -> VerificationResult(
                    VerifyState.UNVERIFIED, true, "Input cleared (bubble not matched in tree)", afterTree, eventAdvanced
                )
                else -> VerificationResult(
                    VerifyState.FAILED, false, "Input field still contains unsent text", afterTree, eventAdvanced
                )
            }
        }

        // 2. Explicit ExpectSpec assertions from Planner
        val expectChecks = mutableListOf<Pair<Boolean, String>>()
        if (expect != null) {
            expect.textVisible?.let { needle ->
                val found = treeContainsText(afterTree, needle)
                expectChecks.add(found to "textVisible(\"$needle\")=$found")
            }
            expect.textGone?.let { needle ->
                val gone = !treeContainsText(afterTree, needle)
                expectChecks.add(gone to "textGone(\"$needle\")=$gone")
            }
            expect.elementAppears?.let { needle ->
                val found = treeContainsText(afterTree, needle)
                expectChecks.add(found to "elementAppears(\"$needle\")=$found")
            }
            expect.packageIs?.let { expectedPkg ->
                val ok = afterTree.packageName.contains(expectedPkg, ignoreCase = true)
                expectChecks.add(ok to "packageIs(\"$expectedPkg\")=${afterTree.packageName}")
            }
        }

        if (expectChecks.isNotEmpty() && expectChecks.all { it.first }) {
            return VerificationResult(
                VerifyState.VERIFIED,
                true,
                expectChecks.joinToString(", ") { it.second },
                afterTree,
                eventAdvanced
            )
        }

        // 3. Action-specific tree/event verification (never depends on MediaProjection!)
        val reasons = buildList {
            if (pkgChanged) add("pkg")
            if (titleChanged) add("title")
            if (winAdvanced) add("winEv")
            if (scrollAdvanced) add("scrollEv")
            if (scrollPosChanged) add("scrollPos")
            if (contentAdvanced) add("contentEv")
            if (treeChanged) add("treeHash")
        }

        val actionVerified = when (action.tool) {
            "open_app" -> pkgChanged || winAdvanced || treeChanged || titleChanged
            "scroll", "swipe" -> scrollAdvanced || scrollPosChanged || treeChanged || contentAdvanced
            "back" -> pkgChanged || titleChanged || winAdvanced || treeChanged
            "home" -> pkgChanged || winAdvanced || treeChanged
            "wait_settled", "read_screen", "copy_text", "read_clipboard", "save_memory", "search_memory" -> true
            else -> reasons.isNotEmpty()
        }

        if (actionVerified && (expectChecks.isEmpty() || expectChecks.any { it.first })) {
            val tag = reasons.joinToString("+").ifBlank { "action" }
            val expectNote = if (expectChecks.isNotEmpty()) " | " + expectChecks.joinToString(", ") { it.second } else ""
            return VerificationResult(
                VerifyState.VERIFIED,
                true,
                "Verified via $tag (${afterTree.packageName.ifBlank { "unknown" }})$expectNote",
                afterTree,
                eventAdvanced
            )
        }

        // 4. Tree inconclusive: take ONE extra observation + optional screenshot diff (API 30+ a11y screenshot)
        delay(350L)
        afterTree = a11y?.refreshTreeNow() ?: AgentAccessibilityService.liveTree.value
        val secondPassChanged =
            effectiveMarker.treeHash != snapshotHash(afterTree) ||
                afterTree.packageName != effectiveMarker.packageName ||
                afterTree.scrollSignature != effectiveMarker.scrollSignature ||
                AgentAccessibilityService.windowEventSeq.value > effectiveMarker.windowEventSeq ||
                AgentAccessibilityService.scrollEventSeq.value > effectiveMarker.scrollEventSeq

        if (secondPassChanged) {
            return VerificationResult(
                VerifyState.VERIFIED,
                true,
                "Verified on settle re-check (${afterTree.packageName.ifBlank { "unknown" }})",
                afterTree,
                true
            )
        }

        // Screenshot tie-breaker only if before lumaHash was captured via a11y screenshot
        if (effectiveMarker.lumaHash != null && a11y != null) {
            val shot = a11y.takeScreenshotBitmap(retryOnShortInterval = false)
            if (shot is KairosScreenshotResult.Success) {
                val afterLuma = AgentAccessibilityService.computeLumaHash(shot.bitmap)
                if (!shot.bitmap.isRecycled) shot.bitmap.recycle()
                if (afterLuma != effectiveMarker.lumaHash) {
                    return VerificationResult(
                        VerifyState.VERIFIED,
                        true,
                        "Verified via a11y screenshot diff",
                        afterTree,
                        eventAdvanced
                    )
                }
            }
        }

        // If the expectation explicitly failed, report FAILED; otherwise UNVERIFIED (soft pass for non-destructive actions)
        val explicitFail = expectChecks.isNotEmpty() && expectChecks.none { it.first }
        if (explicitFail) {
            return VerificationResult(
                VerifyState.FAILED,
                false,
                "Expect failed: ${expectChecks.joinToString(", ") { it.second }}",
                afterTree,
                eventAdvanced
            )
        }

        val liveNote = if (liveScreenStream.isLive.value) "mirror active" else "a11y-only"
        return if (a11y == null) {
            VerificationResult(VerifyState.UNVERIFIED, true, "Accessibility OFF (cannot inspect UI)", afterTree, false)
        } else {
            VerificationResult(
                VerifyState.UNVERIFIED,
                false,
                "Inconclusive after settle ($liveNote; no tree/event diff)",
                afterTree,
                eventAdvanced
            )
        }
    }

    private fun treeContainsText(tree: UiSnapshot, needle: String): Boolean {
        val clean = needle.trim().lowercase()
        if (clean.isEmpty()) return true
        return tree.nodes.any {
            it.text.lowercase().contains(clean) ||
                it.contentDescription.lowercase().contains(clean) ||
                it.viewId.lowercase().contains(clean)
        }
    }

    fun snapshotHash(tree: UiSnapshot): Int {
        var h = tree.packageName.hashCode()
        h = 31 * h + tree.windowTitle.hashCode()
        h = 31 * h + tree.scrollSignature.hashCode()
        tree.nodes.take(35).forEach { node ->
            h = 31 * h + node.id
            h = 31 * h + node.label.hashCode()
            h = 31 * h + node.bounds.top
            h = 31 * h + node.bounds.left
        }
        return h
    }
}
