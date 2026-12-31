package com.kairos.agent.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.example.R
import com.kairos.agent.core.OrbState
import com.kairos.agent.ui.theme.orbAccentColor

/**
 * Primary interactive Kairos orb driven directly by the Split-Chronos Aperture emblem
 * motion language — consistent with the app icon, monochrome mark, and splash emblem.
 */
@Composable
fun KairosOrb(
    state: OrbState,
    audioLevelProvider: () -> Float,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null
) {
    val cdOrb = stringResource(R.string.cd_orb)
    val stateLabel = stringResource(state.labelRes)
    val interactionSource = remember { MutableInteractionSource() }
    val mode = when (state) {
        OrbState.IDLE -> EmblemMode.IDLE
        OrbState.LISTENING -> EmblemMode.LISTENING
        OrbState.THINKING, OrbState.ACTING -> EmblemMode.THINKING
        OrbState.SPEAKING -> EmblemMode.SPEAKING
        OrbState.LIMITED -> EmblemMode.FOCUS
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .semantics { contentDescription = "$cdOrb: $stateLabel" }
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        role = Role.Button,
                        onClick = onClick
                    )
                } else Modifier
            )
    ) {
        KairosEmblemAnimated(
            mode = mode,
            progress = if (state == OrbState.LIMITED) 1f else 0f,
            audioLevelProvider = audioLevelProvider,
            accentOverride = orbAccentColor(state),
            modifier = Modifier.fillMaxSize()
        )
    }
}
