package com.kairos.agent.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.kairos.agent.core.OrbState

val LocalReduceMotion = staticCompositionLocalOf { false }

/**
 * KAIROS AETHER Motion Language
 * Calibrated instrument feel — zero rubbery overshoot, crisp deceleration.
 */
object AetherMotion {
    private val StandardEase = CubicBezierEasing(0.22f, 1.0f, 0.36f, 1.0f)

    fun <T> snappySpring() = spring<T>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium
    )

    fun <T> settleSpring() = spring<T>(
        dampingRatio = 0.90f,
        stiffness = Spring.StiffnessMediumLow
    )

    fun <T> standardTween(durationMs: Int = 220) = tween<T>(
        durationMillis = durationMs,
        easing = StandardEase
    )

    fun <T> fastTween(durationMs: Int = 140) = tween<T>(
        durationMillis = durationMs,
        easing = StandardEase
    )
}

private val AetherDarkColorScheme = darkColorScheme(
    primary = AetherAccent,
    onPrimary = AetherOnAccent,
    primaryContainer = AetherAccentContainer,
    onPrimaryContainer = AetherAccentOnContainer,
    secondary = AetherSuccess,
    onSecondary = AetherOnSuccess,
    secondaryContainer = AetherSuccessBg,
    onSecondaryContainer = AetherSuccess,
    tertiary = AetherWarning,
    onTertiary = AetherOnWarning,
    tertiaryContainer = AetherWarningBg,
    onTertiaryContainer = AetherWarning,
    background = AetherBgPrimary,
    onBackground = AetherTextPrimary,
    surface = AetherBgPrimary,
    onSurface = AetherTextPrimary,
    surfaceVariant = AetherSurface,
    onSurfaceVariant = AetherTextSecondary,
    surfaceContainerLowest = AetherBgPrimary,
    surfaceContainerLow = AetherBgSecondary,
    surfaceContainer = AetherSurface,
    surfaceContainerHigh = AetherSurfaceElevated,
    surfaceContainerHighest = AetherSurfaceElevated,
    outline = AetherBorderStrong,
    outlineVariant = AetherBorder,
    error = AetherError,
    onError = AetherOnError,
    errorContainer = AetherErrorBg,
    onErrorContainer = AetherError
)

@Composable
fun KairosTheme(
    reduceMotion: Boolean = false,
    content: @Composable () -> Unit
) {
    CompositionLocalProvider(LocalReduceMotion provides reduceMotion) {
        MaterialTheme(
            colorScheme = AetherDarkColorScheme,
            typography = AetherTypography,
            shapes = AetherShapes,
            content = content
        )
    }
}

fun orbAccentColor(state: OrbState): Color = when (state) {
    OrbState.IDLE -> AetherAccent
    OrbState.LISTENING -> AetherSuccess
    OrbState.THINKING -> AetherWarning
    OrbState.ACTING -> AetherAccent
    OrbState.SPEAKING -> AetherAccent
    OrbState.LIMITED -> AetherError
}
