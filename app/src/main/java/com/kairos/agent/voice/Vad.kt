package com.kairos.agent.voice

import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class CapturedUtterance(
    val pcmSamples: ShortArray,
    val wavBytes: ByteArray,
    val durationMs: Long,
    val peakNormalized: Float,
    val noiseFloorRms: Float,
    val gainApplied: Float
)

/**
 * Adaptive energy VAD tailored for quiet tablet mics (Redmi Pad SE 4G):
 * - Noise floor tracked via running 20th percentile over recent RMS values (or calibrated override)
 * - startGate = calibratedStartGate (if > 0) else max(120, floor * 5.0)
 * - endGate   = max(floor * 1.8, 80)
 * - End utterance after 900 ms below endGate
 * - Min clip 350 ms, max clip 8 s
 * - 500 ms pre-roll ring buffer so leading consonants are preserved
 * - Software gain up to 12x targeting peak ~0.3 full scale (respects calibratedGain if > 0)
 * - Computes real dBFS for the live Mic pill meter
 */
class AdaptiveVad(
    private val sampleRateHz: Int = AgentConfig.AUDIO_SAMPLE_RATE_HZ,
    private val frameSize: Int = 320 // 20 ms at 16 kHz
) {
    private val preRollMaxSamples = (sampleRateHz * AgentConfig.AUDIO_PRE_ROLL_MS) / 1000
    private val minClipSamples = ((sampleRateHz * AgentConfig.VAD_MIN_CLIP_MS) / 1000L).toInt()
    private val baseMaxClipSamples = ((sampleRateHz * AgentConfig.VAD_BASE_MAX_CLIP_MS) / 1000L).toInt()
    private val maxClipSamples = ((sampleRateHz * AgentConfig.VAD_MAX_CLIP_MS) / 1000L).toInt()
    private val endSilenceFrames = max(1, (AgentConfig.VAD_SILENCE_END_MS / 20L).toInt())

    private val preRoll = ShortArray(preRollMaxSamples)
    private var preRollWriteIdx = 0
    private var preRollCount = 0

    private val rmsHistorySize = 150
    private val rmsHistory = FloatArray(rmsHistorySize)
    private var rmsHistoryIdx = 0
    private var rmsHistoryCount = 0

    private var inSpeech = false
    private var silenceFrames = 0
    private var activeFrames = 0
    private var totalSpeechFrames = 0
    private val utteranceBuffer = ArrayList<Short>(maxClipSamples)

    @Volatile var calibratedStartGate: Float = 0f
    @Volatile var calibratedGain: Float = 0f
    @Volatile var calibratedNoiseFloor: Float = 0f

    @Volatile
    var currentNoiseFloor: Float = 40f
        private set

    @Volatile
    var currentStartGate: Float = AgentConfig.VAD_MIN_START_GATE.toFloat()
        private set

    @Volatile
    var lastRms: Float = 0f
        private set

    @Volatile
    var lastDbFs: Float = -60f
        private set

    fun applyCalibration(startGate: Float, gain: Float, noiseFloor: Float) {
        calibratedStartGate = startGate.coerceAtLeast(0f)
        calibratedGain = gain.coerceIn(0f, AgentConfig.AUDIO_MAX_SOFTWARE_GAIN)
        calibratedNoiseFloor = noiseFloor.coerceAtLeast(0f)
        if (calibratedNoiseFloor > 0f) currentNoiseFloor = calibratedNoiseFloor
        if (calibratedStartGate > 0f) currentStartGate = calibratedStartGate
    }

    @Volatile var speechFilterEnabled: Boolean = true
    private var speechLikeFrames = 0

    fun reset() {
        inSpeech = false
        silenceFrames = 0
        activeFrames = 0
        totalSpeechFrames = 0
        speechLikeFrames = 0
        utteranceBuffer.clear()
        preRollWriteIdx = 0
        preRollCount = 0
    }

    fun processFrame(
        frame: ShortArray,
        count: Int,
        speechLikelihood: Float = 1f
    ): Pair<Float, CapturedUtterance?> {
        if (count <= 0) return 0f to null

        var sumSq = 0.0
        var peakAbs = 0
        for (i in 0 until count) {
            val s = frame[i].toInt()
            sumSq += s.toDouble() * s.toDouble()
            val a = abs(s)
            if (a > peakAbs) peakAbs = a
        }
        val rms = sqrt(sumSq / count).toFloat()
        lastRms = rms
        lastDbFs = computeDbFs(rms)

        // Track running noise floor while idle
        if (!inSpeech || rms < currentNoiseFloor * 2f) {
            rmsHistory[rmsHistoryIdx] = rms
            rmsHistoryIdx = (rmsHistoryIdx + 1) % rmsHistorySize
            if (rmsHistoryCount < rmsHistorySize) rmsHistoryCount++
            currentNoiseFloor = if (calibratedNoiseFloor > 0f) {
                (calibratedNoiseFloor * 0.7f + computeLowPercentile() * 0.3f)
            } else {
                computeLowPercentile()
            }
        }

        val startGate = if (calibratedStartGate > 0f) {
            calibratedStartGate
        } else {
            max(
                AgentConfig.VAD_MIN_START_GATE.toFloat(),
                currentNoiseFloor * AgentConfig.VAD_START_FLOOR_MULTIPLIER
            )
        }
        currentStartGate = startGate

        val endGate = max(
            currentNoiseFloor * AgentConfig.VAD_END_FLOOR_MULTIPLIER,
            AgentConfig.VAD_MIN_END_GATE.toFloat()
        )

        // Map -60..0 dBFS smoothly to 0..1 for the orb/meter
        val displayLevel = ((lastDbFs + 55f) / 50f).coerceIn(0f, 1f)

        var emitted: CapturedUtterance? = null

        val isSpeechLike = !speechFilterEnabled || speechLikelihood >= 0.42f

        if (!inSpeech) {
            appendPreRoll(frame, count)
            if (rms >= startGate && isSpeechLike) {
                inSpeech = true
                silenceFrames = 0
                activeFrames = 1
                totalSpeechFrames = 1
                speechLikeFrames = if (speechLikelihood >= 0.45f) 1 else 0
                utteranceBuffer.clear()
                copyPreRollIntoUtterance()
                appendUtterance(frame, count)
            }
        } else {
            appendUtterance(frame, count)
            totalSpeechFrames++
            if (speechLikelihood >= 0.42f) speechLikeFrames++
            if (rms >= endGate) {
                activeFrames++
                silenceFrames = 0
            } else {
                silenceFrames++
            }

            val hitSilenceEnd = silenceFrames >= endSilenceFrames
            val hitBaseCapWhilePaused = utteranceBuffer.size >= baseMaxClipSamples && silenceFrames >= 8
            val hitHardMaxDuration = utteranceBuffer.size >= maxClipSamples

            if (hitSilenceEnd || hitBaseCapWhilePaused || hitHardMaxDuration) {
                emitted = finalizeUtterance(startGate)
                inSpeech = false
                silenceFrames = 0
                activeFrames = 0
                totalSpeechFrames = 0
                speechLikeFrames = 0
                utteranceBuffer.clear()
            }
        }

        return displayLevel to emitted
    }

    private fun finalizeUtterance(startGate: Float): CapturedUtterance? {
        val sampleCount = utteranceBuffer.size
        val durationMs = (sampleCount * 1000L) / sampleRateHz

        if (sampleCount < minClipSamples) {
            DebugLog.info("VAD", "Rejected short clip (${durationMs}ms < ${AgentConfig.VAD_MIN_CLIP_MS}ms)")
            return null
        }

        val activeRatio = if (totalSpeechFrames > 0) {
            activeFrames.toFloat() / totalSpeechFrames.toFloat()
        } else 0f

        var rawPeak = 0
        for (i in 0 until sampleCount) {
            val a = abs(utteranceBuffer[i].toInt())
            if (a > rawPeak) rawPeak = a
        }

        val speechLikeRatio = if (totalSpeechFrames > 0) {
            speechLikeFrames.toFloat() / totalSpeechFrames.toFloat()
        } else 0f
        if (activeRatio < AgentConfig.MIN_SPEECH_ACTIVE_FRAMES_RATIO ||
            rawPeak < startGate * 0.9f ||
            (speechFilterEnabled && speechLikeRatio < 0.25f)
        ) {
            DebugLog.info(
                "VAD",
                "Rejected noise-only clip (${durationMs}ms, activeRatio=${"%.2f".format(activeRatio)}, speechLike=${"%.2f".format(speechLikeRatio)}, peak=$rawPeak)"
            )
            return null
        }

        val targetPeak = Short.MAX_VALUE * AgentConfig.AUDIO_TARGET_PEAK_FS
        val autoGain = if (rawPeak > 0) {
            min(AgentConfig.AUDIO_MAX_SOFTWARE_GAIN, max(1f, targetPeak / rawPeak.toFloat()))
        } else 1f
        val gain = if (calibratedGain > 0f) {
            min(AgentConfig.AUDIO_MAX_SOFTWARE_GAIN, max(calibratedGain, min(autoGain, calibratedGain * 1.6f)))
        } else {
            autoGain
        }

        val processed = ShortArray(sampleCount)
        var outPeak = 0
        for (i in 0 until sampleCount) {
            val boosted = (utteranceBuffer[i] * gain).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            processed[i] = boosted.toShort()
            val a = abs(boosted)
            if (a > outPeak) outPeak = a
        }

        val wav = WavEncoder.encodePcm16Mono(processed, sampleRateHz)
        return CapturedUtterance(
            pcmSamples = processed,
            wavBytes = wav,
            durationMs = durationMs,
            peakNormalized = outPeak.toFloat() / Short.MAX_VALUE.toFloat(),
            noiseFloorRms = currentNoiseFloor,
            gainApplied = gain
        )
    }

    private fun computeLowPercentile(): Float {
        if (rmsHistoryCount == 0) return 40f
        val copy = FloatArray(rmsHistoryCount)
        System.arraycopy(rmsHistory, 0, copy, 0, rmsHistoryCount)
        copy.sort()
        val idx = (rmsHistoryCount * 0.2f).toInt().coerceIn(0, rmsHistoryCount - 1)
        return copy[idx].coerceIn(10f, 1500f)
    }

    private fun appendPreRoll(frame: ShortArray, count: Int) {
        for (i in 0 until count) {
            preRoll[preRollWriteIdx] = frame[i]
            preRollWriteIdx = (preRollWriteIdx + 1) % preRollMaxSamples
            if (preRollCount < preRollMaxSamples) preRollCount++
        }
    }

    private fun copyPreRollIntoUtterance() {
        val start = if (preRollCount < preRollMaxSamples) 0 else preRollWriteIdx
        for (i in 0 until preRollCount) {
            utteranceBuffer.add(preRoll[(start + i) % preRollMaxSamples])
        }
    }

    private fun appendUtterance(frame: ShortArray, count: Int) {
        for (i in 0 until count) {
            if (utteranceBuffer.size >= maxClipSamples) break
            utteranceBuffer.add(frame[i])
        }
    }

    companion object {
        fun computeDbFs(rms: Float): Float {
            if (rms <= 1f) return -60f
            return (20.0 * log10(rms.toDouble() / 32768.0)).toFloat().coerceIn(-60f, 0f)
        }

        fun computeRms(samples: ShortArray, count: Int): Float {
            if (count <= 0) return 0f
            var sumSq = 0.0
            for (i in 0 until count) {
                val s = samples[i].toDouble()
                sumSq += s * s
            }
            return sqrt(sumSq / count).toFloat()
        }
    }
}
