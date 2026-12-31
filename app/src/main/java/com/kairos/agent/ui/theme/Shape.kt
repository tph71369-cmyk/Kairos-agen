package com.kairos.agent.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/** KAIROS AETHER — Crisp architectural corner radii. */
object AetherRadius {
    val Xs = 6.dp
    val Sm = 8.dp
    val Md = 12.dp
    val Lg = 16.dp
    val Xl = 22.dp
    val Pill = 999.dp
}

/** KAIROS AETHER — Consistent 4dp/8dp spatial grid tokens. */
object AetherSpacing {
    val Xxs = 4.dp
    val Xs = 8.dp
    val Sm = 12.dp
    val Md = 16.dp
    val Lg = 24.dp
    val Xl = 32.dp
}

val AetherShapes = Shapes(
    extraSmall = RoundedCornerShape(AetherRadius.Xs),
    small = RoundedCornerShape(AetherRadius.Sm),
    medium = RoundedCornerShape(AetherRadius.Md),
    large = RoundedCornerShape(AetherRadius.Lg),
    extraLarge = RoundedCornerShape(AetherRadius.Xl)
)
