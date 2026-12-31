package com.kairos.agent.voice

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

data class SpeakerVerifyResult(
    val accepted: Boolean,
    val similarity: Float,
    val reason: String
)

/**
 * Lightweight on-device speaker verification ("listen ONLY to my voice").
 * Extracts a compact 20-dim L2-normalized acoustic voiceprint (fundamental pitch F0 stats,
 * 12 Goertzel log-band energies across 120–4200 Hz, ZCR, spectral centroid & rolloff proxies,
 * crest factor, and voiced frame ratio). Zero external .onnx model files, <5 ms per utterance.
 */
class SpeakerVerifier(context: Context? = null) {
    private val prefs: SharedPreferences? =
        context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    private var enrolledVector: FloatArray? = loadVector()

    private val _isEnrolled = MutableStateFlow(enrolledVector != null)
    val isEnrolled: StateFlow<Boolean> = _isEnrolled.asStateFlow()

    private val _lastScore = MutableStateFlow(0f)
    val lastScore: StateFlow<Float> = _lastScore.asStateFlow()

    fun enroll(pcmSamples: ShortArray, sampleRateHz: Int = 16_000): Boolean {
        val vec = extractVoiceprint(pcmSamples, sampleRateHz) ?: return false
        enrolledVector = vec
        _isEnrolled.value = true
        _lastScore.value = 1f
        saveVector(vec)
        return true
    }

    fun verify(
        pcmSamples: ShortArray,
        threshold: Float = DEFAULT_THRESHOLD,
        sampleRateHz: Int = 16_000
    ): SpeakerVerifyResult {
        val target = enrolledVector
            ?: return SpeakerVerifyResult(accepted = true, similarity = 1f, reason = "no_profile")
        val candidate = extractVoiceprint(pcmSamples, sampleRateHz)
            ?: return SpeakerVerifyResult(accepted = false, similarity = 0f, reason = "too_quiet")
        val score = cosineSimilarity(target, candidate)
        _lastScore.value = score
        val accepted = score >= threshold
        return SpeakerVerifyResult(
            accepted = accepted,
            similarity = score,
            reason = if (accepted) "matched" else "rejected(${"%.2f".format(score)}<${"%.2f".format(threshold)})"
        )
    }

    fun clear() {
        enrolledVector = null
        _isEnrolled.value = false
        _lastScore.value = 0f
        prefs?.edit()?.remove(KEY_VECTOR)?.apply()
    }

    private fun saveVector(vec: FloatArray) {
        prefs?.edit()?.putString(KEY_VECTOR, vec.joinToString(","))?.apply()
    }

    private fun loadVector(): FloatArray? {
        val raw = prefs?.getString(KEY_VECTOR, null) ?: return null
        val parts = raw.split(",").mapNotNull { it.toFloatOrNull() }
        return if (parts.size == VECTOR_DIM) parts.toFloatArray() else null
    }

    companion object {
        const val PREFS_NAME = "kairos_speaker_profile"
        private const val KEY_VECTOR = "voiceprint_v1"
        const val VECTOR_DIM = 20
        const val DEFAULT_THRESHOLD = 0.78f

        // 12 perceptually spaced vocal frequencies (Hz) covering male & female fundamentals + formants
        private val BAND_FREQS_HZ = floatArrayOf(
            130f, 185f, 260f, 360f, 500f, 680f,
            920f, 1250f, 1680f, 2250f, 3000f, 3900f
        )

        fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
            if (a.size != b.size || a.isEmpty()) return 0f
            var dot = 0.0
            var na = 0.0
            var nb = 0.0
            for (i in a.indices) {
                dot += a[i].toDouble() * b[i].toDouble()
                na += a[i].toDouble() * a[i].toDouble()
                nb += b[i].toDouble() * b[i].toDouble()
            }
            val denom = sqrt(na * nb)
            return if (denom <= 1e-9) 0f else (dot / denom).toFloat().coerceIn(-1f, 1f)
        }

        fun extractVoiceprint(samples: ShortArray, sampleRateHz: Int = 16_000): FloatArray? {
            val frameLen = 320 // 20 ms at 16 kHz
            if (samples.size < frameLen * 6) return null

            // Select active frames (top energy frames above modest floor)
            val totalFrames = samples.size / frameLen
            val frameRms = FloatArray(totalFrames)
            var maxRms = 0f
            for (f in 0 until totalFrames) {
                val off = f * frameLen
                var sumSq = 0.0
                for (i in 0 until frameLen) {
                    val v = samples[off + i].toDouble()
                    sumSq += v * v
                }
                val r = sqrt(sumSq / frameLen).toFloat()
                frameRms[f] = r
                if (r > maxRms) maxRms = r
            }
            if (maxRms < 120f) return null

            val energyGate = max(90f, maxRms * 0.22f)
            val bandSum = DoubleArray(BAND_FREQS_HZ.size)
            var zcrSum = 0.0
            var crestSum = 0.0
            var pitchSum = 0.0
            var pitchSqSum = 0.0
            var pitchCount = 0
            var centroidSum = 0.0
            var activeCount = 0
            var voicedCount = 0

            val minLag = (sampleRateHz / 320).coerceAtLeast(20) // ~320 Hz max pitch
            val maxLag = (sampleRateHz / 75).coerceAtMost(frameLen - 40) // ~75 Hz min pitch

            for (f in 0 until totalFrames) {
                val rms = frameRms[f]
                if (rms < energyGate) continue
                activeCount++
                val off = f * frameLen

                // ZCR + peak
                var zc = 0
                var peak = 0f
                for (i in 1 until frameLen) {
                    val cur = samples[off + i].toFloat()
                    val prev = samples[off + i - 1].toFloat()
                    if ((cur >= 0f && prev < 0f) || (cur < 0f && prev >= 0f)) zc++
                    val a = abs(cur)
                    if (a > peak) peak = a
                }
                zcrSum += zc.toDouble() / frameLen
                crestSum += (peak / max(1f, rms)).toDouble()

                // Goertzel magnitudes across 12 vocal bands
                var weightedFreq = 0.0
                var totalEnergy = 1e-6
                for (b in BAND_FREQS_HZ.indices) {
                    val e = goertzelPower(samples, off, frameLen, BAND_FREQS_HZ[b], sampleRateHz)
                    bandSum[b] += e
                    weightedFreq += e * BAND_FREQS_HZ[b]
                    totalEnergy += e
                }
                centroidSum += weightedFreq / totalEnergy

                // Autocorrelation pitch proxy
                var bestCorr = 0.0
                var bestLag = 0
                var energy0 = 1e-6
                for (i in 0 until frameLen - maxLag) {
                    val s = samples[off + i].toDouble()
                    energy0 += s * s
                }
                for (lag in minLag..maxLag step 2) {
                    var corr = 0.0
                    for (i in 0 until frameLen - maxLag) {
                        corr += samples[off + i].toDouble() * samples[off + i + lag].toDouble()
                    }
                    val norm = corr / energy0
                    if (norm > bestCorr) {
                        bestCorr = norm
                        bestLag = lag
                    }
                }
                if (bestCorr > 0.35 && bestLag > 0) {
                    voicedCount++
                    val f0 = sampleRateHz.toDouble() / bestLag.toDouble()
                    pitchSum += f0
                    pitchSqSum += f0 * f0
                    pitchCount++
                }
            }

            if (activeCount < 4) return null

            val out = FloatArray(VECTOR_DIM)
            // Log-normalized 12 band energies (spectral envelope / timbre)
            var meanBandLog = 0.0
            val bandLogs = DoubleArray(12)
            for (b in 0 until 12) {
                val lv = ln(1.0 + (bandSum[b] / activeCount) / 1e4)
                bandLogs[b] = lv
                meanBandLog += lv
            }
            meanBandLog /= 12.0
            for (b in 0 until 12) {
                // Subtract mean so profile is invariant to microphone loudness/distance
                out[b] = (bandLogs[b] - meanBandLog).toFloat()
            }

            val pitchMean = if (pitchCount > 0) pitchSum / pitchCount else 150.0
            val pitchStd = if (pitchCount > 1) {
                sqrt(max(0.0, (pitchSqSum / pitchCount) - (pitchMean * pitchMean)))
            } else 20.0
            val zcrMean = zcrSum / activeCount
            val crestMean = crestSum / activeCount
            val centroidMean = centroidSum / activeCount
            val voicedRatio = voicedCount.toDouble() / activeCount

            out[12] = ((pitchMean - 150.0) / 80.0).toFloat()
            out[13] = (pitchStd / 50.0).toFloat()
            out[14] = ((zcrMean - 0.10) * 6.0).toFloat()
            out[15] = ((crestMean - 3.5) / 2.5).toFloat()
            out[16] = ((centroidMean - 1100.0) / 700.0).toFloat()
            out[17] = (voicedRatio * 2.0 - 1.0).toFloat()
            // Relative low-vs-mid and mid-vs-high formants
            out[18] = ((bandLogs[1] + bandLogs[2] - bandLogs[5] - bandLogs[6]) * 0.4).toFloat()
            out[19] = ((bandLogs[5] + bandLogs[6] - bandLogs[9] - bandLogs[10]) * 0.4).toFloat()

            // L2 normalize
            var normSq = 0.0
            for (v in out) normSq += v.toDouble() * v.toDouble()
            val norm = sqrt(normSq)
            if (norm <= 1e-6) return null
            for (i in out.indices) out[i] = (out[i] / norm).toFloat()
            return out
        }

        private fun goertzelPower(
            samples: ShortArray,
            offset: Int,
            length: Int,
            targetFreqHz: Float,
            sampleRateHz: Int
        ): Double {
            val k = (0.5 + (length.toDouble() * targetFreqHz / sampleRateHz)).toInt()
            val w = (2.0 * PI * k) / length.toDouble()
            val coeff = 2.0 * cos(w)
            var q0: Double
            var q1 = 0.0
            var q2 = 0.0
            for (i in 0 until length) {
                val window = 0.54 - 0.46 * cos(2.0 * PI * i / (length - 1)) // Hamming window
                val x = samples[offset + i].toDouble() * window
                q0 = coeff * q1 - q2 + x
                q2 = q1
                q1 = q0
            }
            return q1 * q1 + q2 * q2 - q1 * q2 * coeff
        }
    }
}
