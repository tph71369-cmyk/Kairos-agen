package com.kairos.agent.teach

import com.kairos.agent.core.DebugLog
import com.kairos.agent.device.AgentAccessibilityService
import com.kairos.agent.device.UiSnapshot
import kotlinx.coroutines.delay
import java.util.Locale

enum class GateState(val wireName: String) {
    NONE("none"),
    JOINED("joined"),
    PENDING_APPROVAL("pending_approval"),
    RETRY_CAP_REACHED("retry_cap_reached"),
    FAILED("failed")
}

enum class GateButtonType {
    NONE,
    JOIN,
    REQUEST_TO_JOIN,
    REFRESH
}

data class ChannelGateDetection(
    val detected: Boolean,
    val inviteLinks: List<String> = emptyList(),
    val channelHandles: List<String> = emptyList(),
    val buttonType: GateButtonType = GateButtonType.NONE,
    val buttonLabel: String = "",
    val refreshLabel: String = "",
    val promptSummary: String = ""
)

data class ChannelGateResult(
    val state: GateState,
    val detail: String,
    val attempts: Int = 0,
    val buttonTapped: String = "",
    val inviteTarget: String = ""
)

/**
 * Handles Telegram force-subscribe / channel-join gates deterministically with a strict retry cap
 * (prevents 27-step join loops).
 *
 * - Detects join prompts, invite links (`t.me/+...` or `@channel`), and buttons (`Join`,
 *   `Join Channel`, `Join Group`, `Request to Join`, `Apply to Join`).
 * - `Join` / `Join Channel`: tap once, wait to settle, return to bot chat, tap `Try Again` /
 *   `Check` / `Refresh` if present, re-scan.
 * - `Request to Join` / `Apply to Join`: tap once, record [GateState.PENDING_APPROVAL], and exit
 *   cleanly without looping.
 */
object ChannelGateHandler {

    const val MAX_GATE_RETRIES = 2
    private const val SETTLE_DELAY_MS = 1_100L
    private const val RECHECK_DELAY_MS = 900L

    private val inviteLinkRegex = Regex("""(?:https?://)?t\.me/(?:\+[A-Za-z0-9_-]{4,}|joinchat/[A-Za-z0-9_-]{4,}|[A-Za-z0-9_]{4,})""", RegexOption.IGNORE_CASE)
    private val channelHandleRegex = Regex("""@([A-Za-z][A-Za-z0-9_]{3,31})""")

    private val gatePromptKeywords = listOf(
        "join our channel",
        "join the channel",
        "join channel",
        "join group",
        "join to continue",
        "join to use",
        "subscribe to",
        "must join",
        "please join",
        "request to join",
        "apply to join",
        "waiting for approval",
        "pending approval",
        "channel join"
    )

    private val requestJoinLabels = listOf(
        "request to join",
        "apply to join",
        "request join",
        "ask to join"
    )

    private val directJoinLabels = listOf(
        "join channel",
        "join group",
        "join chat",
        "join"
    )

    private val refreshLabels = listOf(
        "try again",
        "check",
        "refresh",
        "i joined",
        "joined",
        "done",
        "verify"
    )

    /**
     * Pure-logic gate detector over visible screen strings.
     */
    fun detect(screenTexts: List<String>): ChannelGateDetection {
        val cleaned = screenTexts.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return ChannelGateDetection(detected = false)

        val joinedText = cleaned.joinToString("\n")
        val lowerBlob = joinedText.lowercase(Locale.US)

        val invites = inviteLinkRegex.findAll(joinedText)
            .map { it.value.trimEnd('.', ',', ';', ')', ']') }
            .distinct()
            .toList()
        val handles = channelHandleRegex.findAll(joinedText)
            .map { "@${it.groupValues[1]}" }
            .distinct()
            .toList()

        val hasPendingApprovalText = "request sent" in lowerBlob ||
            "pending approval" in lowerBlob ||
            "waiting for admin approval" in lowerBlob ||
            "waiting for approval" in lowerBlob

        val requestBtn = cleaned.firstOrNull { txt ->
            val low = txt.lowercase(Locale.US)
            requestJoinLabels.any { lbl -> low == lbl || (low.length <= 28 && lbl in low) }
        }
        val joinBtn = cleaned.firstOrNull { txt ->
            val low = txt.lowercase(Locale.US)
            directJoinLabels.any { lbl -> low == lbl || (lbl != "join" && low.length <= 28 && lbl in low) }
        }
        val refreshBtn = cleaned.firstOrNull { txt ->
            val low = txt.lowercase(Locale.US)
            refreshLabels.any { lbl -> low == lbl || (low.length <= 24 && lbl in low) }
        }

        val hasPrompt = gatePromptKeywords.any { it in lowerBlob } || hasPendingApprovalText
        val detected = hasPrompt ||
            requestBtn != null ||
            (joinBtn != null && (invites.isNotEmpty() || handles.isNotEmpty() || refreshBtn != null)) ||
            (refreshBtn != null && (invites.isNotEmpty() || handles.isNotEmpty()) && hasPrompt)

        if (!detected) return ChannelGateDetection(detected = false)

        val (btnType, btnLabel) = when {
            requestBtn != null -> GateButtonType.REQUEST_TO_JOIN to requestBtn
            joinBtn != null -> GateButtonType.JOIN to joinBtn
            refreshBtn != null -> GateButtonType.REFRESH to refreshBtn
            else -> GateButtonType.NONE to ""
        }

        val promptSummary = cleaned.firstOrNull { txt ->
            val low = txt.lowercase(Locale.US)
            gatePromptKeywords.any { it in low }
        }?.take(100)
            ?: invites.firstOrNull()
            ?: handles.firstOrNull()
            ?: btnLabel

        return ChannelGateDetection(
            detected = true,
            inviteLinks = invites,
            channelHandles = handles,
            buttonType = btnType,
            buttonLabel = btnLabel,
            refreshLabel = refreshBtn.orEmpty(),
            promptSummary = promptSummary
        )
    }

    /** Convenience overload reading text & contentDescription from a [UiSnapshot]. */
    fun detect(snapshot: UiSnapshot): ChannelGateDetection {
        val texts = snapshot.nodes.flatMap { node ->
            listOfNotNull(
                node.text.takeIf { it.isNotBlank() },
                node.contentDescription.takeIf { it.isNotBlank() }
            )
        }
        return detect(texts)
    }

    /**
     * Resolves a detected channel-join gate using [a11y] with a strict retry cap ([maxRetries]).
     */
    suspend fun handleIfPresent(
        a11y: AgentAccessibilityService,
        maxRetries: Int = MAX_GATE_RETRIES,
        onProgress: (String) -> Unit = {}
    ): ChannelGateResult {
        val cappedRetries = maxRetries.coerceIn(1, MAX_GATE_RETRIES)
        var attempts = 0
        var lastTapped = ""
        var lastTarget = ""

        while (attempts < cappedRetries) {
            val snap = a11y.refreshTreeNow()
            val detection = detect(snap)
            if (!detection.detected) {
                return if (attempts == 0) {
                    ChannelGateResult(GateState.NONE, "No channel gate detected", attempts = 0)
                } else {
                    ChannelGateResult(
                        state = GateState.JOINED,
                        detail = "Channel gate cleared after $attempts attempt(s)",
                        attempts = attempts,
                        buttonTapped = lastTapped,
                        inviteTarget = lastTarget
                    )
                }
            }

            val lowerTexts = snap.nodes.joinToString(" ") { "${it.text} ${it.contentDescription}" }
                .lowercase(Locale.US)
            if ("request sent" in lowerTexts || "waiting for approval" in lowerTexts || "pending approval" in lowerTexts) {
                DebugLog.info("ChannelGate", "Pending approval already active: ${detection.promptSummary}")
                return ChannelGateResult(
                    state = GateState.PENDING_APPROVAL,
                    detail = "Channel join request is pending admin approval.",
                    attempts = attempts,
                    inviteTarget = detection.inviteLinks.firstOrNull() ?: detection.channelHandles.firstOrNull().orEmpty()
                )
            }

            attempts++
            lastTarget = detection.inviteLinks.firstOrNull() ?: detection.channelHandles.firstOrNull().orEmpty()
            DebugLog.info(
                "ChannelGate",
                "Attempt $attempts/$cappedRetries btn=${detection.buttonType} label=\"${detection.buttonLabel}\" invite=\"$lastTarget\""
            )

            when (detection.buttonType) {
                GateButtonType.REQUEST_TO_JOIN -> {
                    onProgress("Tapping \"${detection.buttonLabel}\" (approval required)…")
                    val tapped = a11y.tapByText(detection.buttonLabel)
                    lastTapped = tapped.orEmpty()
                    delay(SETTLE_DELAY_MS)
                    return if (tapped != null) {
                        ChannelGateResult(
                            state = GateState.PENDING_APPROVAL,
                            detail = "Tapped \"${detection.buttonLabel}\"; waiting for admin approval.",
                            attempts = attempts,
                            buttonTapped = tapped,
                            inviteTarget = lastTarget
                        )
                    } else {
                        ChannelGateResult(
                            state = GateState.FAILED,
                            detail = "Could not tap \"${detection.buttonLabel}\" button.",
                            attempts = attempts,
                            inviteTarget = lastTarget
                        )
                    }
                }

                GateButtonType.JOIN -> {
                    onProgress("Joining required channel (${detection.buttonLabel})…")
                    val tapped = a11y.tapByText(detection.buttonLabel)
                    lastTapped = tapped.orEmpty()
                    delay(SETTLE_DELAY_MS)
                    if (tapped != null) {
                        // Return to bot chat and tap Try Again / Check / Refresh if present.
                        a11y.pressBack()
                        delay(RECHECK_DELAY_MS)
                        val afterBack = a11y.refreshTreeNow()
                        val afterDetect = detect(afterBack)
                        if (afterDetect.refreshLabel.isNotBlank()) {
                            onProgress("Refreshing gate (${afterDetect.refreshLabel})…")
                            a11y.tapByText(afterDetect.refreshLabel)
                            delay(RECHECK_DELAY_MS)
                        }
                        val postSnap = a11y.refreshTreeNow()
                        val postDetect = detect(postSnap)
                        if (!postDetect.detected) {
                            return ChannelGateResult(
                                state = GateState.JOINED,
                                detail = "Joined channel and cleared gate.",
                                attempts = attempts,
                                buttonTapped = tapped,
                                inviteTarget = lastTarget
                            )
                        }
                        if (postDetect.buttonType == GateButtonType.REQUEST_TO_JOIN) {
                            continue
                        }
                    } else {
                        return ChannelGateResult(
                            state = GateState.FAILED,
                            detail = "Could not tap \"${detection.buttonLabel}\" button.",
                            attempts = attempts,
                            inviteTarget = lastTarget
                        )
                    }
                }

                GateButtonType.REFRESH -> {
                    onProgress("Rechecking channel gate (${detection.buttonLabel})…")
                    val tapped = a11y.tapByText(detection.buttonLabel)
                    lastTapped = tapped.orEmpty()
                    delay(RECHECK_DELAY_MS)
                    val postSnap = a11y.refreshTreeNow()
                    if (!detect(postSnap).detected) {
                        return ChannelGateResult(
                            state = GateState.JOINED,
                            detail = "Gate cleared after tapping \"${detection.buttonLabel}\".",
                            attempts = attempts,
                            buttonTapped = tapped.orEmpty(),
                            inviteTarget = lastTarget
                        )
                    }
                }

                GateButtonType.NONE -> {
                    val target = detection.inviteLinks.firstOrNull() ?: detection.channelHandles.firstOrNull()
                    if (!target.isNullOrBlank()) {
                        onProgress("Opening gate link $target…")
                        val tapped = a11y.tapByText(target)
                        lastTapped = tapped.orEmpty()
                        delay(SETTLE_DELAY_MS)
                        if (tapped == null) {
                            return ChannelGateResult(
                                state = GateState.FAILED,
                                detail = "Channel gate detected ($target) with no tappable join button.",
                                attempts = attempts,
                                inviteTarget = target
                            )
                        }
                    } else {
                        return ChannelGateResult(
                            state = GateState.FAILED,
                            detail = "Channel gate detected without join button or invite link.",
                            attempts = attempts
                        )
                    }
                }
            }
        }

        return ChannelGateResult(
            state = GateState.RETRY_CAP_REACHED,
            detail = "Channel gate persisted after $cappedRetries attempt(s); stopping to prevent join loop.",
            attempts = attempts,
            buttonTapped = lastTapped,
            inviteTarget = lastTarget
        )
    }
}
