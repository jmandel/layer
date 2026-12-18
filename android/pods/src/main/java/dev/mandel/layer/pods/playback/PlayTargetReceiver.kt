package dev.mandel.layer.pods.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.model.PlayTarget

/**
 * Headless receiver for Home-Screen Widgets (`RemoteViews` PendingIntents):
 * executes Pause / Toggle / Skip synchronously on the main thread when the process/service
 * is alive (zero Intent round-trip latency), and starts [PodsPlaybackService] in foreground
 * when launching cold playback from a widget tile.
 */
class PlayTargetReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val app = context.applicationContext as? PodsApp

        if (app != null) {
            val ctrl = app.controllerImpl
            when (action) {
                PlayTarget.ACTION_TOGGLE_PLAY -> {
                    if (PodsPlaybackService.instance != null || ctrl.playbackCoordinator.shouldToggleToPause()) {
                        ctrl.togglePlayPause()
                        return
                    }
                    ctrl.play(PlayTarget.Resume, preferForegroundService = true)
                    return
                }
                PlayTarget.ACTION_SKIP_FORWARD -> {
                    if (PodsPlaybackService.instance != null) {
                        ctrl.skipForward(30_000L)
                        return
                    }
                }
                PlayTarget.ACTION_SKIP_BACKWARD -> {
                    if (PodsPlaybackService.instance != null) {
                        ctrl.skipBackward(10_000L)
                        return
                    }
                }
                PlayTarget.ACTION_PLAY_TARGET -> {
                    val target = PlayTarget.decode(intent.getStringExtra(PlayTarget.EXTRA_TARGET))
                    if (target != null) {
                        ctrl.play(target, preferForegroundService = true)
                        return
                    }
                }
            }
        }

        val svcIntent = Intent(context, PodsPlaybackService::class.java).apply {
            this.action = action
            intent.getStringExtra(PlayTarget.EXTRA_TARGET)?.let { putExtra(PlayTarget.EXTRA_TARGET, it) }
            putExtra(PodsPlaybackService.EXTRA_STARTED_FOREGROUND, true)
        }
        ContextCompat.startForegroundService(context, svcIntent)
    }
}
