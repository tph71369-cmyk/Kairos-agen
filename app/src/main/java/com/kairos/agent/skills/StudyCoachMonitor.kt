package com.kairos.agent.skills

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.speech.tts.TextToSpeech
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.kairos.agent.core.DebugLog
import com.kairos.agent.ui.LiveAssistantOverlayService
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Pure debounce state machine for nod-off / eye-closure / head-slump coaching nudges.
 */
class SleepPostureTracker(
    private val eyeClosedThreshold: Float = 0.30f,
    private val slumpPitchDeg: Float = -20f,
    private val slumpTiltDeg: Float = 22f,
    private val debounceMs: Long = 17_000L,
    private val cooldownMs: Long = 120_000L
) {
    private var drowsySinceMs: Long = 0L
    private var lastNudgeMs: Long = -cooldownMs

    fun onFaceSample(
        leftEyeOpenProb: Float?,
        rightEyeOpenProb: Float?,
        pitchDeg: Float,
        tiltDeg: Float,
        nowMs: Long
    ): Boolean {
        val eyesClosed = leftEyeOpenProb != null && rightEyeOpenProb != null &&
            leftEyeOpenProb < eyeClosedThreshold && rightEyeOpenProb < eyeClosedThreshold
        val slumped = pitchDeg < slumpPitchDeg || abs(tiltDeg) > slumpTiltDeg
        if (!eyesClosed && !slumped) {
            drowsySinceMs = 0L
            return false
        }
        if (drowsySinceMs == 0L) drowsySinceMs = nowMs
        if ((nowMs - drowsySinceMs) >= debounceMs && (nowMs - lastNudgeMs) >= cooldownMs) {
            drowsySinceMs = 0L
            lastNudgeMs = nowMs
            return true
        }
        return false
    }

    fun reset() {
        drowsySinceMs = 0L
        lastNudgeMs = -cooldownMs
    }
}

/**
 * Lightweight RMS/VAD noise-floor detector with sustained spike debounce (~5s) and cooldown (~90s).
 */
class RoomNoiseDetector(
    private val spikeRatio: Double = 2.6,
    private val minSpikeRms: Double = 1_200.0,
    private val sustainMs: Long = 5_000L,
    private val cooldownMs: Long = 90_000L
) {
    private var noiseFloorRms: Double = 350.0
    private var calibratedSamples = 0
    private var spikeSinceMs: Long = 0L
    private var lastAnnounceMs: Long = -cooldownMs

    fun onRmsSample(rms: Double, nowMs: Long): Boolean {
        if (calibratedSamples < 10) {
            noiseFloorRms = (noiseFloorRms * 0.7) + (rms.coerceAtLeast(50.0) * 0.3)
            calibratedSamples++
            return false
        }
        val threshold = maxOf(minSpikeRms, noiseFloorRms * spikeRatio)
        if (rms >= threshold) {
            if (spikeSinceMs == 0L) spikeSinceMs = nowMs
            if ((nowMs - spikeSinceMs) >= sustainMs && (nowMs - lastAnnounceMs) >= cooldownMs) {
                spikeSinceMs = 0L
                lastAnnounceMs = nowMs
                return true
            }
        } else {
            spikeSinceMs = 0L
            noiseFloorRms = (noiseFloorRms * 0.96) + (rms.coerceAtLeast(50.0) * 0.04)
        }
        return false
    }

    fun reset() {
        noiseFloorRms = 350.0
        calibratedSamples = 0
        spikeSinceMs = 0L
        lastAnnounceMs = -cooldownMs
    }
}

/**
 * Camera & Hostel-Roommate Study Coach:
 * - Low-FPS event-driven ML Kit face eye-closure / slump nudges (paused while `VideoCapture` is active).
 * - Roommate noise announcement via lightweight `AudioRecord` RMS/VAD + `TextToSpeech` (skipped during calls/mic capture).
 */
object StudyCoachMonitor {
    private const val PREFS_NAME = "kairos_study_coach"
    private const val KEY_NOISE_ENABLED = "room_noise_announce_enabled"
    private const val KEY_ANNOUNCE_PHRASE = "room_announce_phrase"
    private const val KEY_SLEEP_NUDGE_COUNT = "sleep_nudge_count"
    private const val KEY_NOISE_ANNOUNCEMENTS = "noise_announcements"
    const val DEFAULT_ANNOUNCE_PHRASE = "Attention: study session in progress. Please keep the noise down."
    const val SLEEP_NUDGE_LINE = "Eyes drifting—sit up or grab water."
    private const val SAMPLE_INTERVAL_MS = 2_500L

    private val sleepTracker = SleepPostureTracker()
    private val noiseDetector = RoomNoiseDetector()
    private val noiseRunning = AtomicBoolean(false)
    @Volatile private var lastFaceSampleMs = 0L
    @Volatile private var faceDetector: FaceDetector? = null
    @Volatile private var tts: TextToSpeech? = null
    private val ttsInitializing = AtomicBoolean(false)
    @Volatile private var noiseThread: Thread? = null

    fun isRoomNoiseEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_NOISE_ENABLED, false)

    fun setRoomNoiseEnabled(context: Context, enabled: Boolean) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val finalVal = enabled && granted
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_NOISE_ENABLED, finalVal)
            .apply()
        if (finalVal) startRoomNoiseMonitor(context) else stopRoomNoiseMonitor()
    }

    fun getAnnouncePhrase(context: Context): String =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ANNOUNCE_PHRASE, DEFAULT_ANNOUNCE_PHRASE)
            .orEmpty()
            .ifBlank { DEFAULT_ANNOUNCE_PHRASE }

    fun setAnnouncePhrase(context: Context, phrase: String) {
        val clean = phrase.trim().ifBlank { DEFAULT_ANNOUNCE_PHRASE }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_ANNOUNCE_PHRASE, clean)
            .apply()
    }

    fun getSleepNudgeCount(context: Context): Int =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_SLEEP_NUDGE_COUNT, 0)

    fun getNoiseAnnouncementsCount(context: Context): Int =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_NOISE_ANNOUNCEMENTS, 0)

    /** Invoked by `FrontGestureWatcher` on the existing single camera session (paused during VideoCapture). */
    fun onCameraFrame(context: Context, bitmap: Bitmap, rotationDeg: Int, isRecording: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (isRecording) return
        if (!LockdownPolicyEngine.isGuardNeeded(context, nowMs)) return
        if (nowMs - lastFaceSampleMs < SAMPLE_INTERVAL_MS) return
        lastFaceSampleMs = nowMs

        val detector = faceDetector ?: run {
            val opts = FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
                .build()
            FaceDetection.getClient(opts).also { faceDetector = it }
        }
        val image = InputImage.fromBitmap(bitmap, rotationDeg)
        detector.process(image)
            .addOnSuccessListener { faces ->
                val face = faces.firstOrNull() ?: return@addOnSuccessListener
                val shouldNudge = sleepTracker.onFaceSample(
                    leftEyeOpenProb = face.leftEyeOpenProbability,
                    rightEyeOpenProb = face.rightEyeOpenProbability,
                    pitchDeg = face.headEulerAngleX,
                    tiltDeg = face.headEulerAngleZ,
                    nowMs = System.currentTimeMillis()
                )
                if (shouldNudge) {
                    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    val nextCount = prefs.getInt(KEY_SLEEP_NUDGE_COUNT, 0) + 1
                    prefs.edit().putInt(KEY_SLEEP_NUDGE_COUNT, nextCount).apply()
                    LiveAssistantOverlayService.postExternalStatus(SLEEP_NUDGE_LINE)
                    speakText(context, SLEEP_NUDGE_LINE)
                    DebugLog.info("StudyCoach", "sleep_nudge_count=$nextCount")
                }
            }
            .addOnFailureListener { err ->
                DebugLog.warn("StudyCoach", "Face sample error: ${err.message}")
            }
    }

    @SuppressLint("MissingPermission")
    fun startRoomNoiseMonitor(context: Context) {
        val appCtx = context.applicationContext
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (!noiseRunning.compareAndSet(false, true)) return
        noiseDetector.reset()
        val worker = Thread {
            val sampleRate = 16_000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(1024)
            val recorder = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
            }.getOrNull()
            if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder?.release()
                noiseRunning.set(false)
                DebugLog.warn("StudyCoach", "AudioRecord unavailable for room noise monitor")
                return@Thread
            }
            val buf = ShortArray(minBuf / 2)
            try {
                recorder.startRecording()
                while (noiseRunning.get() && !Thread.currentThread().isInterrupted) {
                    if (isCallOrMicBusy(appCtx)) {
                        Thread.sleep(1_000L)
                        continue
                    }
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val s = buf[i].toDouble()
                            sumSq += s * s
                        }
                        val rms = sqrt(sumSq / read)
                        if (noiseDetector.onRmsSample(rms, System.currentTimeMillis())) {
                            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            val count = prefs.getInt(KEY_NOISE_ANNOUNCEMENTS, 0) + 1
                            prefs.edit().putInt(KEY_NOISE_ANNOUNCEMENTS, count).apply()
                            val phrase = getAnnouncePhrase(appCtx)
                            LiveAssistantOverlayService.postExternalStatus("Noise alert #$count")
                            speakText(appCtx, phrase)
                            DebugLog.info("StudyCoach", "noise_announcements=$count rms=${rms.toInt()}")
                        }
                    }
                    Thread.sleep(250L)
                }
            } catch (t: Throwable) {
                DebugLog.warn("StudyCoach", "Noise monitor stopped: ${t.message}")
            } finally {
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                noiseRunning.set(false)
            }
        }.apply { isDaemon = true; name = "KairosRoomNoiseCoach" }
        noiseThread = worker
        worker.start()
    }

    fun stopRoomNoiseMonitor() {
        noiseRunning.set(false)
        noiseThread?.interrupt()
        noiseThread = null
    }

    private fun isCallOrMicBusy(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION
    }

    fun speakText(context: Context, text: String) {
        if (isCallOrMicBusy(context) || text.isBlank()) return
        val appCtx = context.applicationContext
        val existing = tts
        if (existing != null) {
            runCatching {
                existing.speak(text, TextToSpeech.QUEUE_ADD, null, "study_coach_${System.currentTimeMillis()}")
            }
            return
        }
        if (!ttsInitializing.compareAndSet(false, true)) return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                tts = TextToSpeech(appCtx) { status ->
                    ttsInitializing.set(false)
                    if (status == TextToSpeech.SUCCESS) {
                        tts?.language = Locale.US
                        tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "study_coach_init")
                    }
                }
            }.onFailure {
                ttsInitializing.set(false)
            }
        }
    }

    fun release() {
        stopRoomNoiseMonitor()
        runCatching { faceDetector?.close() }
        faceDetector = null
        runCatching { tts?.shutdown() }
        tts = null
        ttsInitializing.set(false)
        sleepTracker.reset()
        noiseDetector.reset()
    }
}
