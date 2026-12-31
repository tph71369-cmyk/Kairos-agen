package com.kairos.agent.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.kairos.agent.core.HudStatus
import com.kairos.agent.ui.theme.StateActingAmber
import com.kairos.agent.ui.theme.StateLimitedCoral
import com.kairos.agent.ui.theme.StateListeningGreen

/**
 * Full-width horizontally scrollable status pills with leading/trailing spacers
 * so "Quota OK" and "Memory On" never clip at viewport edges, plus real dBFS mic meter.
 */
@Composable
fun StatusPillBar(
    status: HudStatus,
    onMicClick: () -> Unit,
    onQuotaClick: () -> Unit,
    onMemoryClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scrollState = rememberScrollState()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(scrollState)
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Spacer(modifier = Modifier.width(12.dp))
        HudStatusPill(
            icon = if (status.isPaused) Icons.Outlined.MicOff else Icons.Outlined.Mic,
            label = if (status.isPaused) {
                "Mic Off"
            } else {
                "${stringResource(R.string.pill_mic)} ${status.micDbFs.toInt()} dBFS"
            },
            accent = if (status.isPaused) StateLimitedCoral else StateListeningGreen,
            onClick = onMicClick
        )
        HudStatusPill(
            icon = Icons.Outlined.GraphicEq,
            label = "${stringResource(R.string.pill_stt)} ${status.sttEngine}",
            accent = MaterialTheme.colorScheme.primary
        )
        HudStatusPill(
            icon = Icons.Outlined.VolumeUp,
            label = "${stringResource(R.string.pill_tts)} ${status.ttsEngine}",
            accent = MaterialTheme.colorScheme.primary
        )
        HudStatusPill(
            icon = if (status.isOnline) Icons.Outlined.Wifi else Icons.Outlined.WifiOff,
            label = stringResource(if (status.isOnline) R.string.pill_net_online else R.string.pill_net_offline),
            accent = if (status.isOnline) StateListeningGreen else StateActingAmber
        )
        HudStatusPill(
            icon = Icons.Outlined.Speed,
            label = when {
                status.quotaLabel.isNotBlank() -> status.quotaLabel
                status.quotaCountdownSec > 0 -> "Retry ${status.quotaCountdownSec}s"
                else -> stringResource(R.string.pill_quota_ok)
            },
            accent = if (status.quotaCountdownSec > 0 || status.quotaLabel.isNotBlank()) StateLimitedCoral else MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = onQuotaClick
        )
        HudStatusPill(
            icon = Icons.Outlined.Memory,
            label = stringResource(if (status.memoryEnabled) R.string.pill_memory_on else R.string.pill_memory_off),
            accent = if (status.memoryEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = onMemoryClick
        )
        Spacer(modifier = Modifier.width(16.dp))
    }
}

@Composable
private fun HudStatusPill(
    icon: ImageVector,
    label: String,
    accent: Color,
    onClick: (() -> Unit)? = null
) {
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .heightIn(min = 32.dp)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            KairosStatusDot(color = accent)
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(13.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false
            )
        }
    }

    if (onClick != null) {
        Surface(
            onClick = onClick,
            shape = RoundedCornerShape(8.dp),
            color = com.kairos.agent.ui.theme.AetherSurfaceElevated,
            border = BorderStroke(1.dp, com.kairos.agent.ui.theme.AetherBorder),
            modifier = Modifier.heightIn(min = 48.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) { content() }
        }
    } else {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = com.kairos.agent.ui.theme.AetherBgSecondary,
            border = BorderStroke(1.dp, com.kairos.agent.ui.theme.AetherBorder)
        ) {
            content()
        }
    }
}
