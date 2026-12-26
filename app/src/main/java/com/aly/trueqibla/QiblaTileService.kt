package com.aly.trueqibla

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import java.util.Locale

/**
 * Quick Settings tile for one-swipe access to Sahl Qibla from the notification shade.
 * Displays the last saved Qibla bearing as its subtitle on Android 10+.
 */
class QiblaTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        val snap = QiblaStore.load(this)
        tile.label = getString(R.string.union_short_label)
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = if (snap != null && snap.bearing.isFinite()) {
                val rounded = (Astro.norm360(snap.bearing).toInt()) % 360
                String.format(Locale.US, "%d° %s", rounded, QiblaMapMath.cardinal16(snap.bearing, false))
            } else {
                getString(R.string.app_name)
            }
        }
        tile.state = Tile.STATE_INACTIVE
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val pi = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pi)
        } else {
            startLegacyTileActivity(intent)
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun startLegacyTileActivity(intent: Intent) {
        startActivityAndCollapse(intent)
    }
}
