package dev.mandel.layer.pods.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.mandel.layer.pods.model.PlayTarget

/**
 * Headless receiver for Home-Screen Widgets (`RemoteViews` PendingIntents):
 * starts [PodsPlaybackService] directly so tapping a show tile or Now Strip button
 * begins ad-free playback immediately without launching any Activity!
 */
class PlayTargetReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val svcIntent = Intent(context, PodsPlaybackService::class.java).apply {
            this.action = action
            intent.getStringExtra(PlayTarget.EXTRA_TARGET)?.let { putExtra(PlayTarget.EXTRA_TARGET, it) }
            putExtra(PodsPlaybackService.EXTRA_STARTED_FOREGROUND, true)
        }
        ContextCompat.startForegroundService(context, svcIntent)
    }
}
