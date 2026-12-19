package com.autocast.player.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.autocast.player.R
import com.autocast.player.core.AppSettings
import com.autocast.player.core.CarCastController
import com.autocast.player.ui.ClipboardCastActivity

class ClipboardCastTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.label = getString(R.string.tile_clipboard_label)
        when {
            !AppSettings.settings.value.quickTileEnabled -> {
                tile.state = Tile.STATE_UNAVAILABLE
                tile.subtitle = getString(R.string.tile_subtitle_disabled)
            }
            CarCastController.state.value.isCarConnected -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = getString(R.string.tile_subtitle_paste)
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = getString(R.string.tile_subtitle_paste)
            }
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (!AppSettings.settings.value.quickTileEnabled) return

        val intent = Intent(this, ClipboardCastActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                REQUEST_CODE_TILE_CLIPBOARD,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        private const val REQUEST_CODE_TILE_CLIPBOARD = 301
    }
}
