package dev.mandel.layer.feedback

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.mandel.layer.client.feedback.LayerFeedback

/**
 * Quick Settings tile ("Send feedback") opening [FeedbackActivity] directly as an always-available
 * alternative to shaking.
 */
class FeedbackTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        val tile = qsTile ?: return
        tile.state = Tile.STATE_INACTIVE
        tile.label = LABEL
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = SUBTITLE
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { openFeedback() }
        } else {
            openFeedback()
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openFeedback() {
        val config = resources.configuration
        val folded = config.smallestScreenWidthDp < 600
        val dark = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        }.getOrDefault("")
        val intent = LayerFeedback.buildIntent(
            appName = "Layer",
            appPackage = packageName,
            appVersion = version,
            screen = "Quick Settings",
            folded = folded,
            dark = dark,
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this,
                    REQUEST_CODE,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        const val LABEL = "Send feedback"
        const val SUBTITLE = "Layer"
        private const val REQUEST_CODE = 0x4642
    }
}
