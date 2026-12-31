package com.kairos.agent.core

import android.content.Context
import com.kairos.agent.intelligence.DecisionJournalStore
import com.kairos.agent.intelligence.LearningEngineStore
import com.kairos.agent.proactive.AutonomyRuleEngine
import com.kairos.agent.skills.MedicationRoutineStore
import com.kairos.agent.skills.NightShieldManager
import com.kairos.agent.skills.PersonalMovieProtocol
import com.kairos.agent.skills.StudyDnsFirewallService
import com.kairos.agent.skills.TomorrowPlanStore
import com.kairos.agent.skills.WebsitePolicyStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Unified read-only snapshot across existing Kairos stores.
 *
 * Intentionally does NOT migrate, merge, or delete any of the existing SharedPreferences,
 * Room, SQLite, or DataStore stores. Provides one safe, consistent read view for UI hubs,
 * diagnostics, overlay context, and upcoming Stage 2+ orchestration.
 */
data class PersonalIntelligenceSnapshot(
    val updatedAtMs: Long = 0L,
    val effectiveAssistantName: String = AgentConfig.DEFAULT_ASSISTANT_NAME,
    val firewallActive: Boolean = false,
    val firewallMode: String = "",
    val allowlistCount: Int = 0,
    val blocklistCount: Int = 0,
    val nightShieldEnabled: Boolean = false,
    val nightShieldActiveNow: Boolean = false,
    val tomorrowTaskCount: Int = 0,
    val tomorrowCompletedCount: Int = 0,
    val movieProtocolActiveToday: Boolean = false,
    val movieAllowanceConsumedToday: Boolean = false,
    val medicationRoutineEnabled: Boolean = false,
    val autonomyRulesEnabledCount: Int = 0,
    val usageAccessGranted: Boolean = false,
    val activeConversationTurns: Int = 0,
    val activeMissionCount: Int = 0,
    val pendingApprovalMissionCount: Int = 0,
    val learnedPatternCount: Int = 0,
    val openDecisionCount: Int = 0,
    val dueDecisionReviewCount: Int = 0
)

object PersonalIntelligenceState {
    private val _snapshot = MutableStateFlow(PersonalIntelligenceSnapshot())
    val snapshot: StateFlow<PersonalIntelligenceSnapshot> = _snapshot.asStateFlow()

    fun refresh(
        context: Context,
        assistantName: String = AgentConfig.DEFAULT_ASSISTANT_NAME
    ): PersonalIntelligenceSnapshot {
        val appCtx = context.applicationContext
        val websitePolicy = runCatching { WebsitePolicyStore.load(appCtx) }.getOrNull()
        val nightCfg = runCatching { NightShieldManager.loadConfig(appCtx) }.getOrNull()
        val tomorrow = runCatching { TomorrowPlanStore.load(appCtx) }.getOrNull()
        val movie = runCatching { PersonalMovieProtocol.load(appCtx) }.getOrNull()
        val med = runCatching { MedicationRoutineStore.load(appCtx) }.getOrNull()
        runCatching { AutonomyRuleEngine.load(appCtx) }
        val today = PersonalMovieProtocol.dateKey()
        val convCtx = runCatching {
            ConversationContextManager(appCtx).getRecentTurns(ConversationContextManager.MAX_STORED_TURNS).size
        }.getOrDefault(0)

        val missions = runCatching { com.kairos.agent.mission.MissionStore.load(appCtx) }.getOrDefault(emptyList())
        runCatching { LearningEngineStore.load(appCtx) }
        runCatching { DecisionJournalStore.load(appCtx) }
        val decisionInsights = DecisionJournalStore.computeInsights(DecisionJournalStore.entries.value)

        val next = PersonalIntelligenceSnapshot(
            updatedAtMs = System.currentTimeMillis(),
            effectiveAssistantName = assistantName.trim().ifBlank { AgentConfig.DEFAULT_ASSISTANT_NAME },
            firewallActive = StudyDnsFirewallService.state.value.active,
            firewallMode = websitePolicy?.mode?.name.orEmpty(),
            allowlistCount = websitePolicy?.allowlist?.size ?: 0,
            blocklistCount = websitePolicy?.blocklist?.size ?: 0,
            nightShieldEnabled = nightCfg?.enabled ?: false,
            nightShieldActiveNow = nightCfg?.let { NightShieldManager.isInCurfewWindow(it) } ?: false,
            tomorrowTaskCount = tomorrow?.tasks?.size ?: 0,
            tomorrowCompletedCount = tomorrow?.tasks?.count { it.completed } ?: 0,
            movieProtocolActiveToday = movie?.hasActiveGrant(today) ?: false,
            movieAllowanceConsumedToday = movie?.let { it.dailyAllowanceConsumed && it.consumedDate == today } ?: false,
            medicationRoutineEnabled = med?.enabled ?: false,
            autonomyRulesEnabledCount = AutonomyRuleEngine.rules.value.count { it.enabled },
            usageAccessGranted = UsageAccessHelper.isUsageAccessGranted(appCtx),
            activeConversationTurns = convCtx,
            activeMissionCount = missions.count { it.status.isActive() },
            pendingApprovalMissionCount = missions.count { it.status == com.kairos.agent.mission.MissionStatus.WAITING_APPROVAL },
            learnedPatternCount = LearningEngineStore.patterns.value.count { !it.archived },
            openDecisionCount = decisionInsights.openCount,
            dueDecisionReviewCount = decisionInsights.dueForReviewCount
        )
        _snapshot.value = next
        return next
    }
}
