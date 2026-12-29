package org.localsend.localsend_app

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log

class QuickTileService : TileService() {
    companion object {
        fun refresh(ctx: Context) {
            requestListeningState(ctx, ComponentName(ctx, QuickTileService::class.java))
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (ReceiverRuntime.retained && ReceiverRuntime.ready) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = getString(R.string.receiving_tile)
            updateTile()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        unlockAndRun {
            try {
                if (ReceiverRuntime.retained) ReceivingService.disable(this)
                else ReceivingService.enable(this, false)
            } catch (e: Exception) {
                Log.w("LocalSend", "Open the app to check receiving permissions", e)
                val intent = MainActivity.createDefaultIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (Build.VERSION.SDK_INT >= 34) {
                    startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
                } else startActivityAndCollapse(intent)
            }
        }
    }
}
