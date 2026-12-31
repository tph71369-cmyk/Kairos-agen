package com.kairos.agent.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.kairos.agent.core.DebugLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class FocusState {
    NONE,
    GRANTED,
    DUCKED,
    PAUSED
}

/**
 * Coordinates transient audio focus for TTS replies.
 * Pauses or ducks on transient focus loss — never stops playback unexpectedly
 * and never mutates system ringer, DND, or STREAM_MUSIC volume.
 */
class AudioFocusCoordinator(context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _focusState = MutableStateFlow(FocusState.NONE)
    val focusState: StateFlow<FocusState> = _focusState.asStateFlow()

    private val listener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                _focusState.value = FocusState.GRANTED
                DebugLog.info("AudioFocus", "GAIN restored")
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                _focusState.value = FocusState.DUCKED
                DebugLog.info("AudioFocus", "Transient loss — ducking")
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS -> {
                _focusState.value = FocusState.PAUSED
                DebugLog.info("AudioFocus", "Focus loss ($change) — pausing cleanly")
            }
        }
    }

    private val focusRequest: AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setOnAudioFocusChangeListener(listener)
            .build()

    fun requestSpeechFocus(): Boolean {
        val result = audioManager.requestAudioFocus(focusRequest)
        val ok = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        _focusState.value = if (ok) FocusState.GRANTED else FocusState.PAUSED
        return ok
    }

    fun abandonFocus() {
        audioManager.abandonAudioFocusRequest(focusRequest)
        _focusState.value = FocusState.NONE
    }
}
