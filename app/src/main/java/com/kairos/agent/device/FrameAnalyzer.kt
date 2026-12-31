package com.kairos.agent.device

import android.graphics.Bitmap
import android.graphics.Color
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.core.DebugLog
import kotlin.math.abs

enum class PerceptionEvent {
    IDLE,
    SCREEN_CHANGED,
    SCREEN_SETTLED,
    POPUP_APPEARED,
    LOADING_DETECTED,
    SECURE_WINDOW
}

data class FrameAnalysis(
    val event: PerceptionEvent,
    val changeRatio: Float,
    val isBlackFrame: Boolean,
    val meanLuma: Float
)

/**
 * Cheap local tile-diff frame analyzer (16x16 grayscale grid).
 * Detects ScreenChanged, ScreenSettled (no change for 300 ms), PopupAppeared,
 * LoadingDetected, and FLAG_SECURE black frames while UI tree is non-empty.
 */
class FrameAnalyzer(
    private val gridSize: Int = 16,
    private val settleMs: Long = AgentConfig.SCREEN_SETTLED_DEBOUNCE_MS
) {
    private var prevTiles: FloatArray? = null
    private var lastChangeAtMs: Long = 0L
    private var settledEmitted: Boolean = false
    private var changeStreak: Int = 0

    fun reset() {
        prevTiles = null
        lastChangeAtMs = 0L
        settledEmitted = false
        changeStreak = 0
    }

    fun analyze(bitmap: Bitmap, treeNodeCount: Int, nowMs: Long = System.currentTimeMillis()): FrameAnalysis {
        val tiles = sampleGrayscaleGrid(bitmap)
        var lumaSum = 0f
        for (v in tiles) lumaSum += v
        val meanLuma = lumaSum / tiles.size.toFloat()

        // FLAG_SECURE detection: nearly uniformly black frame while UI tree is populated
        val isBlack = meanLuma < 4.0f
        if (isBlack && treeNodeCount > 0) {
            DebugLog.warn("FrameAnalyzer", "secure window detected (luma=${"%.1f".format(meanLuma)}, nodes=$treeNodeCount)")
            prevTiles = tiles
            return FrameAnalysis(PerceptionEvent.SECURE_WINDOW, 0f, true, meanLuma)
        }

        val previous = prevTiles
        prevTiles = tiles
        if (previous == null) {
            lastChangeAtMs = nowMs
            settledEmitted = false
            return FrameAnalysis(PerceptionEvent.SCREEN_CHANGED, 1f, isBlack, meanLuma)
        }

        var changedTiles = 0
        var totalDelta = 0f
        for (i in tiles.indices) {
            val delta = abs(tiles[i] - previous[i])
            totalDelta += delta
            if (delta > 12f) changedTiles++
        }
        val changeRatio = changedTiles.toFloat() / tiles.size.toFloat()
        val meanDelta = totalDelta / tiles.size.toFloat()

        val event = when {
            changeRatio > 0.35f && meanDelta > 28f -> {
                lastChangeAtMs = nowMs
                settledEmitted = false
                changeStreak = 0
                PerceptionEvent.SCREEN_CHANGED
            }
            changeRatio in 0.08f..0.35f -> {
                lastChangeAtMs = nowMs
                settledEmitted = false
                changeStreak++
                if (changeStreak >= 4) PerceptionEvent.LOADING_DETECTED else PerceptionEvent.POPUP_APPEARED
            }
            changeRatio > 0.02f -> {
                lastChangeAtMs = nowMs
                settledEmitted = false
                changeStreak++
                if (changeStreak >= 6) PerceptionEvent.LOADING_DETECTED else PerceptionEvent.SCREEN_CHANGED
            }
            !settledEmitted && (nowMs - lastChangeAtMs) >= settleMs -> {
                settledEmitted = true
                changeStreak = 0
                PerceptionEvent.SCREEN_SETTLED
            }
            else -> PerceptionEvent.IDLE
        }

        return FrameAnalysis(event, changeRatio, isBlack, meanLuma)
    }

    private fun sampleGrayscaleGrid(bitmap: Bitmap): FloatArray {
        val out = FloatArray(gridSize * gridSize)
        val w = bitmap.width.coerceAtLeast(1)
        val h = bitmap.height.coerceAtLeast(1)
        var idx = 0
        for (gy in 0 until gridSize) {
            val py = ((gy + 0.5f) * h / gridSize).toInt().coerceIn(0, h - 1)
            for (gx in 0 until gridSize) {
                val px = ((gx + 0.5f) * w / gridSize).toInt().coerceIn(0, w - 1)
                val pixel = bitmap.getPixel(px, py)
                val luma = 0.299f * Color.red(pixel) + 0.587f * Color.green(pixel) + 0.114f * Color.blue(pixel)
                out[idx++] = luma
            }
        }
        return out
    }
}
