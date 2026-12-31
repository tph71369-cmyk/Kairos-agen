package com.kairos.agent.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.kairos.agent.brain.ProviderChain
import com.kairos.agent.core.KairosSettings
import com.kairos.agent.intelligence.BridgeTargetLanguage
import com.kairos.agent.intelligence.BridgeTone
import com.kairos.agent.intelligence.BridgeTransformResult
import com.kairos.agent.intelligence.ConversationBridgeEngine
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
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConversationBridgeScreen(
    settings: KairosSettings,
    providerChain: ProviderChain?,
    assistantName: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var inputText by remember { mutableStateOf("") }
    var targetLanguage by remember { mutableStateOf(BridgeTargetLanguage.ENGLISH) }
    var tone by remember { mutableStateOf(BridgeTone.POLITE) }
    var running by remember { mutableStateOf(false) }
    var liveResult by remember { mutableStateOf<BridgeTransformResult?>(null) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    val analysis = remember(inputText, targetLanguage, tone) {
        ConversationBridgeEngine.analyzeOffline(inputText, targetLanguage, tone)
    }

    fun copyText(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        statusBanner = "Copied $label."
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
                IconButton(onClick = onBack, modifier = Modifier.testTag("bridge_back_btn")) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back", tint = AetherTextPrimary)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Conversation Bridge",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = AetherTextPrimary
                    )
                    Text(
                        text = "English · Malayalam · Manglish tone & drafting · $assistantName",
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
                if (!statusBanner.isNullOrBlank()) {
                    item(key = "bridge_banner") {
                        AetherSurfaceCard(highlighted = true, contentPadding = 12.dp) {
                            Text(statusBanner.orEmpty(), style = MaterialTheme.typography.bodySmall, color = AetherAccentBright)
                        }
                    }
                }

                item(key = "bridge_input") {
                    AetherSurfaceCard(contentPadding = 14.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Outlined.Translate, contentDescription = null, tint = AetherAccentBright, modifier = Modifier.size(18.dp))
                            Text("Compose or Paste Message", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = AetherTextPrimary)
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = inputText,
                            onValueChange = {
                                inputText = it
                                liveResult = null
                            },
                            placeholder = { Text("Type in English, മലയാളം, or Manglish…") },
                            minLines = 3,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth().testTag("bridge_input_field")
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ToolTag(text = "DETECTED: ${analysis.detectedLanguage.label.uppercase()}", accent = AetherAccent)
                            ToolTag(text = analysis.intentCue.label.uppercase(), accent = AetherSuccess)
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Text("Target Language", style = MaterialTheme.typography.labelMedium, color = AetherTextSecondary)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            BridgeTargetLanguage.entries.forEach { lang ->
                                FilterChip(
                                    selected = targetLanguage == lang,
                                    onClick = { targetLanguage = lang },
                                    label = { Text(lang.label.substringBefore(" (")) },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("bridge_target_${lang.name.lowercase()}")
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text("Tone", style = MaterialTheme.typography.labelMedium, color = AetherTextSecondary)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            BridgeTone.entries.forEach { t ->
                                FilterChip(
                                    selected = tone == t,
                                    onClick = { tone = t },
                                    label = { Text(t.label) },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("bridge_tone_${t.name.lowercase()}")
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = inputText.isNotBlank() && !running && !settings.localOnlyMode,
                                onClick = {
                                    running = true
                                    liveResult = null
                                    scope.launch {
                                        val res = ConversationBridgeEngine.transformWithLlm(
                                            input = inputText,
                                            targetLanguage = targetLanguage,
                                            tone = tone,
                                            settings = settings,
                                            providerChain = providerChain
                                        )
                                        liveResult = res
                                        running = false
                                    }
                                },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("bridge_translate_btn")
                            ) {
                                if (running) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(if (settings.localOnlyMode) "AI Blocked (Local-Only)" else "Rewrite / Translate")
                            }
                            OutlinedButton(
                                enabled = inputText.isNotBlank(),
                                onClick = { copyText("draft", liveResult?.outputText?.takeIf { it.isNotBlank() } ?: analysis.draftOutline) },
                                modifier = Modifier.heightIn(min = 48.dp).testTag("bridge_copy_btn")
                            ) {
                                Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Copy")
                            }
                        }
                    }
                }

                item(key = "bridge_offline_draft") {
                    AetherSurfaceCard(highlighted = liveResult == null, contentPadding = 14.dp) {
                        ToolTag(text = "OFFLINE TONE FRAME", accent = AetherAccentBright)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(analysis.draftOutline, style = MaterialTheme.typography.bodyMedium, color = AetherTextPrimary)
                        analysis.requiresLiveLlmNote?.let { note ->
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(note, style = MaterialTheme.typography.labelSmall, color = AetherWarning)
                        }
                    }
                }

                liveResult?.let { res ->
                    item(key = "bridge_live_result") {
                        AetherSurfaceCard(highlighted = res.ok, contentPadding = 14.dp) {
                            ToolTag(
                                text = if (res.ok) "LIVE · ${res.providerLabel.uppercase()}" else "UNAVAILABLE",
                                accent = if (res.ok) AetherSuccess else AetherError
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = if (res.ok) res.outputText else res.errorReason.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (res.ok) AetherTextPrimary else AetherError
                            )
                        }
                    }
                }

                item(key = "bridge_phrases_header") {
                    Text(
                        text = "Quick Phrasebook (Offline)",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = AetherTextPrimary
                    )
                }

                items(ConversationBridgeEngine.QUICK_PHRASES, key = { it.category }) { phrase ->
                    AetherSurfaceCard(contentPadding = 12.dp, onClick = {
                        inputText = when (targetLanguage) {
                            BridgeTargetLanguage.ENGLISH -> phrase.english
                            BridgeTargetLanguage.MALAYALAM -> phrase.malayalam
                            BridgeTargetLanguage.MANGLISH -> phrase.manglish
                        }
                        statusBanner = "Loaded ${phrase.category} phrase."
                    }) {
                        ToolTag(text = phrase.category.uppercase(), accent = AetherAccent)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(phrase.english, style = MaterialTheme.typography.bodySmall, color = AetherTextPrimary)
                        Text(phrase.malayalam, style = MaterialTheme.typography.bodySmall, color = AetherAccentBright)
                        Text(phrase.manglish, style = MaterialTheme.typography.labelSmall, color = AetherTextMuted)
                    }
                }
            }
        }
    }
}
