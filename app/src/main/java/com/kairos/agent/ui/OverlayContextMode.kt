package com.kairos.agent.ui

/**
 * Context-sensitive modes for the existing [LiveAssistantOverlay] Ambient Command Centre.
 * Pure selection logic — does not create any duplicate overlay service.
 */
enum class OverlayContextMode(val label: String) {
    STUDY("Study"),
    MEDIA("Media"),
    FILES("Files"),
    MISSION("Mission"),
    RECOVERY("Recovery"),
    GENERAL("General")
}

data class OverlayQuickAction(
    val label: String,
    val command: String
)

object OverlayContextResolver {

    fun resolve(
        coreState: CoreVisualState = CoreVisualState.IDLE,
        activeMissionActive: Boolean = false,
        focusSessionActive: Boolean = false,
        recentAppPackage: String = ""
    ): OverlayContextMode {
        val pkg = recentAppPackage.lowercase()
        return when {
            coreState == CoreVisualState.THREAT -> OverlayContextMode.RECOVERY
            focusSessionActive -> OverlayContextMode.STUDY
            activeMissionActive -> OverlayContextMode.MISSION
            listOf("youtube", "spotify", "vlc", "netflix", "mxtech", "music", "video").any { it in pkg } ->
                OverlayContextMode.MEDIA
            listOf("documentsui", "files", "drive", "docs", "pdf", "office", "reader", "adobe", "word", "sheet").any { it in pkg } ->
                OverlayContextMode.FILES
            else -> OverlayContextMode.GENERAL
        }
    }

    fun quickActions(mode: OverlayContextMode): List<OverlayQuickAction> = when (mode) {
        OverlayContextMode.STUDY -> listOf(
            OverlayQuickAction("Hint", "Give me a quick study hint"),
            OverlayQuickAction("Pause", "Pause focus session"),
            OverlayQuickAction("Next", "What is my next study step?")
        )
        OverlayContextMode.MEDIA -> listOf(
            OverlayQuickAction("Pause", "Pause media"),
            OverlayQuickAction("Vol-", "Lower volume"),
            OverlayQuickAction("Focus", "Back to study")
        )
        OverlayContextMode.FILES -> listOf(
            OverlayQuickAction("Summarize", "Summarize this file"),
            OverlayQuickAction("Key Pts", "Extract key points"),
            OverlayQuickAction("Quiz", "Create 3 quiz questions")
        )
        OverlayContextMode.MISSION -> listOf(
            OverlayQuickAction("Status", "Show active mission status"),
            OverlayQuickAction("Resume", "Resume last task"),
            OverlayQuickAction("Stop", "Stop active mission")
        )
        OverlayContextMode.RECOVERY -> listOf(
            OverlayQuickAction("Stand Down", "Stand down"),
            OverlayQuickAction("Status", "Show system status"),
            OverlayQuickAction("Quiet", "Stop listening")
        )
        OverlayContextMode.GENERAL -> listOf(
            OverlayQuickAction("Plan", "What is on my plan today?"),
            OverlayQuickAction("Resume", "Where did I stop?"),
            OverlayQuickAction("Focus", "Start study focus")
        )
    }
}
