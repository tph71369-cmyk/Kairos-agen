package com.kairos.agent.proactive

import android.content.Context
import java.util.Locale

data class ParsedAutonomyDraft(
    val name: String,
    val trigger: AutonomyTriggerType,
    val action: AutonomyActionType,
    val tier: AutonomyTier,
    val matchedTriggerPhrase: String,
    val matchedActionPhrase: String,
    val confidencePercent: Int
)

/**
 * Deterministic Natural-Language → AutonomyRule builder that commits validated
 * rules straight into the existing [AutonomyRuleEngine] without network latency.
 */
object NaturalLanguageAutonomyBuilder {

    fun parse(rawInput: String): ParsedAutonomyDraft? {
        val text = rawInput.trim().lowercase(Locale.US)
        if (text.length < 8) return null

        val triggerMatch: Pair<AutonomyTriggerType, String>? = when {
            listOf("battery low", "low battery", "battery <", "battery below", "battery drops", "battery is low")
                .any { text.contains(it) } -> AutonomyTriggerType.BATTERY_LOW to "battery low"

            listOf("blocked 3", "3+ blocked", "repeated block", "keep opening", "blocked three", "blocked tap")
                .any { text.contains(it) } -> AutonomyTriggerType.REPEATED_BLOCK to "repeated blocked taps"

            listOf("exam soon", "exam week", "exam in", "before exam", "exam is soon", "upcoming exam")
                .any { text.contains(it) } -> AutonomyTriggerType.EXAM_SOON to "exam soon"

            listOf("focus starts", "start focus", "begin focus", "when i focus", "focus begins", "study starts")
                .any { text.contains(it) } -> AutonomyTriggerType.FOCUS_STARTED to "focus started"

            listOf("focus ends", "end focus", "after focus", "finish focus", "stop focus", "study ends")
                .any { text.contains(it) } -> AutonomyTriggerType.FOCUS_ENDED to "focus ended"

            else -> null
        }

        val actionMatch: Pair<AutonomyActionType, String>? = when {
            listOf("exam mode", "strict block", "exam profile")
                .any { text.contains(it) } -> AutonomyActionType.ENABLE_EXAM_MODE to "switch to Exam Mode"

            listOf("reading mode", "reading profile")
                .any { text.contains(it) } -> AutonomyActionType.ENABLE_READING_MODE to "switch to Reading Mode"

            listOf("brown noise", "play noise", "ambient audio", "start audio", "soundscape")
                .any { text.contains(it) } -> AutonomyActionType.START_BROWN_NOISE to "play Brown Noise"

            listOf("stop audio", "silence audio", "mute audio", "turn off audio", "pause noise")
                .any { text.contains(it) } -> AutonomyActionType.STOP_AUDIO to "stop ambient audio"

            listOf("disable firewall", "stop firewall", "turn off firewall")
                .any { text.contains(it) } -> AutonomyActionType.STOP_FIREWALL to "disable Study Firewall"

            listOf("firewall", "block websites", "dns shield")
                .any { text.contains(it) } -> AutonomyActionType.START_FIREWALL to "enable Study Firewall"

            listOf("power save", "throttle", "save battery", "battery saver")
                .any { text.contains(it) } -> AutonomyActionType.POWER_SAVE_NOTE to "throttle background checks"

            listOf("log only", "just log", "just remind", "suggest")
                .any { text.contains(it) } -> AutonomyActionType.LOG_ONLY to "log suggestion"

            else -> null
        }

        val (trigger, triggerPhrase) = triggerMatch ?: return null
        val (action, actionPhrase) = actionMatch ?: return null

        val tier = when {
            listOf("require pin", "ask pin", "with pin", "pin confirm").any { text.contains(it) } ->
                AutonomyTier.PIN_REQUIRED
            listOf("ask me", "approve", "confirm", "check first", "1-tap", "one tap").any { text.contains(it) } ->
                AutonomyTier.APPROVE_1TAP
            listOf("observe only", "just observe", "don't execute").any { text.contains(it) } ->
                AutonomyTier.OBSERVE
            else -> AutonomyTier.AUTO_SAFE
        }

        val name = "${trigger.label} → ${action.label}".take(64)
        return ParsedAutonomyDraft(
            name = name,
            trigger = trigger,
            action = action,
            tier = tier,
            matchedTriggerPhrase = triggerPhrase,
            matchedActionPhrase = actionPhrase,
            confidencePercent = 92
        )
    }

    fun commitDraft(context: Context, draft: ParsedAutonomyDraft): AutonomyRule {
        AutonomyRuleEngine.load(context)
        AutonomyRuleEngine.addCustomRule(
            context = context,
            name = draft.name,
            trigger = draft.trigger,
            action = draft.action,
            tier = draft.tier
        )
        return AutonomyRuleEngine.rules.value.last()
    }
}
