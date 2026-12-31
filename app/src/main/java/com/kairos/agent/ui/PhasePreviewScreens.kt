package com.kairos.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.kairos.agent.core.AgentConfig
import com.kairos.agent.ui.components.EmptyStatePanel
import com.kairos.agent.ui.components.HudCard
import com.kairos.agent.ui.components.KeyValueRow
import com.kairos.agent.ui.components.SectionHeader

@Composable
fun AgentViewPlaceholderScreen(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 760.dp)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.nav_agent),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        HudCard {
            EmptyStatePanel(
                icon = Icons.Outlined.MonitorHeart,
                title = "Live Screen Mirror · Phase 4",
                body = "MediaProjection VirtualDisplay (720p, 5 fps ring buffer) with Set-of-Marks overlay and step log connects here in Phases 4–5."
            )
        }
        HudCard {
            SectionHeader(title = "Perception Budgets (AgentConfig.kt)")
            Spacer(modifier = Modifier.height(8.dp))
            KeyValueRow("Target Resolution", "${AgentConfig.LIVE_TARGET_WIDTH_PX}×${AgentConfig.LIVE_TARGET_HEIGHT_PX}")
            KeyValueRow("Frame Rate Target", "${AgentConfig.LIVE_FRAME_TARGET_FPS} fps")
            KeyValueRow("Ring Buffer", "${AgentConfig.LIVE_FRAME_RING_SIZE} frames")
            KeyValueRow("Screen Settled", "${AgentConfig.SCREEN_SETTLED_DEBOUNCE_MS} ms")
            KeyValueRow("RAM Budget", "< ${AgentConfig.APP_RAM_BUDGET_MB} MB")
            KeyValueRow("Max Agent Steps", "${AgentConfig.MAX_AGENT_STEPS} steps / task")
        }
    }
}

@Composable
fun MemoryPlaceholderScreen(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 760.dp)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = stringResource(R.string.nav_memory),
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        HudCard {
            EmptyStatePanel(
                icon = Icons.Outlined.Memory,
                title = "5-Layer Memory · Phase 3",
                body = "Room tables for facts, episodes, skills, FTS4 retrieval, suggestions queue, and nightly consolidation land in Phase 3."
            )
        }
        HudCard {
            SectionHeader(title = "Configured Memory Limits")
            Spacer(modifier = Modifier.height(8.dp))
            KeyValueRow("Working Memory", "Last ${AgentConfig.WORKING_MEMORY_TURNS} turns")
            KeyValueRow("Idle Reset", "${AgentConfig.WORKING_MEMORY_IDLE_MS / 60_000} min")
            KeyValueRow("Injected Facts", "Max ${AgentConfig.MEMORY_MAX_INJECTED_FACTS}")
            KeyValueRow("Injected Episodes", "Max ${AgentConfig.MEMORY_MAX_INJECTED_EPISODES}")
            KeyValueRow("Token Budget", "~${AgentConfig.MEMORY_TOKEN_BUDGET} tokens")
        }
    }
}
