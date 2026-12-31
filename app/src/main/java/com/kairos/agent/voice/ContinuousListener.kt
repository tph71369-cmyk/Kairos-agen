package com.kairos.agent.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import com.kairos.agent.core.MicAudioSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Single lifetime AudioRecord listener (16 kHz mono, configurable VOICE_RECOGNITION / UNPROCESSED).
 * - Stays open continuously while active; never restarts per turn.
 * - Zero Android SpeechRecognizer (no start/stop beeps).
 * - Exposes live dBFS level for the Mic pill meter.
 * - Implements guarded barge-in detection during TTS:
 *     * Ignored completely when bargeInEnabled = false (default OFF)
 *     * Never triggers in first 800 ms of a reply
 *     * Requires mic RMS > max(gate * 3.0, playbackLeakBaseline * 2.5) for 600 ms continuous
 * - Supports capturing a fixed-length WAV clip from the live stream (for "Test STT engines").
 */
class ContinuousListener(
    private val scope: CoroutineScope,
    val vad: AdaptiveVad = AdaptiveVad(),
    val dspPipeline: AudioDspPipeline = AudioDspPipeline()
) {
    private val sampleRate = AgentConfig.AUDIO_SAMPLE_RATE_HZ
    private val frameSize = 320 // 20 ms chunks

    private val _hardwareEffectStatus = MutableStateFlow("NS: pending | AEC: pending")
    val hardwareEffectStatus: StateFlow<String> = _hardwareEffectStatus.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    private val _utterances = MutableSharedFlow<CapturedUtterance>(extraBufferCapacity = 4)
    val utterances: SharedFlow<CapturedUtterance> = _utterances.asSharedFlow()

    private val _liveDbFs = MutableStateFlow(-60f)
    val liveDbFs: StateFlow<Float> = _liveDbFs.asStateFlow()

    @Volatile
    var latestAudioLevel: Float = 0f
        private set

    @Volatile
    var latestDbFs: Float = -60f
        private set

    @Volatile
    var activeAudioSource: MicAudioSource = MicAudioSource.VOICE_RECOGNITION
        private set

    @Volatile
    var suppressWhileSpeaking: Boolean = false

    @Volatile
    var monitorBargeInDuringTts: Boolean = false

    @Volatile
    private var ttsStartedAtMs: Long = 0L

    @Volatile
    private var playbackLeakSum: Double = 0.0

    @Volatile
    private var playbackLeakCount: Int = 0

    @Volatile
    private var bargeInAboveSinceMs: Long = 0L

    @Volatile
    var onBargeInDetected: ((String) -> Unit)? = null

    @Volatile
    private var pendingCaptureTargetSamples: Int = 0

    @Volatile
    private var pendingCaptureBuffer: ArrayList<Short>? = null

    @Volatile
    private var pendingCaptureDone: CompletableDeferred<ShortArray>? = null

    private var recordJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    fun applyConfig(
        source: MicAudioSource,
        calibratedGate: Float,
        calibratedGain: Float,
        calibratedFloor: Float,
        noiseCleanupEnabled: Boolean = true
    ) {
        activeAudioSource = source
        dspPipeline.enabled = noiseCleanupEnabled
        vad.speechFilterEnabled = noiseCleanupEnabled
        vad.applyCalibration(calibratedGate, calibratedGain, calibratedFloor)
    }

    fun beginTtsSpeaking(bargeInEnabled: Boolean) {
        ttsStartedAtMs = System.currentTimeMillis()
        playbackLeakSum = 0.0
        playbackLeakCount = 0
        bargeInAboveSinceMs = 0L
        if (bargeInEnabled) {
            suppressWhileSpeaking = false
            monitorBargeInDuringTts = true
        } else {
            suppressWhileSpeaking = true
            monitorBargeInDuringTts = false
        }
    }

    fun endTtsSpeaking() {
        suppressWhileSpeaking = false
        monitorBargeInDuringTts = false
        bargeInAboveSinceMs = 0L
    }

    @SuppressLint("MissingPermission")
    fun start(source: MicAudioSource = activeAudioSource): Boolean {
        if (_isRunning.value) return true
        activeAudioSource = source

        val minBufBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes <= 0) {
            DebugLog.error("Listener", "Invalid minBufferSize: $minBufBytes")
            return false
        }

        val androidSource = when (source) {
            MicAudioSource.VOICE_RECOGNITION -> MediaRecorder.AudioSource.VOICE_RECOGNITION
            MicAudioSource.UNPROCESSED -> MediaRecorder.AudioSource.UNPROCESSED
        }

        val record = try {
            AudioRecord(
                androidSource,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBufBytes * 4, frameSize * 2 * 16)
            )
        } catch (t: Throwable) {
            DebugLog.error("Listener", "AudioRecord init failed (${source.label}): ${t.message}")
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            DebugLog.error("Listener", "AudioRecord failed to initialize (${source.label})")
            record.release()
            return false
        }

        attachEffects(record.audioSessionId)
        audioRecord = record
        dspPipeline.reset()
        vad.reset()
        _isRunning.value = true
        _isPaused.value = false

        var lastDbEmitMs = 0L
        recordJob = scope.launch(Dispatchers.IO) {
            val buffer = ShortArray(frameSize)
            try {
                record.startRecording()
                DebugLog.info("Listener", "Single AudioRecord started (${sampleRate}Hz mono, ${source.label})")
                while (isActive && _isRunning.value) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read <= 0) continue

                    // Feed diagnostic test capture if active
                    val capBuf = pendingCaptureBuffer
                    if (capBuf != null) {
                        for (i in 0 until read) {
                            if (capBuf.size >= pendingCaptureTargetSamples) break
                            capBuf.add(buffer[i])
                        }
                        if (capBuf.size >= pendingCaptureTargetSamples) {
                            val result = capBuf.toShortArray()
                            val done = pendingCaptureDone
                            pendingCaptureBuffer = null
                            pendingCaptureDone = null
                            done?.complete(result)
                        }
                    }

                    val rms = AdaptiveVad.computeRms(buffer, read)
                    val db = AdaptiveVad.computeDbFs(rms)
                    val now = System.currentTimeMillis()
                    if (now - lastDbEmitMs >= 400L && kotlin.math.abs(db - _liveDbFs.value) >= 2.5f) {
                        lastDbEmitMs = now
                        _liveDbFs.value = db
                    }
                    latestDbFs = db

                    // Strict suppression when barge-in is OFF during TTS
                    if (suppressWhileSpeaking) {
                        latestAudioLevel = 0f
                        continue
                    }

                    // Guarded barge-in detector when barge-in is ON during TTS
                    if (monitorBargeInDuringTts) {
                        val elapsedTts = now - ttsStartedAtMs
                        if (elapsedTts <= 350L) {
                            playbackLeakSum += rms
                            playbackLeakCount++
                        }
                        val leakBaseline = if (playbackLeakCount > 0) {
                            (playbackLeakSum / playbackLeakCount).toFloat()
                        } else {
                            vad.currentNoiseFloor
                        }
                        val threshold = max(
                            vad.currentStartGate * AgentConfig.BARGE_IN_GATE_MULTIPLIER,
                            leakBaseline * AgentConfig.BARGE_IN_LEAK_MULTIPLIER
                        )
                        latestAudioLevel = ((db + 55f) / 50f).coerceIn(0f, 1f)

                        if (elapsedTts >= AgentConfig.BARGE_IN_GRACE_MS && rms >= threshold) {
                            if (bargeInAboveSinceMs == 0L) bargeInAboveSinceMs = now
                            val heldMs = now - bargeInAboveSinceMs
                            if (heldMs >= AgentConfig.BARGE_IN_HOLD_MS) {
                                monitorBargeInDuringTts = false
                                bargeInAboveSinceMs = 0L
                                val reason = "barge_in(rms=${"%.0f".format(rms)}>=thr=${"%.0f".format(threshold)},leak=${"%.0f".format(leakBaseline)},held=${heldMs}ms)"
                                DebugLog.warn("BargeIn", reason)
                                onBargeInDetected?.invoke(reason)
                            }
                        } else {
                            bargeInAboveSinceMs = 0L
                        }
                        continue
                    }

                    if (_isPaused.value) {
                        latestAudioLevel = 0f
                        continue
                    }

                    val speechLikelihood = dspPipeline.processInPlace(buffer, read, vad.currentNoiseFloor)
                    val (level, utterance) = vad.processFrame(buffer, read, speechLikelihood)
                    latestAudioLevel = level
                    if (utterance != null) {
                        DebugLog.info(
                            "VAD",
                            "Captured ${utterance.durationMs}ms (gain=${"%.1f".format(utterance.gainApplied)}x, floor=${"%.0f".format(utterance.noiseFloorRms)}, dB=${"%.1f".format(db)})"
                        )
                        _utterances.tryEmit(utterance)
                    }
                }
            } catch (t: Throwable) {
                DebugLog.error("Listener", "Read loop error: ${t.message}")
            } finally {
                releaseAudioHardware()
            }
        }
        return true
    }

    /**
     * Captures a fixed-duration WAV clip (16 kHz mono) with software gain applied.
     * Reuses the live AudioRecord when running; otherwise opens a temporary one safely.
     */
    @SuppressLint("MissingPermission")
    suspend fun captureTestWav(durationMs: Long = 3_000L): ByteArray? = withContext(Dispatchers.IO) {
        val targetSamples = ((sampleRate * durationMs) / 1000L).toInt()
        val raw = if (_isRunning.value) {
            val done = CompletableDeferred<ShortArray>()
            pendingCaptureTargetSamples = targetSamples
            pendingCaptureBuffer = ArrayList(targetSamples)
            pendingCaptureDone = done
            withTimeoutOrNull(durationMs + 2_500L) { done.await() }
        } else {
            recordStandalonePcm(targetSamples, activeAudioSource)
        } ?: return@withContext null

        var peak = 0
        for (s in raw) {
            val a = abs(s.toInt())
            if (a > peak) peak = a
        }
        val gain = if (vad.calibratedGain > 0f) {
            vad.calibratedGain.coerceIn(1f, AgentConfig.AUDIO_MAX_SOFTWARE_GAIN)
        } else if (peak > 0) {
            min(AgentConfig.AUDIO_MAX_SOFTWARE_GAIN, max(1f, (Short.MAX_VALUE * AgentConfig.AUDIO_TARGET_PEAK_FS) / peak))
        } else 1f

        val boosted = ShortArray(raw.size) { i ->
            (raw[i] * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        WavEncoder.encodePcm16Mono(boosted, sampleRate)
    }

    @SuppressLint("MissingPermission")
    private fun recordStandalonePcm(targetSamples: Int, source: MicAudioSource): ShortArray? {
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
                max(minBuf * 2, frameSize * 8)
            )
        } catch (_: Throwable) {
            return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return null
        }
        val out = ArrayList<Short>(targetSamples)
        val buf = ShortArray(frameSize)
        return try {
            rec.startRecording()
            while (out.size < targetSamples) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) break
                for (i in 0 until n) {
                    if (out.size >= targetSamples) break
                    out.add(buf[i])
                }
            }
            out.toShortArray()
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
    }

    fun setPaused(paused: Boolean) {
        _isPaused.value = paused
        if (paused) {
            vad.reset()
            latestAudioLevel = 0f
            _liveDbFs.value = -60f
        }
    }

    fun stop() {
        _isRunning.value = false
        pendingCaptureBuffer = null
        pendingCaptureDone?.cancel()
        pendingCaptureDone = null
        recordJob?.cancel()
        recordJob = null
        releaseAudioHardware()
    }

    private fun attachEffects(sessionId: Int) {
        val nsAvail = runCatching { NoiseSuppressor.isAvailable() }.getOrDefault(false)
        val aecAvail = runCatching { AcousticEchoCanceler.isAvailable() }.getOrDefault(false)
        if (activeAudioSource == MicAudioSource.VOICE_RECOGNITION) {
            runCatching {
                if (nsAvail) {
                    noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                }
            }
            runCatching {
                if (aecAvail) {
                    echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                }
            }
        }
        val nsState = if (noiseSuppressor != null) "ON" else if (nsAvail) "available" else "N/A"
        val aecState = if (echoCanceler != null) "ON" else if (aecAvail) "available" else "N/A"
        _hardwareEffectStatus.value = "NS: $nsState | AEC: $aecState | HPF100Hz: ${if (dspPipeline.enabled) "ON" else "OFF"}"
        DebugLog.info("Listener", _hardwareEffectStatus.value)
    }

    private fun releaseAudioHardware() {
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            runCatching {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            }
            runCatching { rec.release() }
            DebugLog.info("Listener", "AudioRecord released")
        }
        latestAudioLevel = 0f
        _liveDbFs.value = -60f
        _isRunning.value = false
    }
}
