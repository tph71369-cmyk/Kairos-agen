package com.kairos.agent.skills

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.kairos.agent.ui.LiveAssistantOverlayService

/** Quick Settings tile to Start / Pause / Resume a 25m Focus session directly from HyperOS shade. */
class FocusTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val cur = StudySessionManager.state.value
        if (cur.mode == StudyMode.IDLE) {
            val goalMin = DistractionMonitor.loadConfig(this).sessionGoalMinutes
            StudySessionManager.startFocus(this, minutes = goalMin, activateBlocker = true)
        } else {
            StudySessionManager.togglePauseResume(this)
        }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val cur = StudySessionManager.state.value
        tile.state = if (cur.mode == StudyMode.FOCUS && !cur.isPaused) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = when {
            cur.mode == StudyMode.FOCUS && !cur.isPaused -> "Focus ${cur.formattedRemaining()}"
            cur.mode == StudyMode.FOCUS && cur.isPaused -> "Paused ${cur.formattedRemaining()}"
            else -> "Kairos Focus"
        }
        tile.updateTile()
    }
}

/** Quick Settings tile to toggle Immediate App Blocking on/off. */
class BlockerTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val cur = LockdownPolicyEngine.loadConfig(this)
        val next = !cur.immediateBlockEnabled
        LockdownPolicyEngine.setImmediateBlockEnabled(this, next)
        LiveAssistantOverlayService.postExternalStatus(
            if (next) "Immediate app blocker ON" else "Immediate app blocker OFF"
        )
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val active = LockdownPolicyEngine.loadConfig(this).immediateBlockEnabled ||
            LockdownPolicyEngine.isLockdownActive(this)
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (active) "Blocker ON" else "Blocker OFF"
        tile.updateTile()
    }
}

/** Quick Settings tile to start / stop Camera Hand & Eye Gesture Watcher. */
class GestureTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val running = FrontGestureWatcher.isRunning()
        if (running) {
            CameraGuardForegroundService.stop(this)
        } else {
            CameraGuardForegroundService.start(this, alwaysOn = false)
        }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val running = FrontGestureWatcher.isRunning()
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (running) "Gestures ON" else "Gestures OFF"
        tile.updateTile()
    }
}
