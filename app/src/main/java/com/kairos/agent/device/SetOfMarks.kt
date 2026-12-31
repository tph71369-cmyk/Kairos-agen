package com.kairos.agent.device

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.kairos.agent.core.AgentConfig
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Downscales frames to ~1000 px long side (JPEG quality 70) and overlays
 * numbered cyan-teal Set-of-Marks boxes mapped directly from Accessibility UiNode bounds.
 */
object SetOfMarks {

    fun renderMarkedBitmap(
        source: Bitmap,
        nodes: List<UiNode>,
        screenWidthPx: Int,
        screenHeightPx: Int,
        maxLongSide: Int = AgentConfig.LIVE_FRAME_LONG_SIDE_PX,
        highlightId: Int? = null
    ): Bitmap {
        val longSide = max(source.width, source.height).coerceAtLeast(1)
        val scale = if (longSide > maxLongSide) maxLongSide.toFloat() / longSide.toFloat() else 1f
        val dstW = (source.width * scale).roundToInt().coerceAtLeast(1)
        val dstH = (source.height * scale).roundToInt().coerceAtLeast(1)

        val out = Bitmap.createScaledBitmap(source, dstW, dstH, true).copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)

        val sx = dstW.toFloat() / screenWidthPx.coerceAtLeast(1).toFloat()
        val sy = dstH.toFloat() / screenHeightPx.coerceAtLeast(1).toFloat()

        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
            color = Color.parseColor("#22D3EE")
        }
        val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = Color.parseColor("#FBBF24")
        }
        val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#CC050A0E")
        }
        val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#22D3EE")
            textSize = 20f
            isFakeBoldText = true
        }

        nodes.filter { it.clickable || it.editable || it.scrollable }.take(40).forEach { node ->
            val r = node.bounds
            val rect = RectF(r.left * sx, r.top * sy, r.right * sx, r.bottom * sy)
            if (rect.width() < 8f || rect.height() < 8f) return@forEach

            val isTarget = highlightId != null && node.id == highlightId
            canvas.drawRect(rect, if (isTarget) highlightPaint else boxPaint)

            val label = node.id.toString()
            val textBounds = Rect()
            badgeText.getTextBounds(label, 0, label.length, textBounds)
            val pad = 5f
            val bgRect = RectF(
                rect.left,
                rect.top,
                (rect.left + textBounds.width() + pad * 2f).coerceAtMost(dstW.toFloat()),
                (rect.top + textBounds.height() + pad * 2f).coerceAtMost(dstH.toFloat())
            )
            badgeText.color = if (isTarget) Color.parseColor("#FBBF24") else Color.parseColor("#22D3EE")
            canvas.drawRoundRect(bgRect, 4f, 4f, badgeBg)
            canvas.drawText(label, bgRect.left + pad, bgRect.bottom - pad, badgeText)
        }

        return out
    }

    fun compressJpeg(bitmap: Bitmap, quality: Int = AgentConfig.LIVE_FRAME_JPEG_QUALITY): ByteArray {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        return baos.toByteArray()
    }
}
