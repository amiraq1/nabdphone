package com.amnabd.nabdphone

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * One-way Quick Settings Tile that immediately stops any active control session (including on
 * the lock screen without calling unlockAndRun). Never enables or resumes control.
 */
class StopControlTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        TimedControlGate.stopControl(this, "qs_tile")
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val active = Prefs.controlEnabled(this) || TimedControlGate.timer.isActive()
        tile.state = tileStateFor(active)
        tile.label = getString(R.string.tile_stop_control)
        tile.updateTile()
    }

    companion object {
        fun tileStateFor(controlActive: Boolean): Int =
            if (controlActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE

        fun requestTileUpdate(ctx: Context) {
            try {
                requestListeningState(
                    ctx.applicationContext,
                    ComponentName(ctx.applicationContext, StopControlTileService::class.java)
                )
            } catch (_: Exception) {
            }
        }
    }
}
