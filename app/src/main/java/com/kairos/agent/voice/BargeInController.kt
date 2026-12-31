package com.kairos.agent.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class BargeInState(
    val interruptCount: Int = 0,
    val lastInterruptedAtMs: Long = 0L,
    val followUpActive: Boolean = false
)

/**
 * Coordinates instant interruptible TTS cut-off ("barge-in") so speaking, waving,
 * palm-pushing, or tapping the emblem interrupts Kairos mid-sentence naturally.
 */
object BargeInController {
    private val _state = MutableStateFlow(BargeInState())
    val state: StateFlow<BargeInState> = _state.asStateFlow()

    @Volatile private var onStopSpeech: (() -> Unit)? = null
    @Volatile private var onOpenFollowUpMic: (() -> Unit)? = null

    fun registerHooks(stopSpeech: () -> Unit, openFollowUpMic: () -> Unit) {
        onStopSpeech = stopSpeech
        onOpenFollowUpMic = openFollowUpMic
    }

    /** Stops ongoing TTS immediately and optionally opens a short follow-up listening window. */
    fun interrupt(openMicAfter: Boolean = true, nowMs: Long = System.currentTimeMillis()): Boolean {
        val stop = onStopSpeech ?: return false
        runCatching { stop() }
        if (openMicAfter) {
            runCatching { onOpenFollowUpMic?.invoke() }
        }
        _state.value = BargeInState(
            interruptCount = _state.value.interruptCount + 1,
            lastInterruptedAtMs = nowMs,
            followUpActive = openMicAfter
        )
        return true
    }

    fun clearFollowUp() {
        _state.value = _state.value.copy(followUpActive = false)
    }
}
