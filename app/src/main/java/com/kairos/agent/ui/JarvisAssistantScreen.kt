package com.kairos.agent.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.AddComment
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kairos.agent.brain.PendingTask
import com.kairos.agent.core.ChatMessage
import com.kairos.agent.core.MessageRole
import com.kairos.agent.core.OrbState
import com.kairos.agent.memory.SkillEntity
import com.kairos.agent.proactive.AutonomyRuleEngine
import com.kairos.agent.skills.StudyIntelligenceEngine
import com.kairos.agent.ui.components.EmblemMode
import com.kairos.agent.ui.components.KairosEmblemAnimated
import com.kairos.agent.ui.components.KairosMark
import com.kairos.agent.ui.components.ToolTag
import com.kairos.agent.ui.theme.AetherAccent
import com.kairos.agent.ui.theme.AetherAccentBright
import com.kairos.agent.ui.theme.AetherAccentDim
import com.kairos.agent.ui.theme.AetherBgPrimary
import com.kairos.agent.ui.theme.AetherBorder
import com.kairos.agent.ui.theme.AetherBorderIce
import com.kairos.agent.ui.theme.AetherError
import com.kairos.agent.ui.theme.AetherErrorBg
import com.kairos.agent.ui.theme.AetherOnAccent
import com.kairos.agent.ui.theme.AetherSuccess
import com.kairos.agent.ui.theme.AetherSurface
import com.kairos.agent.ui.theme.AetherSurfaceElevated
import com.kairos.agent.ui.theme.AetherTextMuted
import com.kairos.agent.ui.theme.AetherTextPrimary
import com.kairos.agent.ui.theme.AetherTextSecondary
import com.kairos.agent.ui.theme.orbAccentColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Dedicated full-screen JARVIS AI Study Companion experience matching the KAIROS AETHER reference:
 * header, hero animated Aether Star with tilted orbital rings, conversational bubbles,
 * quick prompt pills, and bottom floating input capsule.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun JarvisAssistantScreen(
    orbState: OrbState,
    liveCaption: String,
    messages: List<ChatMessage>,
    composerText: String,
    isMicServiceActive: Boolean,
    isPaused: Boolean,
    followUpRemainingSec: Int,
    audioLevelProvider: () -> Float,
    pendingTask: PendingTask? = null,
    activePlannerModel: String = "",
    fallbackBanner: String? = null,
    recordingPrompt: String? = null,
    recordingCountdownSec: Int = 0,
    taughtSkills: List<SkillEntity> = emptyList(),
    localOnlyMode: Boolean = false,
    onToggleLocalOnlyMode: () -> Unit = {},
    onTogglePause: () -> Unit,
    onStop: () -> Unit,
    onComposerChange: (String) -> Unit,
    onSend: (String?) -> Unit,
    onChoiceClick: (String) -> Unit,
    onUndoChanges: () -> Unit,
    onSaveSkill: (String) -> Unit,
    onRunPendingTask: () -> Unit,
    onCancelPendingTask: () -> Unit,
    onRunSkill: (SkillEntity) -> Unit,
    onOpenMemory: () -> Unit,
    onBack: () -> Unit,
    assistantName: String = com.kairos.agent.core.AgentConfig.DEFAULT_ASSISTANT_NAME,
    onNewConversation: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val emblemMode = when (orbState) {
        OrbState.IDLE -> EmblemMode.IDLE
        OrbState.LISTENING -> EmblemMode.LISTENING
        OrbState.THINKING, OrbState.ACTING -> EmblemMode.THINKING
        OrbState.SPEAKING -> EmblemMode.SPEAKING
        OrbState.LIMITED -> EmblemMode.FOCUS
    }
    val accent = orbAccentColor(orbState)
    val micLive = isMicServiceActive && !isPaused

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(AetherBgPrimary)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp)
                .align(Alignment.TopCenter)
        ) {
            // Top bar: Back / Profile on left, JARVIS title centered, Live Waveform toggle on right
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("jarvis_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "Back",
                            tint = AetherTextPrimary
                        )
                    }
                    Surface(
                        onClick = onOpenMemory,
                        shape = CircleShape,
                        color = AetherSurface,
                        border = BorderStroke(1.dp, AetherBorderIce.copy(alpha = 0.7f)),
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("jarvis_memory_button")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Outlined.AccountCircle,
                                contentDescription = "Open Memory & Profile",
                                tint = AetherAccentBright,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = assistantName.uppercase(),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 1.6.sp
                        ),
                        color = AetherTextPrimary
                    )
                    Text(
                        text = if (micLive) {
                            if (followUpRemainingSec > 0) "Listening · ${followUpRemainingSec}s"
                            else "Voice Active · ${orbState.name.lowercase().replaceFirstChar { it.uppercase() }}"
                        } else {
                            "Your AI Study Companion"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (micLive) accent else AetherTextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    IconButton(
                        onClick = onNewConversation,
                        modifier = Modifier.testTag("jarvis_new_chat_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AddComment,
                            contentDescription = "New conversation",
                            tint = AetherTextSecondary
                        )
                    }
                    Surface(
                        onClick = onTogglePause,
                        shape = CircleShape,
                        color = if (micLive) AetherAccent.copy(alpha = 0.18f) else AetherSurface,
                        border = BorderStroke(1.dp, if (micLive) AetherAccent else AetherBorderIce.copy(alpha = 0.6f)),
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("jarvis_voice_toggle")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (micLive) Icons.Outlined.GraphicEq else Icons.Outlined.Mic,
                                contentDescription = if (micLive) "Pause voice assistant" else "Start voice assistant",
                                tint = if (micLive) AetherAccentBright else AetherTextPrimary,
                                modifier = Modifier.size(21.dp)
                            )
                        }
                    }
                }
            }

            // Hero Animated Aether Star with dual tilted orbital rings & wave ribbon
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(190.dp)
                    .clickable(onClick = onTogglePause)
                    .testTag("jarvis_hero_emblem"),
                contentAlignment = Alignment.Center
            ) {
                KairosEmblemAnimated(
                    mode = emblemMode,
                    progress = if (orbState == OrbState.LIMITED) 1f else 0f,
                    showOrbits = true,
                    showWaves = true,
                    audioLevelProvider = audioLevelProvider,
                    accentOverride = accent,
                    modifier = Modifier.size(width = 300.dp, height = 186.dp)
                )
            }

            // Compact live caption line when speaking/listening/fallback active
            if (liveCaption.isNotBlank() || !fallbackBanner.isNullOrBlank() || !recordingPrompt.isNullOrBlank()) {
                val shown = recordingPrompt?.let { "$it (${recordingCountdownSec}s)" }
                    ?: fallbackBanner
                    ?: liveCaption
                AnimatedContent(
                    targetState = shown,
                    transitionSpec = { fadeIn() togetherWith fadeOut() },
                    label = "jarvis_caption",
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 2.dp)
                ) { txt ->
                    Text(
                        text = txt,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (!fallbackBanner.isNullOrBlank()) AetherError else AetherTextSecondary,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            if (activePlannerModel.isNotBlank()) {
                Text(
                    text = activePlannerModel,
                    style = MaterialTheme.typography.labelSmall,
                    color = AetherTextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 4.dp)
                )
            }

            // Conversational messages area
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (messages.isEmpty()) {
                    item(key = "jarvis_welcome") {
                        JarvisBubble(
                            message = ChatMessage(
                                id = "welcome",
                                role = MessageRole.AGENT,
                                text = "Hi, I'm $assistantName. Ask me to explain a concept step by step, give a hint, plan your next study session, or run a focus protocol.",
                                timestampMs = 0L
                            ),
                            onChoiceClick = onChoiceClick,
                            onUndoClick = onUndoChanges,
                            onSaveSkillClick = onSaveSkill
                        )
                    }
                } else {
                    items(messages, key = { it.id }) { msg ->
                        JarvisBubble(
                            message = msg,
                            onChoiceClick = onChoiceClick,
                            onUndoClick = onUndoChanges,
                            onSaveSkillClick = onSaveSkill
                        )
                    }
                }
            }

            // Pending action confirmation card (only when active)
            if (pendingTask != null && pendingTask.isActive()) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = AetherSurface,
                    border = BorderStroke(1.dp, AetherBorderIce),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Confirm Action",
                                style = MaterialTheme.typography.labelSmall,
                                color = AetherAccentBright
                            )
                            Text(
                                text = pendingTask.originalText,
                                style = MaterialTheme.typography.bodySmall,
                                color = AetherTextPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        OutlinedButton(
                            onClick = onCancelPendingTask,
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) { Text("Cancel") }
                        Button(
                            onClick = onRunPendingTask,
                            colors = ButtonDefaults.buttonColors(containerColor = AetherAccent, contentColor = AetherOnAccent),
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) { Text("Run") }
                    }
                }
            }

            // Active emergency stop strip when mic/agent is running
            if (micLive || orbState == OrbState.ACTING || orbState == OrbState.SPEAKING) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    Surface(
                        onClick = onStop,
                        shape = RoundedCornerShape(999.dp),
                        color = AetherErrorBg,
                        border = BorderStroke(1.dp, AetherError.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("jarvis_stop_button")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.Outlined.Stop, contentDescription = "Stop", tint = AetherError, modifier = Modifier.size(16.dp))
                            Text("Stop", style = MaterialTheme.typography.labelMedium, color = AetherError)
                        }
                    }
                }
            }

            // Quick prompt pills matching reference ("Explain this topic", "Plan my study", "Motivate me")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val quickPrompts = remember {
                    listOf(
                        "Give me a hint",
                        "Explain simply",
                        "Plan tomorrow",
                        "Motivate me"
                    )
                }
                quickPrompts.forEach { prompt ->
                    Surface(
                        onClick = { onSend(prompt) },
                        shape = RoundedCornerShape(14.dp),
                        color = AetherSurface,
                        border = BorderStroke(1.dp, AetherBorder),
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = prompt,
                                style = MaterialTheme.typography.labelMedium,
                                color = AetherTextPrimary,
                                maxLines = 1
                            )
                        }
                    }
                }
                Surface(
                    onClick = {
                        val brief = StudyIntelligenceEngine.buildBriefing(context, isMorning = true)
                        onSend("briefing: $brief")
                    },
                    shape = RoundedCornerShape(14.dp),
                    color = AetherSurface,
                    border = BorderStroke(1.dp, AetherBorder),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Briefing", style = MaterialTheme.typography.labelMedium, color = AetherTextSecondary, maxLines = 1)
                    }
                }
                Surface(
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            AutonomyRuleEngine.runProtocol(context, "exam_sprint")
                        }
                    },
                    shape = RoundedCornerShape(14.dp),
                    color = AetherSurface,
                    border = BorderStroke(1.dp, AetherBorder),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Exam Sprint", style = MaterialTheme.typography.labelMedium, color = AetherAccentBright, maxLines = 1)
                    }
                }
                Surface(
                    onClick = onToggleLocalOnlyMode,
                    shape = RoundedCornerShape(14.dp),
                    color = if (localOnlyMode) AetherAccent.copy(alpha = 0.16f) else AetherSurface,
                    border = BorderStroke(1.dp, if (localOnlyMode) AetherAccent else AetherBorder),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (localOnlyMode) "Local Only ON" else "Local Only",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (localOnlyMode) AetherAccentBright else AetherTextSecondary,
                            maxLines = 1
                        )
                    }
                }
                taughtSkills.filter { it.enabled && it.intentKey.isNotBlank() }.take(6).forEach { skill ->
                    AssistChip(
                        onClick = { onRunSkill(skill) },
                        leadingIcon = {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text(skill.intentKey, maxLines = 1) },
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = AetherSurface,
                            labelColor = AetherTextPrimary
                        ),
                        modifier = Modifier.heightIn(min = 48.dp)
                    )
                }
            }

            // Bottom floating rounded input capsule matching the reference
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 14.dp)
                    .heightIn(min = 56.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(
                        Brush.verticalGradient(listOf(AetherSurfaceElevated, AetherSurface))
                    )
                    .border(1.dp, AetherBorderIce.copy(alpha = 0.55f), RoundedCornerShape(999.dp))
                    .padding(start = 18.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                KairosMark(size = 20.dp, arcColor = AetherAccentBright, barColor = AetherAccent)

                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (composerText.isEmpty()) {
                        Text(
                            text = "Ask $assistantName anything...",
                            style = MaterialTheme.typography.bodyMedium,
                            color = AetherTextMuted
                        )
                    }
                    BasicTextField(
                        value = composerText,
                        onValueChange = onComposerChange,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = AetherTextPrimary),
                        singleLine = true,
                        cursorBrush = SolidColor(AetherAccentBright),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { onSend(null) }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("jarvis_composer_input")
                    )
                }

                val hasText = composerText.isNotBlank()
                Surface(
                    onClick = { if (hasText) onSend(null) else onTogglePause() },
                    shape = CircleShape,
                    color = if (hasText) AetherAccent else AetherAccentDim.copy(alpha = 0.3f),
                    modifier = Modifier
                        .size(48.dp)
                        .testTag(if (hasText) "jarvis_send_button" else "jarvis_mic_send_button")
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (hasText) Icons.AutoMirrored.Outlined.Send
                            else if (micLive) Icons.Outlined.MicOff else Icons.Outlined.Mic,
                            contentDescription = if (hasText) "Send message" else "Toggle microphone",
                            tint = if (hasText) AetherOnAccent else AetherTextPrimary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JarvisBubble(
    message: ChatMessage,
    onChoiceClick: (String) -> Unit,
    onUndoClick: () -> Unit,
    onSaveSkillClick: (String) -> Unit
) {
    val isUser = message.role == MessageRole.USER
    val isSystem = message.role == MessageRole.SYSTEM

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Surface(
            shape = RoundedCornerShape(
                topStart = 18.dp,
                topEnd = 18.dp,
                bottomStart = if (isUser) 18.dp else 6.dp,
                bottomEnd = if (isUser) 6.dp else 18.dp
            ),
            color = when {
                isUser -> Color(0xFF1A2A3E)
                isSystem -> AetherErrorBg
                else -> AetherSurface
            },
            border = BorderStroke(
                1.dp,
                when {
                    isUser -> AetherBorderIce
                    isSystem -> AetherError.copy(alpha = 0.4f)
                    else -> AetherBorder
                }
            ),
            modifier = Modifier.fillMaxWidth(if (isUser) 0.80f else 0.90f)
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(
                    text = message.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = AetherTextPrimary
                )
                if (message.choices.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        message.choices.forEachIndexed { idx, choice ->
                            AssistChip(
                                onClick = { onChoiceClick(choice) },
                                label = { Text(choice, maxLines = 2) },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("jarvis_choice_$idx")
                            )
                        }
                    }
                }
                if (message.undoCount > 0 || (message.offerSaveSkill && message.skillGoal.isNotBlank())) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (message.undoCount > 0) {
                            OutlinedButton(onClick = onUndoClick, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text("Undo (${message.undoCount})")
                            }
                        }
                        if (message.offerSaveSkill && message.skillGoal.isNotBlank()) {
                            OutlinedButton(
                                onClick = { onSaveSkillClick(message.skillGoal) },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Text("Save Skill")
                            }
                        }
                    }
                }
                if (message.toolTag != null || message.techniqueTag != null || message.engineTag != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        message.techniqueTag?.let { ToolTag(text = it, accent = AetherSuccess) }
                        message.toolTag?.let { ToolTag(text = it, accent = if (isSystem) AetherError else AetherAccent) }
                        message.engineTag?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.labelSmall,
                                color = AetherTextMuted
                            )
                        }
                    }
                }
            }
        }
    }
}
