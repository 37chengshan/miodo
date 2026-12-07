package dev.pocketagent.appui

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.pocketagent.m0c.M0cService

/**
 * Android Quick Settings tile (inspired by Mika's `CapsuleTileService.kt`) that reports unified
 * accessibility capsule availability and opens Miodo into quick voice/task entry.
 */
class CapsuleTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val launch = {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("from_qs_tile", true)
            }
            // API 34 added the public PendingIntent overload; on 33 that overload is hidden, and only the Intent
            // one is callable. Both collapse the panel and launch the same activity.
            if (Build.VERSION.SDK_INT >= 34) {
                val pi = PendingIntent.getActivity(
                    this,
                    REQUEST_CODE,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                runCatching { startActivityAndCollapse(pi) }
            } else {
                runCatching { startActivityAndCollapse(intent) }
            }
        }
        if (isLocked) {
            unlockAndRun { launch() }
        } else {
            launch()
        }
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val enabled = LiveOverlay.enabled(this)
        val serviceBound = M0cService.instance != null
        tile.state = when {
            enabled && serviceBound -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.label = getString(R.string.tile_capsule_label)
        tile.subtitle = getString(
            when {
                !serviceBound -> R.string.tile_capsule_need_a11y
                enabled -> R.string.tile_capsule_on
                else -> R.string.tile_capsule_off
            },
        )
        tile.updateTile()
    }

    private companion object {
        const val REQUEST_CODE = 4201
    }
}
