package com.homeinfra.airplay2caster.engine

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.homeinfra.airplay2caster.discovery.ConnectionState
import com.homeinfra.airplay2caster.ui.QuickPickerActivity

/**
 * Quick Settings tile in the notification shade that opens the translucent
 * [QuickPickerActivity] bottom-sheet speaker picker.
 */
class CastQuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, QuickPickerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                100,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val activeCount = CastOrchestrator.states.value.count {
            it.value.first == ConnectionState.PLAYING || it.value.first == ConnectionState.CONNECTING
        }
        tile.state = if (activeCount > 0) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (activeCount > 0) {
                "$activeCount speaker${if (activeCount == 1) "" else "s"} active"
            } else {
                "Tap to pick"
            }
        }
        tile.updateTile()
    }
}
