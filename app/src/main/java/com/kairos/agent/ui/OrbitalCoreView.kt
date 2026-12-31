package com.kairos.agent.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

enum class CoreVisualState(val accentHex: String) {
    IDLE("#56B0FF"),      // Aether Ice
    LISTENING("#4CD6A9"), // Aether Success
    THINKING("#E8BA72"),  // Aether Warning
    DONE("#4CD6A9"),      // Aether Success
    THREAT("#E47D83")     // Aether Error
}

/**
 * Lightweight Canvas-based living orbital/harmonic core for the floating WindowManager overlay.
 * Replaces the static "K" TextView avatar with zero blur shaders and zero per-frame allocations.
 */
class OrbitalCoreView(context: Context) : View(context) {

    var coreState: CoreVisualState = CoreVisualState.IDLE
        set(value) {
            if (field != value) {
                field = value
                accentColor = Color.parseColor(value.accentHex)
                invalidate()
            }
        }

    var reducedMotion: Boolean = false

    private var accentColor: Int = Color.parseColor(CoreVisualState.IDLE.accentHex)
    private var lastFrameMs: Long = 0L
    private var phaseDeg: Float = 0f
    private var pulsePhase: Float = 0f
    private val arcRect = RectF()
    private val innerRect = RectF()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#E610151B")
    }
    private val hairlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#FF2B3540")
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        if (lastFrameMs == 0L) lastFrameMs = now
        val dtSec = ((now - lastFrameMs).coerceIn(0L, 120L)) / 1000f
        lastFrameMs = now

        if (!reducedMotion) {
            val speed = when (coreState) {
                CoreVisualState.IDLE -> 28f
                CoreVisualState.LISTENING -> 95f
                CoreVisualState.THINKING -> 125f
                CoreVisualState.DONE -> 52f
                CoreVisualState.THREAT -> 140f
            }
            phaseDeg = (phaseDeg + speed * dtSec) % 360f
            val pulseSpeed = when (coreState) {
                CoreVisualState.IDLE -> 0.45f
                CoreVisualState.THREAT -> 1.8f
                else -> 1.15f
            }
            pulsePhase = (pulsePhase + pulseSpeed * dtSec) % 1f
        }

        val cx = w * 0.5f
        val cy = h * 0.5f
        val r = min(w, h) * 0.46f
        val d = resources.displayMetrics.density

        // Aether midnight-slate disc + machined border
        canvas.drawCircle(cx, cy, r, bgPaint)
        hairlinePaint.strokeWidth = d.coerceAtLeast(1f)
        canvas.drawCircle(cx, cy, r - hairlinePaint.strokeWidth * 0.5f, hairlinePaint)

        val breath = (0.5f + 0.5f * sin(pulsePhase * Math.PI * 2.0)).toFloat()

        // State-specific outer halo / ripple / double-pulse
        when (coreState) {
            CoreVisualState.THREAT -> {
                val p2 = (pulsePhase + 0.5f) % 1f
                arcPaint.color = withAlpha(accentColor, (1f - pulsePhase) * 0.72f)
                arcPaint.strokeWidth = 2.0f * d
                canvas.drawCircle(cx, cy, r * (0.64f + pulsePhase * 0.30f), arcPaint)
                arcPaint.color = withAlpha(accentColor, (1f - p2) * 0.62f)
                arcPaint.strokeWidth = 1.6f * d
                canvas.drawCircle(cx, cy, r * (0.64f + p2 * 0.30f), arcPaint)
            }
            CoreVisualState.LISTENING -> {
                arcPaint.color = withAlpha(accentColor, (1f - pulsePhase) * 0.58f)
                arcPaint.strokeWidth = 1.8f * d
                canvas.drawCircle(cx, cy, r * (0.56f + pulsePhase * 0.36f), arcPaint)
            }
            else -> {
                arcPaint.color = withAlpha(accentColor, 0.16f + breath * 0.14f)
                arcPaint.strokeWidth = 1.2f * d
                canvas.drawCircle(cx, cy, r * (0.80f + breath * 0.08f), arcPaint)
            }
        }

        // Outer rotating dashed/sweep arc
        val outerR = r * 0.74f
        arcRect.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)
        arcPaint.strokeWidth = 2.4f * d
        when (coreState) {
            CoreVisualState.IDLE -> {
                arcPaint.color = withAlpha(accentColor, 0.85f)
                for (i in 0 until 4) {
                    canvas.drawArc(arcRect, phaseDeg + i * 90f, 34f, false, arcPaint)
                }
            }
            CoreVisualState.THINKING -> {
                arcPaint.color = withAlpha(accentColor, 0.92f)
                canvas.drawArc(arcRect, phaseDeg, 64f, false, arcPaint)
                canvas.drawArc(arcRect, phaseDeg + 180f, 64f, false, arcPaint)
            }
            else -> {
                arcPaint.color = withAlpha(accentColor, 0.90f)
                canvas.drawArc(arcRect, phaseDeg, 110f, false, arcPaint)
                arcPaint.color = withAlpha(accentColor, 0.45f)
                canvas.drawArc(arcRect, phaseDeg + 190f, 75f, false, arcPaint)
            }
        }

        // Inner counter-rotating dual arc ticks
        val innerR = r * 0.50f
        innerRect.set(cx - innerR, cy - innerR, cx + innerR, cy + innerR)
        arcPaint.strokeWidth = 1.8f * d
        arcPaint.color = withAlpha(accentColor, 0.70f)
        canvas.drawArc(innerRect, -phaseDeg * 1.4f, 48f, false, arcPaint)
        canvas.drawArc(innerRect, -phaseDeg * 1.4f + 180f, 48f, false, arcPaint)

        // Harmonic core nucleus dot
        fillPaint.color = withAlpha(accentColor, 0.24f + breath * 0.16f)
        canvas.drawCircle(cx, cy, r * (0.28f + breath * 0.05f), fillPaint)
        fillPaint.color = accentColor
        canvas.drawCircle(cx, cy, r * 0.14f, fillPaint)

        // Orbiting micro-node for living harmonic feel
        val orbitRad = Math.toRadians((phaseDeg * 1.2f).toDouble())
        val ox = cx + (cos(orbitRad) * outerR).toFloat()
        val oy = cy + (sin(orbitRad) * outerR).toFloat()
        fillPaint.color = Color.WHITE
        canvas.drawCircle(ox, oy, 1.6f * d, fillPaint)

        // Frame-paced redraw (~24 FPS when active, ~12 FPS when idle) for 4GB RAM efficiency
        if (!reducedMotion && isAttachedToWindow && visibility == VISIBLE) {
            postInvalidateDelayed(if (coreState == CoreVisualState.IDLE) 80L else 42L)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrameMs = 0L
        invalidate()
    }

    private fun withAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255).toInt()
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }
}
