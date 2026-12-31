package com.kairos.agent.brain

import com.kairos.agent.core.DebugLog
import com.kairos.agent.device.AgentAccessibilityService
import kotlinx.coroutines.delay

data class SkillRunResult(
    val ok: Boolean,
    val detail: String,
    val steps: List<TraceStep>,
    val updatedNotes: Map<String, String> = emptyMap()
)

/**
 * Reusable deterministic Phase 5c generic skills with step-level Verifier expectations:
 * - forward_message(selectionCriteria, targetChatName)
 * - share_via_sheet(targetAppOrChat)
 * - wait_for_download(fileName, timeoutSec)
 * - scroll_to_find(text)
 * - tap_inline_button(text)
 * - search_in_app(query)
 */
class GenericSkills(
    private val toolRegistry: ToolRegistry,
    private val verifier: Verifier
) {

    suspend fun runSkill(
        action: AgentAction,
        startStepNumber: Int
    ): SkillRunResult? = when (action.tool.lowercase()) {
        "forward_message" -> forwardMessage(
            selectionCriteria = action.text ?: action.key ?: "",
            targetChatName = action.contact ?: action.username ?: action.appName ?: action.value.orEmpty(),
            startStep = startStepNumber
        )
        "share_via_sheet" -> shareViaSheet(
            target = action.appName ?: action.contact ?: action.text.orEmpty(),
            startStep = startStepNumber
        )
        "wait_for_download" -> waitForDownload(
            fileName = action.text ?: action.value.orEmpty(),
            timeoutSec = (action.seconds ?: 20).coerceIn(5, 45),
            startStep = startStepNumber
        )
        "scroll_to_find" -> scrollToFind(
            query = action.text ?: action.value.orEmpty(),
            maxScrolls = (action.seconds ?: 6).coerceIn(2, 10),
            startStep = startStepNumber
        )
        "tap_inline_button" -> tapInlineButton(
            text = action.text ?: action.value.orEmpty(),
            startStep = startStepNumber
        )
        "search_in_app" -> searchInApp(
            query = action.text ?: action.value.orEmpty(),
            startStep = startStepNumber
        )
        else -> null
    }

    /**
     * forward_message(selectionCriteria, targetChatName):
     * 1) Long-press matching message (or tap Forward icon beside it)
     * 2) Tap "Forward"
     * 3) Search & pick targetChatName by name (exactly ONE option)
     * 4) Tap Send
     * 5) Verify message appears in target chat
     */
    suspend fun forwardMessage(
        selectionCriteria: String,
        targetChatName: String,
        startStep: Int = 1
    ): SkillRunResult {
        val traces = mutableListOf<TraceStep>()
        val a11y = AgentAccessibilityService.instance
            ?: return SkillRunResult(false, "Accessibility Service is OFF", traces)
        if (targetChatName.isBlank()) {
            return SkillRunResult(false, "Missing targetChatName for forward_message", traces)
        }
        val query = selectionCriteria.trim()
        var step = startStep

        // Step 1: Long-press matching message
        val lpAction = AgentAction(
            tool = "long_press_text",
            text = query.ifBlank { "test" },
            thought = "skill forward_message: select message",
            expect = ExpectSpec(elementAppears = "Forward")
        )
        val lpExec = runVerifiedStep(lpAction, step++, traces)
        if (!lpExec.first.ok) {
            // Fallback: try tapping an inline Forward icon directly
            val directFwd = runVerifiedStep(
                AgentAction(tool = "tap_text", text = "Forward", expect = ExpectSpec(screenChange = true)),
                step++,
                traces
            )
            if (!directFwd.first.ok) {
                return SkillRunResult(false, "Could not select message \"$query\" to forward", traces)
            }
        } else {
            // Step 2: Tap Forward menu item
            delay(350L)
            val fwdTap = runVerifiedStep(
                AgentAction(
                    tool = "tap_text",
                    text = "Forward",
                    thought = "skill forward_message: open Forward picker",
                    expect = ExpectSpec(screenChange = true)
                ),
                step++,
                traces
            )
            if (!fwdTap.first.ok) {
                return SkillRunResult(false, "Forward menu button not found", traces)
            }
        }

        delay(500L)
        // Step 3: Search or pick target chat name
        val directPick = a11y.tapByText(targetChatName)
        if (directPick == null) {
            val searchOk = searchInApp(targetChatName, startStep = step)
            traces.addAll(searchOk.steps)
            step += searchOk.steps.size
            delay(450L)
            val pickAfterSearch = runVerifiedStep(
                AgentAction(
                    tool = "tap_text",
                    text = targetChatName,
                    thought = "skill forward_message: pick target chat",
                    expect = ExpectSpec(screenChange = true)
                ),
                step++,
                traces
            )
            if (!pickAfterSearch.first.ok) {
                return SkillRunResult(false, "Could not find target chat \"$targetChatName\"", traces)
            }
        } else {
            traces.add(
                TraceStep(
                    stepNumber = step++,
                    thought = "skill forward_message: picked $directPick",
                    actionJson = AgentAction("tap_text", text = targetChatName).toJson().toString(),
                    actionSignature = "tap_text:$targetChatName",
                    toolOk = true,
                    toolDetail = "Picked \"$directPick\"",
                    verifyState = VerifyState.VERIFIED,
                    verifyNote = "target selected",
                    treeExcerpt = a11y.refreshTreeNow().toCompactText(8),
                    modelUsed = "skill:forward_message"
                )
            )
        }

        delay(450L)
        // Step 4: Tap Send
        val sendRes = runVerifiedStep(
            AgentAction(
                tool = "tap_send",
                thought = "skill forward_message: send forwarded message",
                expect = ExpectSpec(screenChange = true)
            ),
            step++,
            traces
        )
        if (!sendRes.first.ok) {
            return SkillRunResult(false, "Could not tap Send after selecting \"$targetChatName\"", traces)
        }

        // Step 5: Verify target chat shows the forwarded message
        delay(700L)
        val after = a11y.refreshTreeNow()
        val blob = after.nodes.joinToString(" ") { "${it.text} ${it.contentDescription}" }.lowercase()
        val confirmed = if (query.isNotBlank()) blob.contains(query.lowercase().take(12)) else sendRes.second.changed
        val note = if (confirmed) "Forwarded \"$query\" to \"$targetChatName\" (verified)" else "Forwarded to \"$targetChatName\" (unverified in tree)"
        DebugLog.info("Skill:Forward", note)
        return SkillRunResult(
            ok = sendRes.first.ok,
            detail = note,
            steps = traces,
            updatedNotes = mapOf("target_chat" to targetChatName, "forwarded_item" to query.ifBlank { "message" })
        )
    }

    suspend fun shareViaSheet(target: String, startStep: Int = 1): SkillRunResult {
        val traces = mutableListOf<TraceStep>()
        val a11y = AgentAccessibilityService.instance
            ?: return SkillRunResult(false, "Accessibility Service is OFF", traces)
        var step = startStep

        val shareTap = runVerifiedStep(
            AgentAction(
                tool = "tap_text",
                text = "Share",
                thought = "skill share_via_sheet: open share sheet",
                expect = ExpectSpec(screenChange = true)
            ),
            step++,
            traces
        )
        if (!shareTap.first.ok) {
            return SkillRunResult(false, "Share button not visible on screen", traces)
        }

        if (target.isBlank()) {
            return SkillRunResult(true, "Share sheet opened", traces)
        }
        delay(550L)
        var picked = runVerifiedStep(
            AgentAction(
                tool = "tap_text",
                text = target,
                thought = "skill share_via_sheet: pick $target",
                expect = ExpectSpec(screenChange = true)
            ),
            step++,
            traces
        )
        if (!picked.first.ok) {
            // Try scrolling the share sheet once
            runVerifiedStep(AgentAction(tool = "scroll", direction = "down"), step++, traces)
            delay(350L)
            picked = runVerifiedStep(
                AgentAction(tool = "tap_text", text = target, expect = ExpectSpec(screenChange = true)),
                step++,
                traces
            )
        }
        if (!picked.first.ok) {
            return SkillRunResult(false, "Target \"$target\" not found in share sheet", traces)
        }
        delay(600L)
        // If a send button appears in the receiving chat (e.g. Telegram Saved Messages), tap it
        if (a11y.refreshTreeNow().nodes.any { it.contentDescription.contains("send", true) || it.text.equals("Send", true) }) {
            runVerifiedStep(AgentAction(tool = "tap_send", expect = ExpectSpec(screenChange = true)), step, traces)
        }
        return SkillRunResult(
            ok = true,
            detail = "Shared via sheet to \"$target\"",
            steps = traces,
            updatedNotes = mapOf("shared_target" to target)
        )
    }

    suspend fun waitForDownload(fileName: String, timeoutSec: Int = 20, startStep: Int = 1): SkillRunResult {
        val traces = mutableListOf<TraceStep>()
        val a11y = AgentAccessibilityService.instance
            ?: return SkillRunResult(false, "Accessibility Service is OFF", traces)
        val needle = fileName.trim().lowercase()
        val deadline = System.currentTimeMillis() + timeoutSec.coerceIn(5, 45) * 1_000L
        var sawProgress = false
        val t0 = System.currentTimeMillis()

        while (System.currentTimeMillis() < deadline) {
            val snap = a11y.refreshTreeNow()
            val blob = snap.nodes.joinToString(" ") { "${it.text} ${it.contentDescription}" }.lowercase()
            val progressHit = blob.contains("downloading") || blob.contains("mb/s") || blob.contains("kb/s") || Regex("\\b\\d{1,2}%\\b").containsMatchIn(blob)
            if (progressHit) sawProgress = true
            val completeHit = (blob.contains("completed") || blob.contains("downloaded") || blob.contains("100%") || blob.contains("saved to")) &&
                (needle.isBlank() || blob.contains(needle))
            if (completeHit) {
                traces.add(
                    TraceStep(
                        stepNumber = startStep,
                        thought = "skill wait_for_download: detected completion",
                        actionJson = AgentAction("wait_for_download", text = fileName, seconds = timeoutSec).toJson().toString(),
                        actionSignature = "wait_for_download:$fileName",
                        toolOk = true,
                        toolDetail = "Download completed${if (fileName.isNotBlank()) " ($fileName)" else ""}",
                        verifyState = VerifyState.VERIFIED,
                        verifyNote = "completion text visible",
                        treeExcerpt = snap.toCompactText(8),
                        latencyMs = System.currentTimeMillis() - t0,
                        modelUsed = "skill:wait_for_download"
                    )
                )
                return SkillRunResult(true, "Download completed${if (fileName.isNotBlank()) " for $fileName" else ""}", traces)
            }
            delay(1_200L)
        }

        val note = if (sawProgress) "Download still in progress after ${timeoutSec}s" else "No download completion indicator detected within ${timeoutSec}s"
        traces.add(
            TraceStep(
                stepNumber = startStep,
                thought = "skill wait_for_download: timeout",
                actionJson = AgentAction("wait_for_download", text = fileName, seconds = timeoutSec).toJson().toString(),
                actionSignature = "wait_for_download:$fileName",
                toolOk = false,
                toolDetail = note,
                verifyState = VerifyState.UNVERIFIED,
                verifyNote = "timeout",
                treeExcerpt = a11y.refreshTreeNow().toCompactText(8),
                latencyMs = System.currentTimeMillis() - t0,
                modelUsed = "skill:wait_for_download"
            )
        )
        return SkillRunResult(false, note, traces)
    }

    suspend fun scrollToFind(query: String, maxScrolls: Int = 6, startStep: Int = 1): SkillRunResult {
        val traces = mutableListOf<TraceStep>()
        val a11y = AgentAccessibilityService.instance
            ?: return SkillRunResult(false, "Accessibility Service is OFF", traces)
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return SkillRunResult(false, "Missing text for scroll_to_find", traces)

        var step = startStep
        for (i in 0 until maxScrolls.coerceIn(1, 10)) {
            val snap = a11y.refreshTreeNow()
            if (snap.nodes.any { it.text.lowercase().contains(needle) || it.contentDescription.lowercase().contains(needle) }) {
                return SkillRunResult(true, "Found \"$query\" on screen after $i scroll(s)", traces, mapOf("found_item" to query))
            }
            val scrollRes = runVerifiedStep(
                AgentAction(
                    tool = "scroll",
                    direction = "down",
                    thought = "skill scroll_to_find: scroll for $query",
                    expect = ExpectSpec(elementAppears = query, screenChange = true)
                ),
                step++,
                traces
            )
            if (!scrollRes.second.changed && i >= 1) {
                return SkillRunResult(false, "Reached end of list without finding \"$query\"", traces)
            }
        }
        val finalFound = a11y.refreshTreeNow().nodes.any {
            it.text.lowercase().contains(needle) || it.contentDescription.lowercase().contains(needle)
        }
        return SkillRunResult(finalFound, if (finalFound) "Found \"$query\"" else "\"$query\" not found after $maxScrolls scrolls", traces)
    }

    suspend fun tapInlineButton(text: String, startStep: Int = 1): SkillRunResult {
        val traces = mutableListOf<TraceStep>()
        if (text.isBlank()) return SkillRunResult(false, "Missing button text", traces)
        val res = runVerifiedStep(
            AgentAction(
                tool = "tap_text",
                text = text,
                thought = "skill tap_inline_button: tap $text",
                expect = ExpectSpec(screenChange = true)
            ),
            startStep,
            traces
        )
        return SkillRunResult(res.first.ok, res.first.detail, traces)
    }

    suspend fun searchInApp(query: String, startStep: Int = 1): SkillRunResult {
        val traces = mutableListOf<TraceStep>()
        val a11y = AgentAccessibilityService.instance
            ?: return SkillRunResult(false, "Accessibility Service is OFF", traces)
        if (query.isBlank()) return SkillRunResult(false, "Missing search query", traces)
        var step = startStep

        // Open search box if no EditText is currently visible
        val snap = a11y.refreshTreeNow()
        val hasInput = snap.nodes.any { it.editable || it.className.contains("EditText", ignoreCase = true) }
        if (!hasInput) {
            val tapSearch = runVerifiedStep(
                AgentAction(tool = "tap_text", text = "Search", expect = ExpectSpec(screenChange = true)),
                step++,
                traces
            )
            if (!tapSearch.first.ok) {
                return SkillRunResult(false, "No search button or input found", traces)
            }
            delay(350L)
        }

        val typed = runVerifiedStep(
            AgentAction(
                tool = "type_text",
                text = query,
                thought = "skill search_in_app: enter query",
                expect = ExpectSpec(textVisible = query)
            ),
            step++,
            traces
        )
        if (!typed.first.ok) {
            return SkillRunResult(false, "Failed to type search query \"$query\"", traces)
        }
        delay(300L)
        runVerifiedStep(
            AgentAction(
                tool = "submit_enter",
                thought = "skill search_in_app: submit search",
                expect = ExpectSpec(screenChange = true)
            ),
            step,
            traces
        )
        return SkillRunResult(
            ok = true,
            detail = "Searched in app for \"$query\"",
            steps = traces,
            updatedNotes = mapOf("last_search" to query)
        )
    }

    private suspend fun runVerifiedStep(
        action: AgentAction,
        stepNum: Int,
        traces: MutableList<TraceStep>
    ): Pair<ToolExecResult, VerificationResult> {
        val a11y = AgentAccessibilityService.instance
        val before = a11y?.refreshTreeNow() ?: AgentAccessibilityService.liveTree.value
        val marker = verifier.captureMarker(before)
        val t0 = System.currentTimeMillis()
        val exec = toolRegistry.executeSuspend(action)
        val check = verifier.verifyAction(action, before, null, marker = marker, expect = action.expect)
        traces.add(
            TraceStep(
                stepNumber = stepNum,
                thought = action.thought.orEmpty(),
                actionJson = action.toJson().toString(),
                actionSignature = action.signature(),
                toolOk = exec.ok,
                toolDetail = exec.detail,
                verifyState = check.state,
                verifyNote = check.note,
                treeExcerpt = check.afterTree.toCompactText(10),
                latencyMs = System.currentTimeMillis() - t0,
                modelUsed = "skill"
            )
        )
        return exec to check
    }
}
