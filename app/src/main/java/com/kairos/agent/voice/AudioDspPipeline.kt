package com.kairos.agent.voice

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Zero-allocation pure-Kotlin audio front-end tuned for Redmi Pad SE 4G (16 kHz mono):
 * 1. 2nd-order Butterworth high-pass filter (~100 Hz) removes AC/fan rumble, wind, and desk bumps.
 * 2. Soft-knee stationary noise suppressor attenuates steady low-level background hum.
 * 3. Speech-likelihood classifier (zero-crossing rate + RMS + transient crest factor) rejects
 *    pure hum, clicks, claps, and white noise before hitting Vosk or cloud STT.
 */
class AudioDspPipeline(
    sampleRateHz: Int = 16_000,
    cutoffHz: Float = 100f
) {
    // Biquad high-pass coefficients
    private val b0: Float
    private val b1: Float
    private val b2: Float
    private val a1: Float
    private val a2: Float

    private var x1 = 0f
    private var x2 = 0f
    private var y1 = 0f
    private var y2 = 0f

    @Volatile
    var enabled: Boolean = true

    @Volatile
    var lastSpeechLikelihood: Float = 0f
        private set

    init {
        val w0 = 2.0 * PI * cutoffHz.toDouble() / sampleRateHz.toDouble()
        val cosW0 = cos(w0)
        val alpha = sin(w0) / sqrt(2.0) // Butterworth Q = 0.7071
        val a0 = 1.0 + alpha
        b0 = (((1.0 + cosW0) / 2.0) / a0).toFloat()
        b1 = ((-(1.0 + cosW0)) / a0).toFloat()
        b2 = (((1.0 + cosW0) / 2.0) / a0).toFloat()
        a1 = ((-2.0 * cosW0) / a0).toFloat()
        a2 = ((1.0 - alpha) / a0).toFloat()
    }

    fun reset() {
        x1 = 0f
        x2 = 0f
        y1 = 0f
        y2 = 0f
        lastSpeechLikelihood = 0f
    }

    /**
     * Filters [frame] in-place (first [count] samples) and returns the estimated
     * speech likelihood in [0f..1f].
     */
    fun processInPlace(frame: ShortArray, count: Int, noiseFloorRms: Float): Float {
        if (count <= 0) return 0f

        var sumSq = 0.0
        var zeroCrossings = 0
        var prevSign = 0
        var peakAbs = 0f

        // Pass 1: 100 Hz biquad high-pass filter + stats
        for (i in 0 until count) {
            val raw = frame[i].toFloat()
            val out = if (enabled) {
                val y = b0 * raw + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                x2 = x1
                x1 = raw
                y2 = y1
                y1 = y
                y
            } else {
                raw
            }
            val clamped = out.coerceIn(-32768f, 32767f)
            frame[i] = clamped.toInt().toShort()

            sumSq += clamped.toDouble() * clamped.toDouble()
            val a = abs(clamped)
            if (a > peakAbs) peakAbs = a

            val sign = when {
                clamped > 25f -> 1
                clamped < -25f -> -1
                else -> prevSign
            }
            if (prevSign != 0 && sign != prevSign) zeroCrossings++
            if (sign != 0) prevSign = sign
        }

        val rms = sqrt(sumSq / count).toFloat()
        val zcr = zeroCrossings.toFloat() / count.toFloat()
        val crest = if (rms > 1f) peakAbs / rms else 1f
        val snr = if (noiseFloorRms > 1f) rms / noiseFloorRms else rms / 40f

        // Pass 2: Soft-knee noise suppression when frame is near ambient noise floor
        if (enabled && noiseFloorRms > 1f) {
            val knee = noiseFloorRms * 1.9f
            val suppressGain = when {
                rms >= knee -> 1.0f
                rms <= noiseFloorRms * 0.8f -> 0.18f
                else -> 0.18f + 0.82f * ((rms - noiseFloorRms * 0.8f) / max(1f, knee - noiseFloorRms * 0.8f))
            }
            if (suppressGain < 0.99f) {
                for (i in 0 until count) {
                    frame[i] = (frame[i] * suppressGain).toInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
            }
        }

        val likelihood = computeSpeechLikelihood(snr, zcr, crest)
        lastSpeechLikelihood = likelihood
        return likelihood
    }

    companion object {
        /**
         * Human speech at 16 kHz typically shows ZCR in [0.02..0.28], crest factor in [2.0..9.5],
         * and SNR > 2.2 above the stationary noise floor. Pure hum has very low ZCR/crest;
         * claps/clicks have extreme crest; hiss/white noise has very high ZCR.
         */
        fun computeSpeechLikelihood(snr: Float, zcr: Float, crestFactor: Float): Float {
            val snrScore = ((snr - 1.5f) / 3.5f).coerceIn(0f, 1f)
            val zcrScore = when {
                zcr < 0.01f -> 0.15f
                zcr in 0.02f..0.26f -> 1.0f
                zcr in 0.01f..0.02f -> 0.65f
                zcr in 0.26f..0.40f -> 0.55f
                else -> 0.15f
            }
            val crestScore = when {
                crestFactor < 1.3f -> 0.25f
                crestFactor in 1.8f..10.0f -> 1.0f
                crestFactor in 1.3f..1.8f -> 0.65f
                crestFactor in 10.0f..14.0f -> 0.6f
                else -> 0.2f // impulsive clap/tap
            }
            return min(1f, max(0f, snrScore * 0.50f + zcrScore * 0.30f + crestScore * 0.20f))
        }
    }
}
