package com.kairos.agent.ui.theme

import androidx.compose.ui.graphics.Color

// ---------------------------------------------------------------------------
// KAIROS AETHER — Precision Graphite & Ice-Blue Design Palette
// Inspired by the visual reference: deep graphite void, subtle cool borders,
// restrained ice-blue lighting, mint-teal progress & protection status.
// ---------------------------------------------------------------------------

// Background & Surface Architecture
val AetherBgPrimary = Color(0xFF06080D)       // Deep graphite-void canvas
val AetherBgSecondary = Color(0xFF0B0F16)     // Bottom bar / rail / structural chrome
val AetherSurface = Color(0xFF121821)         // Primary card surface
val AetherSurfaceTop = Color(0xFF171F2B)      // Subtle top gradient stop on cards
val AetherSurfaceElevated = Color(0xFF1A2330) // Raised controls / bubbles / input capsule
val AetherSurfaceDim = Color(0xFF0D1219)      // Recessed tracks & secondary rows
val AetherBorder = Color(0xFF233042)          // Crisp minimal 1dp graphite hairline
val AetherBorderIce = Color(0xFF33557A)       // Restrained lit edge for hero/active cards
val AetherBorderSubtle = Color(0x18EEF4FB)    // Fine translucent architectural hairline
val AetherBorderStrong = Color(0xFF34455B)    // Focused / active border highlight

// Ink & Typography Hierarchy
val AetherTextPrimary = Color(0xFFF3F6FA)     // Crisp high-contrast ice-white (AAA)
val AetherTextSecondary = Color(0xFF9EAAB9)   // Cool slate secondary ink (AAA)
val AetherTextMuted = Color(0xFF778699)       // Muted caption ink (AA on primary/surface)

// Signature Brand Accent — Ice Blue (use purposefully & cleanly)
val AetherAccent = Color(0xFF56B0FF)          // Core ice-blue accent
val AetherAccentBright = Color(0xFF8CCBFF)    // Specular highlight facet
val AetherAccentDim = Color(0xFF2F78C4)       // Deep blue bevel / gradient anchor
val AetherAccentContainer = Color(0xFF122840) // Tinted icon/chip backdrop
val AetherAccentOnContainer = Color(0xFFCDE7FF)
val AetherOnAccent = Color(0xFF051220)        // High-contrast dark ink on ice blue

// Semantic Status Indicators (Instrument-Grade)
val AetherSuccess = Color(0xFF4CD6A9)         // Mint-teal progress ring & active shield
val AetherSuccessBg = Color(0xFF0E2620)
val AetherOnSuccess = Color(0xFF051F17)

val AetherWarning = Color(0xFFE8BA72)
val AetherWarningBg = Color(0xFF261E11)
val AetherOnWarning = Color(0xFF241705)

val AetherError = Color(0xFFE47D83)
val AetherErrorBg = Color(0xFF2A1417)
val AetherOnError = Color(0xFF2B080B)

// Semantic state aliases (mapped strictly to Aether palette)
val StateListeningGreen = AetherSuccess
val StateActingAmber = AetherWarning
val StateLimitedCoral = AetherError
val StatusDangerBg = AetherErrorBg
val StatusSuccessBg = AetherSuccessBg
val StatusWarningBg = AetherWarningBg
