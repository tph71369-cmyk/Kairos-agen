package com.kairos.agent.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherAccentDim
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherBorderIce
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherSurface
import com.kairos.agent.ui.theme.AetherSurfaceDim
import com.kairos.agent.ui.theme.AetherSurfaceElevated
import com.kairos.agent.ui.theme.AetherSurfaceTop
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.LocalReduceMotion
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Dark graphite card container with subtle vertical sheen and minimal cool border,
 * matching the KAIROS AETHER visual reference.
 */
@Composable
fun AetherSurfaceCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 20.dp,
    highlighted: Boolean = false,
    borderColor: Color = if (highlighted) AetherBorderIce else AetherBorder,
    onClick: (() -> Unit)? = null,
    contentPadding: Dp = 18.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(cornerRadius)
    val bgBrush = remember(highlighted) {
        Brush.verticalGradient(
            colors = if (highlighted) {
                listOf(Color(0xFF162130), Color(0xFF0E1520))
            } else {
                listOf(AetherSurfaceTop, AetherSurface)
            }
        )
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bgBrush)
            .border(width = 1.dp, color = borderColor, shape = shape)
            .then(
                if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick)
                else Modifier
            )
            .padding(contentPadding),
        content = content
    )
}

/**
 * Smooth ice-blue focus waveform drawn along the bottom of the Home hero status card.
 */
@Composable
fun AetherFocusWave(
    active: Boolean,
    accent: Color = AetherAccent,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.fillMaxWidth()) {
        val w = size.width
        val h = size.height
        val wavePath = Path()
        val fillPath = Path()
        val steps = 48
        val amp = h * (if (active) 0.34f else 0.22f)
        val baseY = h * 0.56f
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val x = t * w
            val envelope = sin(t * PI).toFloat()
            val y = baseY - (sin(t * PI * 2.1 - 0.6).toFloat() * amp * 0.85f +
                sin(t * PI * 4.2 + 0.5).toFloat() * amp * 0.22f) * envelope
            if (i == 0) {
                wavePath.moveTo(x, y)
                fillPath.moveTo(x, h)
                fillPath.lineTo(x, y)
            } else {
                wavePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }
        fillPath.lineTo(w, h)
        fillPath.close()

        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(accent.copy(alpha = if (active) 0.22f else 0.12f), Color.Transparent),
                startY = 0f,
                endY = h
            )
        )
        drawPath(
            path = wavePath,
            brush = Brush.horizontalGradient(
                colors = listOf(
                    accent.copy(alpha = 0.08f),
                    accent.copy(alpha = if (active) 0.90f else 0.55f),
                    AetherAccentBright.copy(alpha = if (active) 0.95f else 0.55f),
                    accent.copy(alpha = 0.10f)
                )
            ),
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        )
    }
}

/**
 * Crisp circular progress arc gauge with optional glowing endpoint bead.
 * Used for Home "Today's Progress" (mint-teal) and Study Mode hero countdown (ice blue).
 */
@Composable
fun AetherProgressRing(
    progress: Float,
    modifier: Modifier = Modifier,
    strokeWidth: Dp = 8.dp,
    trackColor: Color = AetherSurfaceElevated,
    accentStart: Color = AetherAccentDim,
    accentEnd: Color = AetherAccentBright,
    showEndpointDot: Boolean = false,
    centerContent: @Composable () -> Unit = {}
) {
    val reduceMotion = LocalReduceMotion.current
    val animatedProgress by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(if (reduceMotion) 0 else 420, easing = FastOutSlowInEasing),
        label = "aether_ring_progress"
    )
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val strokePx = strokeWidth.toPx()
            val inset = strokePx / 2f + 2.dp.toPx()
            val arcDiameter = min(size.width, size.height) - inset * 2f
            val topLeft = Offset((size.width - arcDiameter) / 2f, (size.height - arcDiameter) / 2f)
            val arcSize = Size(arcDiameter, arcDiameter)

            drawArc(
                color = trackColor,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round)
            )

            val sweep = 360f * animatedProgress
            if (sweep > 0.5f) {
                drawArc(
                    brush = Brush.sweepGradient(
                        colors = listOf(accentStart, accentEnd, accentStart)
                    ),
                    startAngle = -90f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
                if (showEndpointDot) {
                    val angleRad = ((-90f + sweep) * PI / 180.0)
                    val radius = arcDiameter / 2f
                    val dotX = size.width / 2f + (cos(angleRad) * radius).toFloat()
                    val dotY = size.height / 2f + (sin(angleRad) * radius).toFloat()
                    drawCircle(
                        color = accentEnd.copy(alpha = 0.28f),
                        radius = strokePx * 1.15f,
                        center = Offset(dotX, dotY)
                    )
                    drawCircle(
                        color = Color.White,
                        radius = strokePx * 0.45f,
                        center = Offset(dotX, dotY)
                    )
                }
            }
        }
        centerContent()
    }
}

/**
 * Compact dark graphite rounded-square action tile matching Home's quick-actions row.
 */
@Composable
fun AetherQuickTile(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    iconTint: Color = AetherAccentBright
) {
    val haptic = LocalHapticFeedback.current
    val shape = RoundedCornerShape(16.dp)
    Surface(
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        },
        shape = shape,
        color = AetherSurface,
        border = BorderStroke(1.dp, AetherBorder),
        modifier = modifier.heightIn(min = 78.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(iconTint.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = iconTint,
                    modifier = Modifier.size(19.dp)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = AetherTextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * Mini ascending bar chart rendered in Compose Canvas for Quick Insights & Analytics.
 */
@Composable
fun AetherMiniBarChart(
    values: List<Float>,
    modifier: Modifier = Modifier,
    barColorTop: Color = AetherAccentBright,
    barColorBottom: Color = Color(0xFF1F4570)
) {
    Canvas(modifier = modifier) {
        if (values.isEmpty()) return@Canvas
        val count = values.size
        val gap = 6.dp.toPx()
        val barWidth = ((size.width - gap * (count - 1)) / count).coerceAtLeast(4.dp.toPx())
        val maxVal = (values.maxOrNull() ?: 1f).coerceAtLeast(0.01f)
        values.forEachIndexed { i, raw ->
            val ratio = (raw / maxVal).coerceIn(0.14f, 1f)
            val barH = size.height * ratio
            val x = i * (barWidth + gap)
            val y = size.height - barH
            drawRoundRect(
                brush = Brush.verticalGradient(
                    colors = listOf(barColorTop, barColorBottom),
                    startY = y,
                    endY = size.height
                ),
                topLeft = Offset(x, y),
                size = Size(barWidth, barH),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
            )
        }
    }
}

/**
 * Sleek capsule toggle matching the reference's crisp ice-blue switch with 48dp touch target.
 */
@Composable
fun AetherToggleSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val trackColor by animateColorAsState(
        targetValue = if (checked) AetherAccent else Color(0xFF283444),
        animationSpec = tween(160),
        label = "aether_switch_track"
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 22.dp else 3.dp,
        animationSpec = tween(160),
        label = "aether_switch_thumb"
    )
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Switch
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onCheckedChange(!checked)
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .width(46.dp)
                .height(26.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(trackColor),
            contentAlignment = Alignment.CenterStart
        ) {
            Box(
                modifier = Modifier
                    .offset(x = thumbOffset)
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(if (checked) Color(0xFFF6FAFF) else Color(0xFF91A0B3))
            )
        }
    }
}

/**
 * Sleek dark graphite status strip with tinted leading icon (used for "Focus Mode Active"
 * on Study Mode and "Schedule Blocking" on App Blocking).
 */
@Composable
fun AetherStatusStrip(
    title: String,
    subtitle: String,
    icon: ImageVector,
    iconTint: Color = AetherSuccess,
    trailing: @Composable (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(16.dp)
    Surface(
        onClick = onClick ?: {},
        enabled = onClick != null,
        shape = shape,
        color = AetherSurface,
        border = BorderStroke(1.dp, AetherBorder),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(iconTint.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(21.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = AetherTextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = AetherTextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (trailing != null) trailing()
        }
    }
}

/**
 * Restrained ambient orbital halo drawn softly behind hero headers.
 */
@Composable
fun AetherAmbientOrbBackdrop(
    modifier: Modifier = Modifier,
    centerXFraction: Float = 0.86f,
    centerYFraction: Float = 0.14f
) {
    Canvas(modifier = modifier) {
        val center = Offset(size.width * centerXFraction, size.height * centerYFraction)
        val outerR = min(size.width, size.height) * 0.42f
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(AetherAccent.copy(alpha = 0.13f), AetherAccentDim.copy(alpha = 0.04f), Color.Transparent),
                center = center,
                radius = outerR
            ),
            radius = outerR,
            center = center
        )
        drawCircle(
            color = AetherAccent.copy(alpha = 0.14f),
            radius = outerR * 0.56f,
            center = center,
            style = Stroke(width = 1.dp.toPx())
        )
        drawCircle(
            color = AetherAccentBright.copy(alpha = 0.08f),
            radius = outerR * 0.78f,
            center = center,
            style = Stroke(width = 0.8.dp.toPx())
        )
    }
}

/** Simple recessed horizontal rounded progress bar matching Study Mode "Session Goal". */
@Composable
fun AetherHorizontalProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    height: Dp = 8.dp,
    accentStart: Color = AetherAccentDim,
    accentEnd: Color = AetherAccentBright
) {
    val reduceMotion = LocalReduceMotion.current
    val anim by animateFloatAsState(
        targetValue = progress.coerceIn(0f, 1f),
        animationSpec = tween(if (reduceMotion) 0 else 420, easing = FastOutSlowInEasing),
        label = "aether_hbar"
    )
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(999.dp))
            .background(AetherSurfaceDim)
            .border(0.5.dp, AetherBorder, RoundedCornerShape(999.dp))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth(anim.coerceAtLeast(if (anim > 0f) 0.03f else 0f))
                .height(height)
                .clip(RoundedCornerShape(999.dp))
                .background(Brush.horizontalGradient(listOf(accentStart, accentEnd)))
        )
    }
}
