package com.kairos.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kairos.agent.intelligence.ParallelLifeSimulator
import com.kairos.agent.intelligence.RevisionStrategy
import com.kairos.agent.intelligence.ScenarioFeasibility
import com.kairos.agent.intelligence.SimulatedScenario
import com.kairos.agent.intelligence.SimulationInput
import com.kairos.agent.ui.components.AetherSurfaceCard
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherBgPrimary
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.AetherWarning

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ParallelLifeSimulatorScreen(
    assistantName: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    var remainingTopics by remember { mutableIntStateOf(6) }
    var minutesPerTopic by remember { mutableIntStateOf(45) }
    var daysUntilDeadline by remember { mutableIntStateOf(4) }
    var dailyStudyMinutes by remember { mutableIntStateOf(90) }
    var wakeShiftMinutes by remember { mutableIntStateOf(-60) }
    var missedSessions by remember { mutableIntStateOf(1) }
    var strategy by remember { mutableStateOf(RevisionStrategy.MIXED) }

    val report = remember(
        remainingTopics,
        minutesPerTopic,
        daysUntilDeadline,
        dailyStudyMinutes,
        wakeShiftMinutes,
        missedSessions,
        strategy
    ) {
        ParallelLifeSimulator.simulate(
            SimulationInput(
                remainingTopics = remainingTopics,
                minutesPerTopic = minutesPerTopic,
                daysUntilDeadline = daysUntilDeadline,
                dailyStudyMinutes = dailyStudyMinutes,
                wakeShiftMinutes = wakeShiftMinutes,
                missedSessions = missedSessions,
                revisionStrategy = strategy
            )
        )
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AetherBgPrimary)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 860.dp)
                .align(Alignment.TopCenter)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("simulator_back_btn")) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = AetherTextPrimary)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Parallel Life Simulator",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = AetherTextPrimary
                    )
                    Text(
                        text = "Compare schedule, strategy & deadline estimates · $assistantName",
                        style = MaterialTheme.typography.bodySmall,
                        color = AetherTextSecondary
                    )
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item(key = "sim_summary") {
                    AetherSurfaceCard(highlighted = true, cornerRadius = 20.dp) {
                        ToolTag(text = "ESTIMATE ONLY · NOT A GUARANTEE", accent = AetherWarning)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = report.comparisonSummary,
                            style = MaterialTheme.typography.bodyMedium,
                            color = AetherTextPrimary
                        )
                    }
                }

                item(key = "sim_controls") {
                    AetherSurfaceCard(contentPadding = 14.dp) {
                        Text("Adjust Assumptions", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = AetherTextPrimary)
                        Spacer(modifier = Modifier.height(8.dp))
                        SimulatorStepperRow(
                            label = "Remaining topics",
                            valueText = "$remainingTopics",
                            onDecrement = { remainingTopics = (remainingTopics - 1).coerceAtLeast(1) },
                            onIncrement = { remainingTopics = (remainingTopics + 1).coerceAtMost(40) },
                            tagPrefix = "sim_topics"
                        )
                        SimulatorStepperRow(
                            label = "Minutes per topic",
                            valueText = "${minutesPerTopic}m",
                            onDecrement = { minutesPerTopic = (minutesPerTopic - 15).coerceAtLeast(15) },
                            onIncrement = { minutesPerTopic = (minutesPerTopic + 15).coerceAtMost(180) },
                            tagPrefix = "sim_mins_topic"
                        )
                        SimulatorStepperRow(
                            label = "Days until deadline",
                            valueText = "$daysUntilDeadline d",
                            onDecrement = { daysUntilDeadline = (daysUntilDeadline - 1).coerceAtLeast(1) },
                            onIncrement = { daysUntilDeadline = (daysUntilDeadline + 1).coerceAtMost(60) },
                            tagPrefix = "sim_days"
                        )
                        SimulatorStepperRow(
                            label = "Daily study budget",
                            valueText = "${dailyStudyMinutes}m",
                            onDecrement = { dailyStudyMinutes = (dailyStudyMinutes - 15).coerceAtLeast(15) },
                            onIncrement = { dailyStudyMinutes = (dailyStudyMinutes + 15).coerceAtMost(360) },
                            tagPrefix = "sim_daily_mins"
                        )
                        SimulatorStepperRow(
                            label = "Missed sessions test",
                            valueText = "$missedSessions",
                            onDecrement = { missedSessions = (missedSessions - 1).coerceAtLeast(0) },
                            onIncrement = { missedSessions = (missedSessions + 1).coerceAtMost(10) },
                            tagPrefix = "sim_missed"
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("Wake-up shift", style = MaterialTheme.typography.labelMedium, color = AetherTextSecondary)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(-90 to "90m earlier", -60 to "60m earlier", 0 to "Unchanged", 60 to "60m later").forEach { (shift, lbl) ->
                                FilterChip(
                                    selected = wakeShiftMinutes == shift,
                                    onClick = { wakeShiftMinutes = shift },
                                    label = { Text(lbl) },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("sim_wake_$shift")
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text("Revision strategy", style = MaterialTheme.typography.labelMedium, color = AetherTextSecondary)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            RevisionStrategy.entries.forEach { st ->
                                FilterChip(
                                    selected = strategy == st,
                                    onClick = { strategy = st },
                                    label = { Text(st.label) },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("sim_strategy_${st.name.lowercase()}")
                                )
                            }
                        }
                    }
                }

                item(key = "sim_scenarios_header") {
                    Text(
                        text = "Alternative Scenarios",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = AetherTextPrimary
                    )
                }

                items(report.scenarios, key = { it.id }) { scenario ->
                    ScenarioCard(
                        scenario = scenario,
                        isBestMargin = scenario.id == report.bestFitScenarioId
                    )
                }

                item(key = "sim_transparency") {
                    AetherSurfaceCard(contentPadding = 14.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = AetherWarning, modifier = Modifier.size(18.dp))
                            Text(
                                text = "Assumptions & Uncertainties",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = AetherTextPrimary
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text("Assumptions", style = MaterialTheme.typography.labelMedium, color = AetherAccentBright)
                        report.assumptions.forEach { line ->
                            Text("• $line", style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text("Uncertainties", style = MaterialTheme.typography.labelMedium, color = AetherWarning)
                        report.uncertainties.forEach { line ->
                            Text("• $line", style = MaterialTheme.typography.bodySmall, color = AetherTextMuted)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SimulatorStepperRow(
    label: String,
    valueText: String,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    tagPrefix: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary, modifier = Modifier.weight(1f))
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onDecrement, modifier = Modifier.testTag("${tagPrefix}_dec")) {
                Icon(Icons.Outlined.Remove, contentDescription = "Decrease $label", tint = AetherTextPrimary)
            }
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                color = AetherAccentBright,
                modifier = Modifier.width(56.dp)
            )
            IconButton(onClick = onIncrement, modifier = Modifier.testTag("${tagPrefix}_inc")) {
                Icon(Icons.Outlined.Add, contentDescription = "Increase $label", tint = AetherTextPrimary)
            }
        }
    }
}

@Composable
private fun ScenarioCard(
    scenario: SimulatedScenario,
    isBestMargin: Boolean
) {
    val accent = when (scenario.feasibility) {
        ScenarioFeasibility.COMFORTABLE -> AetherSuccess
        ScenarioFeasibility.TIGHT -> AetherWarning
        ScenarioFeasibility.AT_RISK -> AetherError
    }
    AetherSurfaceCard(highlighted = isBestMargin, contentPadding = 14.dp) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (isBestMargin) "${scenario.title} (Largest Margin)" else scenario.title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = AetherTextPrimary
                )
                Text(scenario.subtitle, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
            }
            ToolTag(text = scenario.feasibility.label.uppercase(), accent = accent)
        }
        Spacer(modifier = Modifier.height(8.dp))
        val marginText = if (scenario.spareMinutes >= 0) "+${scenario.spareMinutes}m buffer" else "${scenario.spareMinutes}m shortfall"
        Text(
            text = "Available: ${scenario.totalAvailableMinutes}m · Required: ${scenario.requiredMinutes}m · $marginText · Est. ${scenario.estimatedCompletionDays}d",
            style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
            color = AetherAccent
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(scenario.tradeoffNote, style = MaterialTheme.typography.bodySmall, color = AetherTextSecondary)
    }
}
