package com.motohertz.intercom.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.motohertz.intercom.ui.MainActivity

/**
 * Android Quick Settings Tile for zero-unlock intercom control from the notification shade.
 *
 * - Active room: `STATE_ACTIVE`, label `"MotoHertz"`, subtitle `"Muted • Tap to talk"` or
 *   `"Live • <N> riders"`. Tapping immediately toggles Mute with earcon + haptic feedback.
 * - Idle: `STATE_INACTIVE`, label `"MotoHertz"`, subtitle `"Tap to open"`. Tapping collapses
 *   the shade and opens [MainActivity].
 */
class IntercomTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val state = IntercomService.roomStateFlow.value
        if (state.isSessionActive) {
            IntercomService.requestToggleMute(this)
            syncTile()
        } else {
            openAppAndCollapse()
        }
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val state = IntercomService.roomStateFlow.value
        tile.label = "MotoHertz"

        if (state.isSessionActive) {
            tile.state = Tile.STATE_ACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = if (state.isMuted) {
                    "Muted • Tap to talk"
                } else {
                    val count = state.totalRiderCount.coerceAtLeast(1)
                    if (count == 1) "Live • 1 rider" else "Live • $count riders"
                }
            }
        } else {
            tile.state = Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = "Tap to open"
            }
        }
        runCatching { tile.updateTile() }
    }

    private fun openAppAndCollapse() {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                TILE_LAUNCH_REQUEST_CODE,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            runCatching { startActivityAndCollapse(pi) }
        } else {
            startActivityAndCollapseLegacy(launchIntent)
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun startActivityAndCollapseLegacy(intent: Intent) {
        runCatching { startActivityAndCollapse(intent) }
    }

    companion object {
        private const val TILE_LAUNCH_REQUEST_CODE = 1042

        fun requestTileUpdate(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                requestListeningState(
                    appCtx,
                    ComponentName(appCtx, IntercomTileService::class.java)
                )
            }
        }
    }
}
