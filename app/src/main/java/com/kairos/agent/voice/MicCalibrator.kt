package com.kairos.agent.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.MicAudioSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

data class SourceMetrics(
    val source: MicAudioSource,
    val speechRms: Float,
    val noiseFloorRms: Float,
    val speechPeak: Int,
    val snrDb: Float,
    val available: Boolean
)

data class MicCalibrationResult(
    val chosenSource: MicAudioSource,
    val startGate: Float,
    val gain: Float,
    val noiseFloorRms: Float,
    val voiceRecMetrics: SourceMetrics,
    val unprocessedMetrics: SourceMetrics,
    val summary: String
)

/**
 * Guided Mic Calibration wizard:
 * - Phase 1: Speak normally for 5 seconds (measures speech energy on BOTH VOICE_RECOGNITION & UNPROCESSED)
 * - Phase 2: Stay silent for 3 seconds (measures noise floor on BOTH sources)
 * - Picks whichever AudioSource gives the higher speech-to-noise ratio (SNR) and computes gate + gain.
 */
object MicCalibrator {

    @SuppressLint("MissingPermission")
    suspend fun runCalibration(
        onProgress: (String) -> Unit
    ): MicCalibrationResult? = withContext(Dispatchers.IO) {
        onProgress("Speak normally for 5 seconds (VOICE_RECOGNITION)…")
        val vrSpeech = sampleRms(MicAudioSource.VOICE_RECOGNITION, durationMs = 2_500L)
        onProgress("Keep speaking for 2.5 more seconds (UNPROCESSED)…")
        val upSpeech = sampleRms(MicAudioSource.UNPROCESSED, durationMs = 2_500L)

        onProgress("Stay completely silent for 3 seconds…")
        val vrNoise = sampleRms(MicAudioSource.VOICE_RECOGNITION, durationMs = 1_500L)
        val upNoise = sampleRms(MicAudioSource.UNPROCESSED, durationMs = 1_500L)

        if (vrSpeech == null && upSpeech == null) return@withContext null

        val vrMetrics = buildMetrics(MicAudioSource.VOICE_RECOGNITION, vrSpeech, vrNoise)
        val upMetrics = buildMetrics(MicAudioSource.UNPROCESSED, upSpeech, upNoise)

        val winner = when {
            !vrMetrics.available -> upMetrics
            !upMetrics.available -> vrMetrics
            upMetrics.snrDb > vrMetrics.snrDb + 1.5f -> upMetrics
            else -> vrMetrics
        }

        val floor = winner.noiseFloorRms.coerceIn(10f, 1500f)
        val startGate = max(
            AgentConfig.VAD_MIN_START_GATE.toFloat(),
            max(floor * 4.5f, floor + ((winner.speechRms - floor) * 0.28f))
        )
        val targetPeak = Short.MAX_VALUE * AgentConfig.AUDIO_TARGET_PEAK_FS
        val gain = if (winner.speechPeak > 0) {
            min(AgentConfig.AUDIO_MAX_SOFTWARE_GAIN, max(1f, targetPeak / winner.speechPeak.toFloat()))
        } else 4f

        val summary = buildString {
            append("Selected ${winner.source.label} ")
            append("(SNR ${"%.1f".format(winner.snrDb)} dB vs ")
            val other = if (winner.source == MicAudioSource.VOICE_RECOGNITION) upMetrics else vrMetrics
            append("${if (other.available) "${"%.1f".format(other.snrDb)} dB" else "n/a"}). ")
            append("Gate=${"%.0f".format(startGate)}, Gain=${"%.1f".format(gain)}x, Floor=${"%.0f".format(floor)}.")
        }
        DebugLog.info("MicCal", summary)

        MicCalibrationResult(
            chosenSource = winner.source,
            startGate = startGate,
            gain = gain,
            noiseFloorRms = floor,
            voiceRecMetrics = vrMetrics,
            unprocessedMetrics = upMetrics,
            summary = summary
        )
    }

    private fun buildMetrics(
        source: MicAudioSource,
        speech: Pair<Float, Int>?,
        noise: Pair<Float, Int>?
    ): SourceMetrics {
        if (speech == null || noise == null) {
            return SourceMetrics(source, 0f, 0f, 0, -99f, available = false)
        }
        val floor = max(noise.first, 1f)
        val sp = max(speech.first, 1f)
        val snr = (20.0 * log10((sp / floor).toDouble())).toFloat()
        return SourceMetrics(
            source = source,
            speechRms = sp,
            noiseFloorRms = floor,
            speechPeak = speech.second,
            snrDb = snr,
            available = true
        )
    }

    @SuppressLint("MissingPermission")
    private fun sampleRms(source: MicAudioSource, durationMs: Long): Pair<Float, Int>? {
        val sampleRate = AgentConfig.AUDIO_SAMPLE_RATE_HZ
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null

        val androidSrc = if (source == MicAudioSource.UNPROCESSED) {
            MediaRecorder.AudioSource.UNPROCESSED
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val rec = try {
            AudioRecord(
                androidSrc,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf * 2, 1280)
            )
        } catch (_: Throwable) {
            return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return null
        }

        val targetSamples = ((sampleRate * durationMs) / 1000L).toInt()
        val buf = ShortArray(320)
        var collected = 0
        var rmsSum = 0.0
        var frames = 0
        var peak = 0

        return try {
            rec.startRecording()
            while (collected < targetSamples) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) break
                collected += n
                rmsSum += AdaptiveVad.computeRms(buf, n)
                frames++
                for (i in 0 until n) {
                    val a = abs(buf[i].toInt())
                    if (a > peak) peak = a
                }
            }
            if (frames == 0) null else (rmsSum / frames).toFloat() to peak
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
    }
}
