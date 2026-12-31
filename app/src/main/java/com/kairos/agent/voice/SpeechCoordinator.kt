package com.kairos.agent.voice

import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/**
 * Single audio-output mutex & session gate ensuring AT MOST ONE voice/audio
 * output plays at a time across Android TextToSpeech, Gemini TTS, Sherpa, and
 * any active media/voice-note player.
 *
 * Session ordering guarantee:
 * - Starting a new session stops previous audio FIRST, then increments activeSessionId.
 * - Cancelling never invalidates the session just created by beginSession().
 * - A reply/utterance is stale ONLY when its sessionId is strictly lower than activeSessionId.
 */
class SpeechCoordinator {
    private val mutex = Mutex()
    private val sessionSeq = AtomicLong(1L)

    @Volatile
    private var activeUtteranceId: String? = null

    @Volatile
    var activeMediaStopper: (() -> Unit)? = null

    fun currentSessionId(): Long = sessionSeq.get()

    fun currentUtteranceId(): String? = activeUtteranceId

    fun isSessionActive(sessionId: Long): Boolean = sessionId >= sessionSeq.get()

    fun isStale(sessionId: Long): Boolean = sessionId < sessionSeq.get()

    /**
     * Stops previous audio outputs FIRST, then advances activeSessionId and returns
     * the new valid sessionId. Callers inside onStopPrevious MUST only stop engines
     * (never call cancelActiveSession), and even if they do, beginSession enforces
     * monotonic ownership so the returned ID is always active until a newer turn starts.
     */
    fun beginSession(reason: String, onStopPrevious: () -> Unit): Long {
        val prev = sessionSeq.get()
        activeUtteranceId = null
        stopAllOutputs(onStopPrevious)
        val next = sessionSeq.updateAndGet { cur -> maxOf(cur, prev) + 1L }
        DebugLog.info("SpeechCoord", "New session=$next reason=$reason")
        return next
    }

    /**
     * Cancels the active session (if it is not newer than [maxSessionToCancel]).
     * Never advances past a newly started session when invoked from a stale turn.
     */
    fun cancelActiveSession(
        reason: String,
        maxSessionToCancel: Long = Long.MAX_VALUE,
        onStopAll: () -> Unit
    ) {
        val cur = sessionSeq.get()
        if (cur > maxSessionToCancel) {
            DebugLog.info("SpeechCoord", "Skipped cancel reason=$reason (active=$cur > max=$maxSessionToCancel)")
            return
        }
        val next = sessionSeq.incrementAndGet()
        activeUtteranceId = null
        DebugLog.warn("SpeechCoord", "Cancelled session $cur -> $next reason=$reason")
        stopAllOutputs(onStopAll)
    }

    /**
     * Stops all active audio outputs WITHOUT advancing the session ID.
     * Safe to call inside an active turn (e.g. before synthesizing a voice message).
     */
    fun stopAudioOnly(reason: String, onStopAll: () -> Unit) {
        activeUtteranceId = null
        DebugLog.info("SpeechCoord", "Stop audio only reason=$reason (session=${sessionSeq.get()})")
        stopAllOutputs(onStopAll)
    }

    /**
     * Serializes all speech playback under one mutex. Drops utterances whose
     * sessionId is stale before and after acquiring the mutex.
     */
    suspend fun runExclusive(
        sessionId: Long,
        utteranceId: String,
        sourceTag: String,
        onStopAll: () -> Unit,
        block: suspend () -> String
    ): String {
        if (isStale(sessionId)) {
            DebugLog.info("SpeechCoord", "STALE audio dropped utterance=$utteranceId session=$sessionId (active=${sessionSeq.get()}) before lock")
            return DROPPED_STALE
        }
        return mutex.withLock {
            if (isStale(sessionId)) {
                DebugLog.info("SpeechCoord", "STALE audio dropped utterance=$utteranceId session=$sessionId (active=${sessionSeq.get()}) after lock")
                return@withLock DROPPED_STALE
            }
            stopAllOutputs(onStopAll)
            activeUtteranceId = utteranceId
            DebugLog.info("SpeechCoord", "START utterance=$utteranceId session=$sessionId source=$sourceTag")
            try {
                block()
            } finally {
                if (activeUtteranceId == utteranceId) {
                    activeUtteranceId = null
                }
                DebugLog.info("SpeechCoord", "END utterance=$utteranceId session=$sessionId source=$sourceTag")
            }
        }
    }

    private fun stopAllOutputs(onStopAll: () -> Unit) {
        runCatching { onStopAll() }
        runCatching { activeMediaStopper?.invoke() }
    }

    companion object {
        const val DROPPED_STALE = "dropped_stale"

        private val leakedPromptMarkers = listOf(
            "read aloud exactly",
            "do not answer:",
            "say only the following words",
            "with no reply, commentary, or extra text",
            "output one json object",
            "speak verbatim the user text"
        )

        fun containsLeakedPrompt(text: String): Boolean {
            val lower = text.lowercase()
            return leakedPromptMarkers.any { it in lower }
        }
    }
}
