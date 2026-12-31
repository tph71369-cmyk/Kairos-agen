package com.kairos.agent.skills

import android.content.Context
import android.graphics.Bitmap
import android.os.Environment
import com.kairos.agent.core.DebugLog
import com.kairos.agent.ui.LiveAssistantOverlayService
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

data class ThreatAnalysis(
    val motionScore: Float,
    val brightnessMean: Float,
    val brightnessDelta: Float,
    val zone: String,
    val threatDetected: Boolean
)

/**
 * Low-RAM threat detector and snapshot burst logger that runs inside the SINGLE
 * CameraX `ImageAnalysis` pipeline owned by [FrontGestureWatcher].
 *
 * - Never opens a second camera session.
 * - Saves a compact snapshot burst (up to 4 JPEGs) + `threat_log.jsonl` into
 *   app-scoped `Movies/Kairos/Threats/` (zero storage permissions needed).
 * - Tracks idle timestamps so [FrontGestureWatcher] can auto-close the camera cleanly
 *   after a burst completes or after 15s idle.
 */
class ThreatCamMonitor(private val context: Context) {

    companion object {
        const val IDLE_CLOSE_TIMEOUT_MS = 15_000L
        private const val BURST_MAX_FRAMES = 4
        private const val BURST_FRAME_INTERVAL_MS = 500L
        private const val MOTION_THRESHOLD = 20f
        private const val BRIGHTNESS_SPIKE_THRESHOLD = 42f
        private const val COOLDOWN_AFTER_BURST_MS = 10_000L

        /** Pure-logic frame analyzer over grayscale luma bytes (subsampled for 4GB RAM). */
        fun analyzeLuma(
            curr: ByteArray,
            prev: ByteArray?,
            width: Int,
            height: Int,
            prevBrightness: Float,
            step: Int = 8
        ): ThreatAnalysis {
            if (curr.isEmpty() || width <= 0 || height <= 0) {
                return ThreatAnalysis(0f, 0f, 0f, "center", false)
            }
            var totalLuma = 0L
            var totalDiff = 0L
            var leftDiff = 0L
            var centerDiff = 0L
            var rightDiff = 0L
            var samples = 0
            val hasPrev = prev != null && prev.size == curr.size
            val leftEnd = width / 3
            val rightStart = (width * 2) / 3

            var y = 0
            while (y < height) {
                val rowOff = y * width
                var x = 0
                while (x < width) {
                    val idx = rowOff + x
                    if (idx >= curr.size) break
                    val l = curr[idx].toInt() and 0xFF
                    totalLuma += l
                    if (hasPrev) {
                        val d = abs(l - (prev!![idx].toInt() and 0xFF))
                        totalDiff += d
                        when {
                            x < leftEnd -> leftDiff += d
                            x >= rightStart -> rightDiff += d
                            else -> centerDiff += d
                        }
                    }
                    samples++
                    x += step
                }
                y += step
            }
            if (samples == 0) return ThreatAnalysis(0f, 0f, 0f, "center", false)
            val mean = totalLuma.toFloat() / samples
            val motion = if (hasPrev) totalDiff.toFloat() / samples else 0f
            val bDelta = if (hasPrev) abs(mean - prevBrightness) else 0f
            val zone = when {
                leftDiff >= centerDiff && leftDiff >= rightDiff && leftDiff > 0L -> "left"
                rightDiff >= centerDiff && rightDiff >= leftDiff && rightDiff > 0L -> "right"
                else -> "center"
            }
            val threat = hasPrev && (motion >= MOTION_THRESHOLD || bDelta >= BRIGHTNESS_SPIKE_THRESHOLD)
            return ThreatAnalysis(motion, mean, bDelta, zone, threat)
        }
    }

    private var prevLuma: ByteArray? = null
    private var prevBrightness: Float = 0f
    private var lastActivityMs: Long = System.currentTimeMillis()
    private var isRecordingBurst: Boolean = false
    private var burstFramesSaved: Int = 0
    private var lastBurstFrameMs: Long = 0L
    private var lastBurstFinishedMs: Long = 0L
    private var burstSessionId: String = ""
    private var burstArmedManually: Boolean = false

    fun resetSession() {
        prevLuma = null
        prevBrightness = 0f
        isRecordingBurst = false
        burstFramesSaved = 0
        burstArmedManually = false
        lastActivityMs = System.currentTimeMillis()
    }

    fun armManualBurst() {
        burstArmedManually = true
        lastActivityMs = System.currentTimeMillis()
    }

    fun markActivity(nowMs: Long = System.currentTimeMillis()) {
        lastActivityMs = nowMs
    }

    fun shouldAutoClose(nowMs: Long = System.currentTimeMillis(), idleTimeoutMs: Long = IDLE_CLOSE_TIMEOUT_MS): Boolean {
        if (isRecordingBurst || burstArmedManually) return false
        return (nowMs - lastActivityMs) >= idleTimeoutMs
    }

    /**
     * Analyzes one frame from the shared CameraX pipeline.
     * Returns `true` when the camera should auto-close immediately after finishing a threat burst.
     */
    fun onFrame(
        luma: ByteArray,
        width: Int,
        height: Int,
        bitmapProvider: () -> Bitmap?,
        detectedHands: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val analysis = analyzeLuma(luma, prevLuma, width, height, prevBrightness)
        prevLuma = luma.copyOf()
        prevBrightness = analysis.brightnessMean

        if (detectedHands > 0 || analysis.motionScore >= 10f) {
            lastActivityMs = nowMs
        }

        val canStartBurst = !isRecordingBurst &&
            (burstArmedManually || (analysis.threatDetected && (nowMs - lastBurstFinishedMs) >= COOLDOWN_AFTER_BURST_MS))

        if (canStartBurst) {
            isRecordingBurst = true
            burstArmedManually = false
            burstFramesSaved = 0
            lastBurstFrameMs = 0L
            burstSessionId = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
            LiveAssistantOverlayService.postCameraStatus("CAM: Recording threat")
            DebugLog.warn(
                "ThreatCam",
                "Threat burst started id=$burstSessionId zone=${analysis.zone} motion=${analysis.motionScore} bDelta=${analysis.brightnessDelta} hands=$detectedHands"
            )
            appendThreatLog(analysis, detectedHands, burstSessionId, nowMs)
        }

        if (isRecordingBurst && (nowMs - lastBurstFrameMs) >= BURST_FRAME_INTERVAL_MS) {
            val bmp = bitmapProvider()
            if (bmp != null) {
                saveBurstFrame(bmp, burstSessionId, burstFramesSaved + 1)
                burstFramesSaved++
                lastBurstFrameMs = nowMs
                lastActivityMs = nowMs
            }
            if (burstFramesSaved >= BURST_MAX_FRAMES) {
                isRecordingBurst = false
                lastBurstFinishedMs = nowMs
                DebugLog.info("ThreatCam", "Threat burst finished id=$burstSessionId frames=$burstFramesSaved")
                return true
            }
        }
        return false
    }

    private fun threatDir(): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        return File(base, "Kairos/Threats").apply { mkdirs() }
    }

    private fun saveBurstFrame(bmp: Bitmap, sessionId: String, index: Int) {
        runCatching {
            val out = File(threatDir(), "threat_${sessionId}_$index.jpg")
            FileOutputStream(out).use { fos ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 78, fos)
            }
        }.onFailure { err ->
            DebugLog.warn("ThreatCam", "Failed to save burst frame: ${err.message}")
        }
    }

    private fun appendThreatLog(
        analysis: ThreatAnalysis,
        personOrHandCount: Int,
        sessionId: String,
        timestampMs: Long
    ) {
        runCatching {
            val entry = JSONObject()
                .put("session_id", sessionId)
                .put("timestamp_ms", timestampMs)
                .put("zone", analysis.zone)
                .put("motion_score", analysis.motionScore.toDouble())
                .put("brightness_delta", analysis.brightnessDelta.toDouble())
                .put("detected_hands", personOrHandCount)
                .put("person_estimate", if (personOrHandCount > 0 || analysis.threatDetected) 1 else 0)
            File(threatDir(), "threat_log.jsonl").appendText(entry.toString() + "\n")
        }.onFailure { err ->
            DebugLog.warn("ThreatCam", "Failed to write threat log: ${err.message}")
        }
    }
}
