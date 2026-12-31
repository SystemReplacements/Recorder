package org.sysreplace.recorder

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi

/** "Screen record" in Quick Settings: starts recording (through the app, which asks Android) or stops it. */
@RequiresApi(29)
class ScreenTile : TileService() {
    override fun onStartListening() = update()

    override fun onClick() {
        if (ScreenService.state.value.recording) {
            startService(Intent(this, ScreenService::class.java).setAction(ScreenService.ACTION_STOP))
            return
        }
        val i = Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_SCREEN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }

    private fun update() {
        val t = qsTile ?: return
        val on = ScreenService.state.value.recording
        t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "Screen record"
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = if (on) "Tap to stop" else null
        t.updateTile()
    }
}
