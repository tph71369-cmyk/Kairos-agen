package com.kairos.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.LocalFireDepartment
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kairos.agent.brain.ChatTurnMessage
import com.kairos.agent.brain.ProviderChain
import com.kairos.agent.brain.TextChatOutcome
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.skills.AmbientAudioEngine
import com.kairos.agent.skills.AmbientTrack
import com.kairos.agent.skills.StudyCoachMonitor
import com.kairos.agent.skills.StudyWellnessEngine
import com.kairos.agent.tasks.FlashcardRepository
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateLimitedCoral
import com.kairos.agent.ui.theme.StateListeningGreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudyWellnessCard(onFeedback: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val wStats by StudyWellnessEngine.stats.collectAsStateWithLifecycle()
    val wCfg by StudyWellnessEngine.config.collectAsStateWithLifecycle()
    var scorecard by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { StudyWellnessEngine.load(context) }
    }

    HudCard(borderColor = StateActingAmber.copy(alpha = 0.35f)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.LocalFireDepartment, contentDescription = null, tint = StateActingAmber, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Streak, XP & Wellness Coach", style = MaterialTheme.typography.titleSmall)
            }
            ToolTag(text = "LVL ${wStats.level}", accent = StateActingAmber)
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            WellnessMiniStat("Streak", "${wStats.currentStreakDays}d")
            WellnessMiniStat("Best", "${wStats.bestStreakDays}d")
            WellnessMiniStat("XP", "${wStats.totalXp}")
            WellnessMiniStat("20-20-20", "${wStats.eyeCareNudgeCount}")
        }
        Spacer(modifier = Modifier.height(6.dp))
        LinearProgressIndicator(
            progress = { (wStats.xpIntoLevel / 100f).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
            color = StateActingAmber
        )
        Spacer(modifier = Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(
                onClick = {
                    scope.launch {
                        val line = withContext(Dispatchers.IO) { StudyWellnessEngine.buildEndOfDaySummary(context) }
                        scorecard = line
                        StudyCoachMonitor.speakText(context, line)
                    }
                },
                modifier = Modifier.heightIn(min = 48.dp).testTag("wellness_scorecard_btn")
            ) {
                Icon(Icons.Outlined.VolumeUp, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Daily Scorecard")
            }
        }
        if (scorecard.isNotBlank() || wStats.lastWellnessNote.isNotBlank()) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = scorecard.ifBlank { wStats.lastWellnessNote },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Smart presence auto-pause (${wCfg.presenceTimeoutSec}s)", style = MaterialTheme.typography.bodySmall)
            Switch(
                checked = wCfg.smartAutoPauseEnabled,
                onCheckedChange = { StudyWellnessEngine.saveConfig(context, wCfg.copy(smartAutoPauseEnabled = it)) }
            )
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("20-20-20 eye-strain reminders", style = MaterialTheme.typography.bodySmall)
            Switch(
                checked = wCfg.eyeCare2020Enabled,
                onCheckedChange = { StudyWellnessEngine.saveConfig(context, wCfg.copy(eyeCare2020Enabled = it)) }
            )
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Viewing distance / posture nudge", style = MaterialTheme.typography.bodySmall)
            Switch(
                checked = wCfg.postureDistanceNudgeEnabled,
                onCheckedChange = { StudyWellnessEngine.saveConfig(context, wCfg.copy(postureDistanceNudgeEnabled = it)) }
            )
        }
    }
}

@Composable
private fun WellnessMiniStat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudyAmbientAudioCard() {
    val audioState by AmbientAudioEngine.state.collectAsStateWithLifecycle()

    HudCard(borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.GraphicEq, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Offline Focus Audio Mixer", style = MaterialTheme.typography.titleSmall)
            }
            ToolTag(
                text = if (audioState.isPlaying) "PLAYING" else "OFF",
                accent = if (audioState.isPlaying) StateListeningGreen else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "100% offline procedural soundscapes — zero ads, zero internet, tiny RAM footprint.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            AmbientTrack.entries.forEach { track ->
                FilterChip(
                    selected = audioState.track == track,
                    onClick = { AmbientAudioEngine.selectTrack(track) },
                    label = { Text(track.label) },
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(audioState.track.description, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(modifier = Modifier.height(8.dp))
        Text("Volume: ${(audioState.volume * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
        Slider(
            value = audioState.volume,
            onValueChange = { AmbientAudioEngine.setVolume(it) },
            valueRange = 0.05f..1f
        )
        Button(
            onClick = { AmbientAudioEngine.toggle(audioState.track) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("ambient_audio_toggle")
        ) {
            Icon(
                if (audioState.isPlaying) Icons.Outlined.Stop else Icons.Outlined.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(if (audioState.isPlaying) "Stop ${audioState.track.label}" else "Play ${audioState.track.label}")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun StudyFlashcardsAndQuizCard(
    activeTaskTitle: String,
    providerChain: ProviderChain?,
    settings: KairosSettings?,
    onFeedback: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repo = remember(context) { FlashcardRepository.getInstance(context) }
    val cards by repo.cards.collectAsStateWithLifecycle()

    var frontDraft by remember { mutableStateOf("") }
    var backDraft by remember { mutableStateOf("") }
    var quizTopic by remember { mutableStateOf(activeTaskTitle) }
    var showAnswer by remember { mutableStateOf(false) }
    var generating by remember { mutableStateOf(false) }

    val dueList = remember(cards) { repo.dueCards() }
    val currentCard = dueList.firstOrNull()

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        HudCard(borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Spaced-Repetition Review", style = MaterialTheme.typography.titleSmall)
                ToolTag(text = "${dueList.size} DUE / ${cards.size}", accent = if (dueList.isNotEmpty()) StateActingAmber else StateListeningGreen)
            }
            Spacer(modifier = Modifier.height(8.dp))
            if (currentCard == null) {
                Text(
                    text = if (cards.isEmpty()) "No flashcards yet. Add one below or tap AI Quiz Me!"
                    else "All caught up! Next review scheduled automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(currentCard.deck, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        Text(currentCard.front, style = MaterialTheme.typography.titleMedium)
                        if (showAnswer) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Text(currentCard.back, style = MaterialTheme.typography.bodyMedium, color = StateListeningGreen)
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                if (!showAnswer) {
                    Button(
                        onClick = { showAnswer = true },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("flashcard_reveal")
                    ) { Text("Reveal Answer") }
                } else {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                repo.reviewCard(currentCard.id, 0)
                                showAnswer = false
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                        ) { Text("Again", color = StateLimitedCoral) }
                        Button(
                            onClick = {
                                repo.reviewCard(currentCard.id, 1)
                                showAnswer = false
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                        ) { Text("Good") }
                        OutlinedButton(
                            onClick = {
                                repo.reviewCard(currentCard.id, 2)
                                showAnswer = false
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                        ) { Text("Easy", color = StateListeningGreen) }
                    }
                }
            }
        }

        HudCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.AutoAwesome, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("AI Mini-Quiz / Flashcard Generator", style = MaterialTheme.typography.titleSmall)
            }
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = quizTopic,
                onValueChange = { quizTopic = it },
                label = { Text("Topic (e.g. Calculus derivatives, Photosynthesis)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                enabled = quizTopic.isNotBlank() && !generating,
                onClick = {
                    val topic = quizTopic.trim()
                    generating = true
                    scope.launch {
                        val addedCount = withContext(Dispatchers.IO) {
                            if (providerChain != null && settings != null) {
                                val out = runCatching {
                                    providerChain.chatCompletion(
                                        messages = listOf(
                                            ChatTurnMessage(
                                                "system",
                                                "Generate 3 concise flashcards as raw JSON array ONLY: [{\"front\":\"question\",\"back\":\"short answer\"}]. No markdown."
                                            ),
                                            ChatTurnMessage("user", "Topic: $topic")
                                        ),
                                        jsonMode = true,
                                        settings = settings
                                    )
                                }.getOrNull()
                                if (out is TextChatOutcome.Reply) {
                                    repo.importFromAiJson(out.content, deck = topic.take(28))
                                } else 0
                            } else 0
                        }
                        generating = false
                        if (addedCount > 0) {
                            onFeedback("Generated $addedCount AI flashcard(s) for \"$topic\".")
                        } else {
                            repo.addCard("Key concept of $topic?", "Summarize the core rule or formula in one sentence.", topic.take(28))
                            onFeedback("AI model unavailable/unconfigured — added 1 starter card for \"$topic\".")
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("flashcard_ai_generate")
            ) {
                if (generating) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                else Text("Generate 3 AI Flashcards")
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outlineVariant)
            Text("Add Card Manually", style = MaterialTheme.typography.labelMedium)
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(value = frontDraft, onValueChange = { frontDraft = it }, label = { Text("Question / Front") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedTextField(value = backDraft, onValueChange = { backDraft = it }, label = { Text("Answer / Back") }, modifier = Modifier.fillMaxWidth())
            Spacer(modifier = Modifier.height(6.dp))
            OutlinedButton(
                enabled = frontDraft.isNotBlank() && backDraft.isNotBlank(),
                onClick = {
                    repo.addCard(frontDraft, backDraft, quizTopic.ifBlank { "General" })
                    frontDraft = ""
                    backDraft = ""
                    onFeedback("Flashcard added.")
                },
                modifier = Modifier.heightIn(min = 48.dp)
            ) { Text("Save Card") }
            if (cards.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                cards.take(5).forEach { c ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(c.front, style = MaterialTheme.typography.bodySmall, maxLines = 1, modifier = Modifier.weight(1f))
                        IconButton(onClick = { repo.deleteCard(c.id) }) {
                            Icon(Icons.Outlined.DeleteOutline, contentDescription = "Delete card", modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}
