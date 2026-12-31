package com.kairos.agent.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherAccentDim
import com.kairos.agent.ui.theme.AetherBgPrimary
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherWarning
import com.kairos.agent.ui.theme.LocalReduceMotion
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Motion states derived from the KAIROS Aether Star (Hourglass-Compass) geometry:
 * - IDLE: calm single-cycle axial breathing
 * - LISTENING: rhythmic expansion of the orbital reticle and wing highlight
 * - THINKING: calibrated rotation of tilted orbital rings
 * - SPEAKING: responsive audio-reactive wave ribbon & needle pulse
 * - FOCUS: locked circular progress track sweeping smoothly with session progress
 * - COMPLETE: crisp steady closure state with full completion ring
 */
enum class EmblemMode {
    IDLE, LISTENING, THINKING, SPEAKING, FOCUS, COMPLETE
}

/** Static scalable Aether Star brand mark for headers, rail, splash, and small icon slots. */
@Composable
fun KairosMark(
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    arcColor: Color = AetherTextPrimary,
    barColor: Color = AetherAccent
) {
    Canvas(modifier = modifier.size(size)) {
        drawAetherStar(
            accent = barColor,
            accentBright = AetherAccentBright,
            silver = arcColor,
            voidColor = AetherBgPrimary,
            scalePulse = 1f,
            orbitAngleDeg = 0f,
            ringProgress = 0f,
            ringTrackColor = Color.Transparent,
            showRing = false,
            showOrbits = false,
            wavePhase = 0f,
            waveStrength = 0f,
            detailedReticle = size >= 28.dp
        )
    }
}

/**
 * Animated KAIROS Aether Star emblem driving the app's visual & motion language.
 * Optimized to run only the animations actually needed for the current state (avoiding
 * unnecessary GPU churn when idle or when reduce-motion is enabled).
 */
@Composable
fun KairosEmblemAnimated(
    mode: EmblemMode,
    modifier: Modifier = Modifier,
    progress: Float = 0f,
    showOrbits: Boolean = false,
    showWaves: Boolean = false,
    audioLevelProvider: () -> Float = { 0f },
    accentOverride: Color? = null
) {
    val reduceMotion = LocalReduceMotion.current
    val targetAccent = accentOverride ?: when (mode) {
        EmblemMode.IDLE, EmblemMode.FOCUS -> AetherAccent
        EmblemMode.LISTENING, EmblemMode.SPEAKING, EmblemMode.COMPLETE -> AetherSuccess
        EmblemMode.THINKING -> AetherWarning
    }
    val accent by animateColorAsState(
        targetValue = targetAccent,
        animationSpec = tween(if (reduceMotion) 0 else 280),
        label = "aether_star_accent"
    )
    val smoothProgress by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(if (reduceMotion) 0 else 420, easing = FastOutSlowInEasing),
        label = "aether_star_progress"
    )

    val phase: Float
    val orbitAngle: Float
    if (reduceMotion || mode == EmblemMode.COMPLETE) {
        phase = 0.5f
        orbitAngle = 0f
    } else {
        val infinite = rememberInfiniteTransition(label = "aether_star_motion")
        val p by infinite.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(
                    durationMillis = when (mode) {
                        EmblemMode.IDLE -> 4200
                        EmblemMode.LISTENING -> 1400
                        EmblemMode.THINKING -> 2000
                        EmblemMode.SPEAKING -> 760
                        EmblemMode.FOCUS -> 4000
                        EmblemMode.COMPLETE -> 1000
                    },
                    easing = FastOutSlowInEasing
                ),
                repeatMode = RepeatMode.Reverse
            ),
            label = "aether_star_phase"
        )
        phase = p
        if (showOrbits && (mode == EmblemMode.THINKING || mode == EmblemMode.LISTENING || mode == EmblemMode.SPEAKING)) {
            val spin by infinite.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(
                    animation = tween(
                        durationMillis = if (mode == EmblemMode.THINKING) 6500 else 16000,
                        easing = LinearEasing
                    ),
                    repeatMode = RepeatMode.Restart
                ),
                label = "aether_star_orbit"
            )
            orbitAngle = spin
        } else {
            orbitAngle = (p - 0.5f) * 6f
        }
    }

    Canvas(modifier = modifier) {
        val liveAudio = if (reduceMotion) 0f else audioLevelProvider().coerceIn(0f, 1f)
        val scalePulse = when (mode) {
            EmblemMode.IDLE -> 0.98f + 0.03f * phase
            EmblemMode.LISTENING -> 0.97f + 0.06f * phase + 0.05f * liveAudio
            EmblemMode.THINKING -> 0.98f + 0.03f * phase
            EmblemMode.SPEAKING -> 0.97f + 0.08f * liveAudio + 0.03f * phase
            EmblemMode.FOCUS -> 0.99f + 0.015f * phase
            EmblemMode.COMPLETE -> 1.02f
        }
        val showRing = mode == EmblemMode.FOCUS || mode == EmblemMode.COMPLETE
        val ringProgress = when (mode) {
            EmblemMode.COMPLETE -> 1f
            EmblemMode.FOCUS -> smoothProgress.coerceAtLeast(0.03f)
            else -> 0f
        }
        val waveStrength = when {
            !showWaves -> 0f
            mode == EmblemMode.SPEAKING -> maxOf(liveAudio, 0.55f + 0.3f * phase)
            mode == EmblemMode.LISTENING -> maxOf(liveAudio * 0.8f, 0.4f + 0.25f * phase)
            mode == EmblemMode.THINKING -> 0.48f
            else -> 0.26f + 0.1f * phase
        }

        drawAetherStar(
            accent = accent,
            accentBright = AetherAccentBright,
            silver = AetherTextPrimary,
            voidColor = AetherBgPrimary,
            scalePulse = scalePulse,
            orbitAngleDeg = orbitAngle,
            ringProgress = ringProgress,
            ringTrackColor = AetherBorder,
            showRing = showRing,
            showOrbits = showOrbits,
            wavePhase = phase * (2f * PI.toFloat()),
            waveStrength = waveStrength,
            detailedReticle = true
        )
    }
}

private fun DrawScope.drawAetherStar(
    accent: Color,
    accentBright: Color,
    silver: Color,
    voidColor: Color,
    scalePulse: Float,
    orbitAngleDeg: Float,
    ringProgress: Float,
    ringTrackColor: Color,
    showRing: Boolean,
    showOrbits: Boolean,
    wavePhase: Float,
    waveStrength: Float,
    detailedReticle: Boolean
) {
    val d = min(size.width, size.height)
    val cx = size.width / 2f
    val cy = size.height / 2f
    val coreR = d * (if (showOrbits) 0.29f else 0.38f) * scalePulse

    // Subtle soft atmospheric aura strictly behind emblem
    if (showOrbits) {
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(accent.copy(alpha = 0.18f), accent.copy(alpha = 0.04f), Color.Transparent),
                center = Offset(cx, cy),
                radius = d * 0.48f
            ),
            radius = d * 0.48f,
            center = Offset(cx, cy)
        )
    }

    // Optional restrained horizontal harmonic wave ribbons (used in JARVIS hero view)
    if (waveStrength > 0.02f) {
        val halfW = size.width * 0.48f
        val lineCount = 3
        for (idx in 0 until lineCount) {
            val offsetFactor = (idx - 1) * 0.36f
            val path = Path()
            val amp = d * (0.04f + 0.035f * waveStrength) * (1f - idx * 0.16f)
            val steps = 32
            for (s in 0..steps) {
                val t = s.toFloat() / steps
                val x = cx - halfW + (halfW * 2f) * t
                val env = sin(t * PI).toFloat()
                val y = cy + sin(t * PI * 2.6 + wavePhase + idx * 1.1).toFloat() * amp * env +
                    offsetFactor * d * 0.03f
                if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(
                path = path,
                brush = Brush.horizontalGradient(
                    colors = listOf(
                        Color.Transparent,
                        accent.copy(alpha = (0.38f - idx * 0.08f) * waveStrength.coerceIn(0.3f, 1f)),
                        accentBright.copy(alpha = (0.55f - idx * 0.1f) * waveStrength.coerceIn(0.3f, 1f)),
                        accent.copy(alpha = (0.38f - idx * 0.08f) * waveStrength.coerceIn(0.3f, 1f)),
                        Color.Transparent
                    ),
                    startX = cx - halfW,
                    endX = cx + halfW
                ),
                style = Stroke(width = (1.1f + (2 - idx) * 0.3f).dp.toPx(), cap = StrokeCap.Round)
            )
        }
    }

    // Optional precision focus ring (used in Focus / Complete states)
    if (showRing) {
        val ringStroke = (d * 0.034f).coerceAtLeast(2.2f)
        val ringR = d * 0.455f
        val topLeft = Offset(cx - ringR, cy - ringR)
        val ringSize = Size(ringR * 2f, ringR * 2f)
        drawArc(
            color = ringTrackColor,
            startAngle = -90f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = topLeft,
            size = ringSize,
            style = Stroke(width = ringStroke, cap = StrokeCap.Round)
        )
        drawArc(
            brush = Brush.sweepGradient(
                colors = listOf(AetherAccentDim, accent, accentBright, accent)
            ),
            startAngle = -90f,
            sweepAngle = 360f * ringProgress.coerceIn(0f, 1f),
            useCenter = false,
            topLeft = topLeft,
            size = ringSize,
            style = Stroke(width = ringStroke, cap = StrokeCap.Round)
        )
    }

    // Optional tilted dual orbital rings (matching JARVIS companion hero in reference)
    if (showOrbits) {
        val rx1 = d * 0.34f
        val ry1 = d * 0.125f
        rotate(degrees = -22f + orbitAngleDeg * 0.12f, pivot = Offset(cx, cy)) {
            drawOval(
                brush = Brush.horizontalGradient(
                    colors = listOf(accent.copy(alpha = 0.25f), accentBright.copy(alpha = 0.92f), accent.copy(alpha = 0.2f)),
                    startX = cx - rx1,
                    endX = cx + rx1
                ),
                topLeft = Offset(cx - rx1, cy - ry1),
                size = Size(rx1 * 2f, ry1 * 2f),
                style = Stroke(width = (d * 0.011f).coerceAtLeast(1.8f))
            )
        }
        val rx2 = d * 0.28f
        val ry2 = d * 0.11f
        rotate(degrees = 26f - orbitAngleDeg * 0.09f, pivot = Offset(cx, cy)) {
            drawOval(
                brush = Brush.horizontalGradient(
                    colors = listOf(accent.copy(alpha = 0.15f), accent.copy(alpha = 0.65f), accentBright.copy(alpha = 0.85f)),
                    startX = cx - rx2,
                    endX = cx + rx2
                ),
                topLeft = Offset(cx - rx2, cy - ry2),
                size = Size(rx2 * 2f, ry2 * 2f),
                style = Stroke(width = (d * 0.008f).coerceAtLeast(1.2f))
            )
        }
    }

    // Thin circular compass reticle ring
    val reticleR = coreR * 0.94f
    val reticleStroke = (d * 0.012f).coerceAtLeast(1.0f)
    drawCircle(
        brush = Brush.verticalGradient(
            colors = listOf(accent.copy(alpha = 0.55f), accent.copy(alpha = 0.18f), accent.copy(alpha = 0.5f)),
            startY = cy - reticleR,
            endY = cy + reticleR
        ),
        radius = reticleR,
        center = Offset(cx, cy),
        style = Stroke(width = reticleStroke)
    )

    // Delicate cardinal crosshair ticks (left/right horizon ticks)
    if (detailedReticle) {
        val tickInner = reticleR * 0.90f
        val tickOuter = reticleR * 1.24f
        val tickColor = accentBright.copy(alpha = 0.45f)
        drawLine(tickColor, Offset(cx - tickOuter, cy), Offset(cx - tickInner, cy), strokeWidth = reticleStroke * 0.85f, cap = StrokeCap.Round)
        drawLine(tickColor, Offset(cx + tickInner, cy), Offset(cx + tickOuter, cy), strokeWidth = reticleStroke * 0.85f, cap = StrokeCap.Round)
    }

    // North faceted spindle needle
    val needleTopY = cy - coreR * 1.18f
    val needleBaseY = cy - coreR * 0.42f
    val needleHalfW = coreR * 0.17f
    val northLeft = Path().apply {
        moveTo(cx, needleTopY)
        lineTo(cx - needleHalfW, needleBaseY)
        lineTo(cx, needleBaseY)
        close()
    }
    val northRight = Path().apply {
        moveTo(cx, needleTopY)
        lineTo(cx, needleBaseY)
        lineTo(cx + needleHalfW, needleBaseY)
        close()
    }
    drawPath(northLeft, color = silver)
    drawPath(northRight, color = accent)

    // South faceted spindle needle
    val needleBotY = cy + coreR * 1.18f
    val southBaseY = cy + coreR * 0.42f
    val southLeft = Path().apply {
        moveTo(cx, needleBotY)
        lineTo(cx - needleHalfW, southBaseY)
        lineTo(cx, southBaseY)
        close()
    }
    val southRight = Path().apply {
        moveTo(cx, needleBotY)
        lineTo(cx, southBaseY)
        lineTo(cx + needleHalfW, southBaseY)
        close()
    }
    drawPath(southLeft, color = AetherAccentDim)
    drawPath(southRight, color = accentBright)

    // Upper hourglass-crown wing
    val wingW = coreR * 0.78f
    val wingTopY = cy - coreR * 0.42f
    val wingShoulderY = cy - coreR * 0.25f
    val wingCenterY = cy - coreR * 0.04f
    val upperWing = Path().apply {
        moveTo(cx - wingW, wingTopY)
        lineTo(cx + wingW, wingTopY)
        lineTo(cx + wingW * 0.72f, wingShoulderY)
        lineTo(cx + wingW * 0.36f, wingShoulderY)
        lineTo(cx, wingCenterY + coreR * 0.05f)
        lineTo(cx - wingW * 0.36f, wingShoulderY)
        lineTo(cx - wingW * 0.72f, wingShoulderY)
        close()
    }
    drawPath(
        upperWing,
        brush = Brush.horizontalGradient(
            colors = listOf(silver, silver.copy(alpha = 0.85f), Color(0xFF7CA4CF)),
            startX = cx - wingW,
            endX = cx + wingW
        )
    )
    // Inner cutout for crisp architectural silhouette
    val innerVoid = Path().apply {
        moveTo(cx - wingW * 0.27f, wingShoulderY + coreR * 0.01f)
        lineTo(cx + wingW * 0.27f, wingShoulderY + coreR * 0.01f)
        lineTo(cx, wingCenterY - coreR * 0.03f)
        close()
    }
    drawPath(innerVoid, color = voidColor)

    // Lower hourglass-chevron wings
    val lowerTopY = cy + coreR * 0.05f
    val lowerBotY = cy + coreR * 0.46f
    val lowerLeft = Path().apply {
        moveTo(cx, lowerTopY)
        lineTo(cx - wingW * 0.74f, lowerBotY)
        lineTo(cx - wingW * 0.42f, lowerBotY)
        lineTo(cx, lowerTopY + coreR * 0.16f)
        close()
    }
    val lowerRight = Path().apply {
        moveTo(cx, lowerTopY)
        lineTo(cx + wingW * 0.74f, lowerBotY)
        lineTo(cx + wingW * 0.42f, lowerBotY)
        lineTo(cx, lowerTopY + coreR * 0.16f)
        close()
    }
    drawPath(lowerLeft, color = silver.copy(alpha = 0.94f))
    drawPath(lowerRight, color = accentBright)
}
