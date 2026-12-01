package com.dsh.native_.service

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.dsh.native_.MainActivity

/**
 * Android Quick Settings Tile for 1-tap DSH Native launch from anywhere in the OS.
 */
class DshQuickTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = Tile.STATE_ACTIVE
            label = "DSH Native"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val tier = runCatching {
                    (application as com.dsh.native_.DshApplication).elevationManager.detectHighestTier().name
                }.getOrDefault("READY")
                subtitle = tier
            }
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                android.app.PendingIntent.getActivity(
                    this, 0, intent, android.app.PendingIntent.FLAG_IMMUTABLE
                )
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
