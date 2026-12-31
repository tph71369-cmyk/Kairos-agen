package com.kairos.agent.voice

import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.core.WakeWordMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class WakeDecision(
    val accepted: Boolean,
    val commandText: String,
    val matchedWakeWord: Boolean,
    val reason: String,
    val windowRemainingSec: Int,
    val idleSeconds: Long
)

/**
 * Wake word gate + configurable follow-up window (10/30/60/120s, default 30s).
 * - "Hey Kairos <command>" in ONE utterance strips the wake word and runs the command immediately.
 * - Uses Settings wakePhrase, wakeVariants list, and wakeLenientMode (default ON, accepts "hey okay").
 * - Follow-up window restarts after every reply AND every accepted command, with live countdown Flow.
 * - Supports WakeWordMode: ALWAYS_REQUIRED / IDLE_N_MINUTES (default 5 min) / OFF.
 */
class WakeWordCoordinator(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    private val _voskAvailable = MutableStateFlow(false)
    val voskAvailable: StateFlow<Boolean> = _voskAvailable.asStateFlow()

    private val _followUpRemainingSec = MutableStateFlow(0)
    val followUpRemainingSec: StateFlow<Int> = _followUpRemainingSec.asStateFlow()

    @Volatile
    private var followUpExpiresAtMs: Long = 0L

    @Volatile
    private var lastInteractionAtMs: Long = System.currentTimeMillis()

    private var tickerJob: Job? = null

    init {
        val present = runCatching {
            Class.forName("org.vosk.Recognizer")
        }.isSuccess
        _voskAvailable.value = present
        DebugLog.info(
            "WakeWord",
            if (present) "Vosk Recognizer class bundled"
            else "Vosk Recognizer absent — using transcript wake check + follow-up window"
        )
    }

    fun setVoskReady(ready: Boolean) {
        _voskAvailable.value = ready
    }

    fun openFollowUpWindow(windowSeconds: Int) {
        val clamped = windowSeconds.coerceIn(10, 120)
        val now = System.currentTimeMillis()
        lastInteractionAtMs = now
        followUpExpiresAtMs = now + (clamped * 1_000L)
        _followUpRemainingSec.value = clamped
        startCountdownTicker()
    }

    fun markAcceptedCommand(windowSeconds: Int) {
        openFollowUpWindow(windowSeconds)
    }

    fun remainingFollowUpSeconds(): Int {
        val leftMs = followUpExpiresAtMs - System.currentTimeMillis()
        return if (leftMs <= 0L) 0 else ((leftMs + 999L) / 1_000L).toInt()
    }

    fun isInFollowUpWindow(): Boolean = System.currentTimeMillis() < followUpExpiresAtMs

    private fun startCountdownTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                val rem = remainingFollowUpSeconds()
                _followUpRemainingSec.value = rem
                if (rem <= 0) break
                delay(500L)
            }
        }
    }

    fun evaluate(
        rawText: String,
        settings: KairosSettings,
        isHighConfidenceFastCommand: (String) -> Boolean
    ): WakeDecision {
        val trimmed = rawText.trim()
        val now = System.currentTimeMillis()
        val windowRem = remainingFollowUpSeconds()
        val idleSec = ((now - lastInteractionAtMs).coerceAtLeast(0L)) / 1_000L
        val idleLimitSec = settings.wakeIdleMinutes.coerceAtLeast(1) * 60L

        // 1. Mode OFF: never ignore speech
        if (settings.wakeWordMode == WakeWordMode.OFF || !settings.wakeWordEnabled) {
            openFollowUpWindow(settings.followUpWindowSec)
            return WakeDecision(
                accepted = true,
                commandText = trimmed,
                matchedWakeWord = false,
                reason = "wake_mode_off",
                windowRemainingSec = settings.followUpWindowSec,
                idleSeconds = idleSec
            )
        }

        // 2. Active wake phrase ("Hey Kairos <command>" in one sentence)
        val strippedAfterWake = stripLeadingWakeWord(trimmed, settings)
        if (strippedAfterWake != null) {
            val cmd = strippedAfterWake.ifBlank { settings.wakePhrase.ifBlank { "hey kairos" } }
            openFollowUpWindow(settings.followUpWindowSec)
            return WakeDecision(
                accepted = true,
                commandText = cmd,
                matchedWakeWord = true,
                reason = "wake_phrase_matched",
                windowRemainingSec = settings.followUpWindowSec,
                idleSeconds = idleSec
            )
        }

        // 3. Inside follow-up window
        if (windowRem > 0) {
            openFollowUpWindow(settings.followUpWindowSec)
            return WakeDecision(
                accepted = true,
                commandText = trimmed,
                matchedWakeWord = false,
                reason = "inside_follow_up(${windowRem}s)",
                windowRemainingSec = settings.followUpWindowSec,
                idleSeconds = idleSec
            )
        }

        // 4. Mode IDLE_N_MINUTES: accept before idle timeout OR if high-confidence fast command
        if (settings.wakeWordMode == WakeWordMode.IDLE_N_MINUTES) {
            if (idleSec < idleLimitSec) {
                openFollowUpWindow(settings.followUpWindowSec)
                return WakeDecision(
                    accepted = true,
                    commandText = trimmed,
                    matchedWakeWord = false,
                    reason = "not_idle(${idleSec}s<${idleLimitSec}s)",
                    windowRemainingSec = settings.followUpWindowSec,
                    idleSeconds = idleSec
                )
            }
            if (isHighConfidenceFastCommand(trimmed)) {
                openFollowUpWindow(settings.followUpWindowSec)
                return WakeDecision(
                    accepted = true,
                    commandText = trimmed,
                    matchedWakeWord = false,
                    reason = "fast_path_bypass",
                    windowRemainingSec = settings.followUpWindowSec,
                    idleSeconds = idleSec
                )
            }
        }

        val reason = if (settings.wakeWordMode == WakeWordMode.ALWAYS_REQUIRED) {
            "always_required_no_wake_phrase"
        } else {
            "idle_exceeded(${idleSec}s>=${idleLimitSec}s)_and_not_fast_path"
        }
        DebugLog.info(
            "WakeWord",
            "Ignored \"$trimmed\" reason=$reason windowRemaining=${windowRem}s mode=${settings.wakeWordMode.name}"
        )
        return WakeDecision(
            accepted = false,
            commandText = trimmed,
            matchedWakeWord = false,
            reason = reason,
            windowRemainingSec = windowRem,
            idleSeconds = idleSec
        )
    }

    /**
     * Checks whether a raw Vosk hypothesis matches configured wake phrase, variants, or lenient mode.
     */
    fun matchesWakeHypothesis(hypothesis: String, settings: KairosSettings): Boolean {
        val h = hypothesis.trim().lowercase()
        if (h.isEmpty()) return false
        if (stripLeadingWakeWord(h, settings) != null) return true
        if (settings.wakeLenientMode && (h.contains("hey okay") || h.contains("okay hey") || h.contains("hey ok") || h == "okay")) {
            return true
        }
        val variants = settings.parsedWakeVariants() + listOf(settings.wakePhrase.trim().lowercase())
        return variants.any { it.isNotBlank() && h.contains(it) }
    }

    /**
     * Strips leading wake word using Settings wakePhrase + variants + lenient "hey okay".
     */
    fun stripLeadingWakeWord(raw: String, settings: KairosSettings): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val wakeTokens = linkedSetOf<String>()
        val main = settings.wakePhrase.trim().lowercase()
        if (main.isNotEmpty()) {
            wakeTokens.add(Regex.escape(main).replace("\\ ", "\\s+"))
            // Also allow bare tail word (e.g. "kairos" from "hey kairos")
            val words = main.split(Regex("\\s+"))
            if (words.size >= 2) {
                wakeTokens.add(Regex.escape(words.drop(1).joinToString(" ")).replace("\\ ", "\\s+"))
            }
        }
        settings.parsedWakeVariants().forEach { v ->
            wakeTokens.add(Regex.escape(v).replace("\\ ", "\\s+"))
        }

        if (wakeTokens.isNotEmpty()) {
            val alt = wakeTokens.joinToString("|")
            val pattern = Regex(
                pattern = "^(?:(?:oh|uh|um|ah)[,\\s]+)?(?:(?:hey|hi|ok|okay|yo|hello|a)[,\\s.!?-]+)?(?:$alt)\\b[,:.!?\\s-]*",
                options = setOf(RegexOption.IGNORE_CASE)
            )
            val match = pattern.find(trimmed)
            if (match != null && match.range.first == 0) {
                return trimmed.substring(match.range.last + 1).trim()
            }
        }

        if (settings.wakeLenientMode) {
            val lenientPattern = Regex(
                pattern = "^(?:hey[,\\s.!?-]+(?:okay|ok)|okay[,\\s.!?-]+hey)\\b[,:.!?\\s-]*",
                options = setOf(RegexOption.IGNORE_CASE)
            )
            val match = lenientPattern.find(trimmed)
            if (match != null && match.range.first == 0) {
                return trimmed.substring(match.range.last + 1).trim()
            }
        }

        return null
    }
}
