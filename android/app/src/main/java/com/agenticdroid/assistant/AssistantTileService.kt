package com.agenticdroid.assistant

import android.app.PendingIntent
import android.service.quicksettings.TileService
import com.agenticdroid.AssistantActivity

class AssistantTileService : TileService() {
    override fun onClick() {
        super.onClick()
        if (isLocked) return
        val launch = PendingIntent.getActivity(
            this,
            0,
            AssistantActivity.commandIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
        )
        startActivityAndCollapse(launch)
    }
}
