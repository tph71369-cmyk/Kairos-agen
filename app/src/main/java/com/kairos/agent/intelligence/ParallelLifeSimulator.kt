package com.kairos.agent.intelligence

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

enum class RevisionStrategy(
    val label: String,
    val retentionFactorEstimate: Float,
    val summary: String
) {
    SPACED(
        label = "Spaced",
        retentionFactorEstimate = 1.15f,
        summary = "Short repeated intervals improve long-term recall at the cost of extra setup switching."
    ),
    MIXED(
        label = "Mixed",
        retentionFactorEstimate = 1.05f,
        summary = "Balances focused learning blocks with brief recall checks."
    ),
    BLOCKED(
        label = "Blocked",
        retentionFactorEstimate = 0.90f,
        summary = "Fast single-topic progress now, but usually needs follow-up review to avoid forgetting."
    )
}

enum class ScenarioFeasibility(val label: String) {
    COMFORTABLE("Comfortable"),
    TIGHT("Tight"),
    AT_RISK("At Risk")
}

data class SimulationInput(
    val remainingTopics: Int,
    val minutesPerTopic: Int,
    val daysUntilDeadline: Int,
    val dailyStudyMinutes: Int,
    val wakeUpHour: Int = 7,
    val wakeShiftMinutes: Int = -60,
    val missedSessions: Int = 1,
    val sessionLengthMinutes: Int = 50,
    val revisionStrategy: RevisionStrategy = RevisionStrategy.MIXED
)

data class SimulatedScenario(
    val id: String,
    val title: String,
    val subtitle: String,
    val totalAvailableMinutes: Int,
    val effectiveStudyMinutes: Int,
    val requiredMinutes: Int,
    val spareMinutes: Int,
    val requiredDailyMinutes: Int,
    val estimatedCompletionDays: Int,
    val feasibility: ScenarioFeasibility,
    val tradeoffNote: String
)

data class ParallelSimulationReport(
    val input: SimulationInput,
    val scenarios: List<SimulatedScenario>,
    val bestFitScenarioId: String,
    val assumptions: List<String>,
    val uncertainties: List<String>,
    val comparisonSummary: String
)

/**
 * Deterministic, transparent scenario comparison engine for the Parallel Life Simulator.
 *
 * Compares hypothetical wake-up shifts, deadline workloads, revision strategies, and
 * missed study sessions without claiming guaranteed real-world outcomes.
 */
object ParallelLifeSimulator {

    fun simulate(raw: SimulationInput): ParallelSimulationReport {
        val input = raw.copy(
            remainingTopics = raw.remainingTopics.coerceIn(1, 200),
            minutesPerTopic = raw.minutesPerTopic.coerceIn(10, 480),
            daysUntilDeadline = raw.daysUntilDeadline.coerceIn(1, 365),
            dailyStudyMinutes = raw.dailyStudyMinutes.coerceIn(15, 720),
            wakeUpHour = raw.wakeUpHour.coerceIn(4, 12),
            wakeShiftMinutes = raw.wakeShiftMinutes.coerceIn(-180, 180),
            missedSessions = raw.missedSessions.coerceIn(0, 20),
            sessionLengthMinutes = raw.sessionLengthMinutes.coerceIn(15, 180)
        )

        val baseRequired = input.remainingTopics * input.minutesPerTopic
        val bufferFactor = when (input.revisionStrategy) {
            RevisionStrategy.SPACED -> 1.15f
            RevisionStrategy.MIXED -> 1.08f
            RevisionStrategy.BLOCKED -> 1.0f
        }
        val requiredWithStrategy = (baseRequired * bufferFactor).roundToInt()

        val baseTotal = input.dailyStudyMinutes * input.daysUntilDeadline
        val baseline = buildScenario(
            id = "baseline",
            title = "Current Schedule",
            subtitle = "${input.dailyStudyMinutes}m/day · Wake ${formatHour(input.wakeUpHour)} · ${input.revisionStrategy.label}",
            totalAvailableMinutes = baseTotal,
            requiredMinutes = requiredWithStrategy,
            days = input.daysUntilDeadline,
            retentionFactor = input.revisionStrategy.retentionFactorEstimate,
            tradeoffNote = input.revisionStrategy.summary
        )

        val wakeDeltaMinutes = -input.wakeShiftMinutes // waking 60m earlier yields +60m raw window (assume 65% usable)
        val usableWakeDelta = (wakeDeltaMinutes * 0.65f).roundToInt()
        val shiftedDaily = (input.dailyStudyMinutes + usableWakeDelta).coerceAtLeast(15)
        val wakeLabel = if (input.wakeShiftMinutes < 0) {
            "Wake ${-input.wakeShiftMinutes}m Earlier"
        } else if (input.wakeShiftMinutes > 0) {
            "Wake ${input.wakeShiftMinutes}m Later"
        } else {
            "No Wake Shift"
        }
        val wakeScenario = buildScenario(
            id = "wake_shift",
            title = wakeLabel,
            subtitle = "Est. ${shiftedDaily}m/day usable (${if (usableWakeDelta >= 0) "+" else ""}${usableWakeDelta}m/day)",
            totalAvailableMinutes = shiftedDaily * input.daysUntilDeadline,
            requiredMinutes = requiredWithStrategy,
            days = input.daysUntilDeadline,
            retentionFactor = input.revisionStrategy.retentionFactorEstimate,
            tradeoffNote = if (input.wakeShiftMinutes < 0) {
                "Earlier starts may add focus time, but only if sleep duration stays adequate."
            } else {
                "Later starts protect rest, though evening sessions often face higher fatigue."
            }
        )

        val missedLoss = input.missedSessions * input.sessionLengthMinutes
        val missedTotal = (baseTotal - missedLoss).coerceAtLeast(0)
        val missedScenario = buildScenario(
            id = "missed_sessions",
            title = "If ${input.missedSessions} Session(s) Missed",
            subtitle = "-${missedLoss}m total vs baseline (${input.sessionLengthMinutes}m each)",
            totalAvailableMinutes = missedTotal,
            requiredMinutes = requiredWithStrategy,
            days = input.daysUntilDeadline,
            retentionFactor = input.revisionStrategy.retentionFactorEstimate,
            tradeoffNote = "Skipping sessions concentrates remaining work into fewer days unless scope is trimmed."
        )

        val altStrategy = when (input.revisionStrategy) {
            RevisionStrategy.SPACED -> RevisionStrategy.BLOCKED
            RevisionStrategy.BLOCKED -> RevisionStrategy.SPACED
            RevisionStrategy.MIXED -> RevisionStrategy.SPACED
        }
        val altBuffer = when (altStrategy) {
            RevisionStrategy.SPACED -> 1.15f
            RevisionStrategy.MIXED -> 1.08f
            RevisionStrategy.BLOCKED -> 1.0f
        }
        val altScenario = buildScenario(
            id = "alt_strategy",
            title = "${altStrategy.label} Strategy Alternative",
            subtitle = "Same ${input.dailyStudyMinutes}m/day with ${altStrategy.label.lowercase()} review",
            totalAvailableMinutes = baseTotal,
            requiredMinutes = (baseRequired * altBuffer).roundToInt(),
            days = input.daysUntilDeadline,
            retentionFactor = altStrategy.retentionFactorEstimate,
            tradeoffNote = altStrategy.summary
        )

        val scenarios = listOf(baseline, wakeScenario, missedScenario, altScenario)
        val bestFit = scenarios
            .sortedWith(
                compareByDescending<SimulatedScenario> { it.feasibility == ScenarioFeasibility.COMFORTABLE }
                    .thenByDescending { it.feasibility == ScenarioFeasibility.TIGHT }
                    .thenByDescending { it.spareMinutes }
            )
            .first()

        val assumptions = listOf(
            "Estimate assumes ~65% of any earlier wake-up shift becomes usable focus time.",
            "Spaced review adds ~15% overhead; mixed adds ~8%; blocked uses 0% extra buffer.",
            "Each topic is weighted equally at ${input.minutesPerTopic} minutes."
        )
        val uncertainties = listOf(
            "Actual topic difficulty, unexpected interruptions, and sleep quality are not modeled.",
            "Fatigue and motivation shifts can widen or narrow real daily capacity.",
            "These scenarios are planning estimates, not guaranteed outcomes."
        )
        val summary = buildString {
            append("Required work estimate: ${requiredWithStrategy}m across ${input.daysUntilDeadline} day(s) ")
            append("(${baseline.requiredDailyMinutes}m/day). ")
            append("Current schedule is ${baseline.feasibility.label.lowercase()} ")
            append("(${if (baseline.spareMinutes >= 0) "+${baseline.spareMinutes}m buffer" else "${baseline.spareMinutes}m shortfall"}). ")
            append("On raw margin, '${bestFit.title}' provides the largest estimate buffer.")
        }

        return ParallelSimulationReport(
            input = input,
            scenarios = scenarios,
            bestFitScenarioId = bestFit.id,
            assumptions = assumptions,
            uncertainties = uncertainties,
            comparisonSummary = summary
        )
    }

    private fun buildScenario(
        id: String,
        title: String,
        subtitle: String,
        totalAvailableMinutes: Int,
        requiredMinutes: Int,
        days: Int,
        retentionFactor: Float,
        tradeoffNote: String
    ): SimulatedScenario {
        val effective = (totalAvailableMinutes * retentionFactor.coerceIn(0.75f, 1.25f)).roundToInt()
        val spare = totalAvailableMinutes - requiredMinutes
        val reqDaily = ceil(requiredMinutes.toDouble() / max(1, days).toDouble()).toInt()
        val avgDailyAvailable = (totalAvailableMinutes.toDouble() / max(1, days).toDouble()).coerceAtLeast(1.0)
        val estDays = ceil(requiredMinutes.toDouble() / avgDailyAvailable).toInt()
        val feasibility = when {
            spare >= max(30, (requiredMinutes * 0.15f).roundToInt()) -> ScenarioFeasibility.COMFORTABLE
            spare >= 0 -> ScenarioFeasibility.TIGHT
            else -> ScenarioFeasibility.AT_RISK
        }
        return SimulatedScenario(
            id = id,
            title = title,
            subtitle = subtitle,
            totalAvailableMinutes = totalAvailableMinutes,
            effectiveStudyMinutes = effective,
            requiredMinutes = requiredMinutes,
            spareMinutes = spare,
            requiredDailyMinutes = reqDaily,
            estimatedCompletionDays = estDays,
            feasibility = feasibility,
            tradeoffNote = tradeoffNote
        )
    }

    private fun formatHour(hour24: Int): String {
        val h = hour24.coerceIn(0, 23)
        val suffix = if (h < 12) "AM" else "PM"
        val h12 = when {
            h == 0 -> 12
            h > 12 -> h - 12
            else -> h
        }
        return "$h12:00 $suffix"
    }
}
