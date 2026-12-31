package com.kairos.agent.skills

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

enum class AmbientTrack(val label: String, val description: String) {
    BROWN_NOISE("Brown Noise", "Deep warm rumble for ADHD & deep focus"),
    PINK_NOISE("Pink Noise", "Soft balanced hiss to mask hostel chatter"),
    SOFT_RAIN("Soft Rain", "Gentle rain shower texture"),
    LOFI_PAD("Warm Drone", "Subtle harmonic pad for calm reading")
}

data class AmbientAudioState(
    val isPlaying: Boolean = false,
    val track: AmbientTrack = AmbientTrack.BROWN_NOISE,
    val volume: Float = 0.45f
)

/**
 * Lightweight, 100% offline procedural ambient audio mixer.
 * Zero bundled MP3 bloat, zero ads, zero network usage — uses one small daemon thread.
 */
object AmbientAudioEngine {
    private const val SAMPLE_RATE = 22_050
    private const val BUFFER_SAMPLES = 2_048

    private val _state = MutableStateFlow(AmbientAudioState())
    val state: StateFlow<AmbientAudioState> = _state.asStateFlow()

    private val running = AtomicBoolean(false)
    @Volatile private var worker: Thread? = null
    @Volatile private var currentTrack: AmbientTrack = AmbientTrack.BROWN_NOISE
    @Volatile private var currentVolume: Float = 0.45f

    fun toggle(track: AmbientTrack = _state.value.track): Boolean {
        return if (running.get() && _state.value.track == track) {
            stop()
            false
        } else {
            start(track)
            true
        }
    }

    fun selectTrack(track: AmbientTrack) {
        currentTrack = track
        _state.value = _state.value.copy(track = track)
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        currentVolume = clamped
        _state.value = _state.value.copy(volume = clamped)
    }

    fun start(track: AmbientTrack = _state.value.track) {
        currentTrack = track
        _state.value = _state.value.copy(isPlaying = true, track = track)
        if (!running.compareAndSet(false, true)) return

        val t = Thread {
            var audioTrack: AudioTrack? = null
            try {
                val minBufBytes = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(BUFFER_SAMPLES * 2)
                audioTrack = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                audioTrack.play()
                val pcm = ShortArray(BUFFER_SAMPLES)
                val gen = ProceduralNoiseGenerator()
                while (running.get() && !Thread.currentThread().isInterrupted) {
                    gen.fillBuffer(pcm, currentTrack, currentVolume)
                    audioTrack.write(pcm, 0, pcm.size)
                }
            } catch (_: Throwable) {
                // Gracefully exit on JVM unit tests / audio hardware busy
            } finally {
                runCatching { audioTrack?.stop() }
                runCatching { audioTrack?.release() }
                running.set(false)
                _state.value = _state.value.copy(isPlaying = false)
            }
        }.apply {
            isDaemon = true
            name = "KairosAmbientAudio"
        }
        worker = t
        t.start()
    }

    fun stop() {
        running.set(false)
        worker?.interrupt()
        worker = null
        _state.value = _state.value.copy(isPlaying = false)
    }
}

/** Pure Kotlin DSP sample generator (unit-testable with zero Android dependencies). */
class ProceduralNoiseGenerator(seed: Long = 42L) {
    private val rng = Random(seed)
    private var brownLast = 0.0
    private var b0 = 0.0; private var b1 = 0.0; private var b2 = 0.0
    private var phase = 0.0
    private var dropEnv = 0.0

    fun fillBuffer(out: ShortArray, track: AmbientTrack, volume: Float, sampleRate: Int = 22_050) {
        val vol = volume.coerceIn(0f, 1f)
        for (i in out.indices) {
            val white = rng.nextDouble() * 2.0 - 1.0
            val sample = when (track) {
                AmbientTrack.BROWN_NOISE -> {
                    brownLast = (brownLast + 0.02 * white) / 1.02
                    (brownLast * 3.2).coerceIn(-1.0, 1.0)
                }
                AmbientTrack.PINK_NOISE -> {
                    b0 = 0.997 * b0 + white * 0.029
                    b1 = 0.985 * b1 + white * 0.032
                    b2 = 0.950 * b2 + white * 0.048
                    ((b0 + b1 + b2 + white * 0.05) * 0.7).coerceIn(-1.0, 1.0)
                }
                AmbientTrack.SOFT_RAIN -> {
                    brownLast = (brownLast + 0.03 * white) / 1.03
                    if (rng.nextDouble() < 0.0018) dropEnv = 0.35 + rng.nextDouble() * 0.45
                    dropEnv *= 0.985
                    ((brownLast * 2.4) + white * dropEnv * 0.18).coerceIn(-1.0, 1.0)
                }
                AmbientTrack.LOFI_PAD -> {
                    phase += 2.0 * PI * 110.0 / sampleRate
                    val base = sin(phase) * 0.35 + sin(phase * 1.5) * 0.22 + sin(phase * 2.0) * 0.12
                    brownLast = (brownLast + 0.015 * white) / 1.015
                    (base + brownLast * 0.4).coerceIn(-1.0, 1.0)
                }
            }
            out[i] = (sample * vol * 16_000.0).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}
