package com.kairos.agent.proactive

import android.content.Context
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.device.NotificationHub
import com.kairos.agent.device.SystemStatus
import com.kairos.agent.voice.RateLimitManager
import java.util.Calendar

data class ProactiveSuggestion(
    val id: String,
    val title: String,
    val detail: String,
    val actionCommand: String
)

/**
 * Generates calm, opt-in suggestions based on battery, time, unread notifications,
 * and configuration state.
 */
object ProactiveSuggestions {

    fun generate(
        context: Context,
        settings: KairosSettings,
        rateLimitManager: RateLimitManager
    ): List<ProactiveSuggestion> {
        val out = mutableListOf<ProactiveSuggestion>()
        val snap = SystemStatus.snapshot(context, rateLimitManager)
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)

        if (snap.batteryPercent in 1..20 && !snap.isCharging) {
            out += ProactiveSuggestion(
                id = "low_battery",
                title = "Battery at ${snap.batteryPercent}%",
                detail = "Unplugged and low — consider plugging in or pausing Live View.",
                actionCommand = "diagnostics"
            )
        }
        if (hour in 22..23 || hour in 0..5) {
            out += ProactiveSuggestion(
                id = "late_night",
                title = "Evening Wrap-Up",
                detail = "Review unread notifications and check tomorrow's readiness.",
                actionCommand = "anything important?"
            )
        }
        val unread = NotificationHub.notifications.value.size
        if (unread > 0) {
            out += ProactiveSuggestion(
                id = "unread_notifs",
                title = "$unread unread notification(s)",
                detail = "Ask Kairos to triage what's important.",
                actionCommand = "anything important?"
            )
        }
        if (settings.groqApiKey.isBlank() && settings.geminiApiKey.isBlank()) {
            out += ProactiveSuggestion(
                id = "missing_keys",
                title = "Cloud AI keys blank",
                detail = "Add Groq or Gemini keys in Settings to unlock STT/TTS and planning.",
                actionCommand = "diagnostics"
            )
        }
        return out
    }
}
