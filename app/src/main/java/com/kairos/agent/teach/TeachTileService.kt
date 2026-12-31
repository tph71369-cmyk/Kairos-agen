package com.kairos.agent.teach

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.kairos.agent.KairosApplication

/**
 * Quick Settings tile allowing the user to start or stop Teach Mode from any app.
 */
class TeachTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        val app = application as? KairosApplication ?: return
        val recorder = app.container.teachRecorder
        if (recorder.isRecordingOrPaused) {
            recorder.stopAndBuildDraft()
        } else {
            recorder.startRecording()
        }
        syncTileState()
    }

    private fun syncTileState() {
        val tile = qsTile ?: return
        val active = TeachRecorder.activeRecorder?.isRecordingOrPaused == true
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (active) "Stop Teach" else "Teach Kairos"
        tile.updateTile()
    }
}
