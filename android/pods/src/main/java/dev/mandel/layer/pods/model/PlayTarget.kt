package dev.mandel.layer.pods.model

import android.content.Context
import android.content.Intent

/**
 * Unified playback target dispatched from UI, Home-Screen Widgets (`PlayTargetReceiver`),
 * and dynamic/pinned launcher shortcuts.
 */
sealed interface PlayTarget {
    data class Latest(val feedId: String) : PlayTarget
    data class NextUnplayed(val feedId: String) : PlayTarget
    data class SpecificEpisode(val feedId: String, val episodeId: String) : PlayTarget
    data class Search(val query: String) : PlayTarget
    data object Resume : PlayTarget
    data object Suggested : PlayTarget

    fun encode(): String = when (this) {
        is Latest -> "latest:$feedId"
        is NextUnplayed -> "next:$feedId"
        is SpecificEpisode -> "ep:$feedId:$episodeId"
        is Search -> "search:$query"
        Resume -> "resume"
        Suggested -> "suggested"
    }

    companion object {
        const val ACTION_PLAY_TARGET = "dev.mandel.layer.pods.ACTION_PLAY_TARGET"
        const val ACTION_TOGGLE_PLAY = "dev.mandel.layer.pods.ACTION_TOGGLE_PLAY"
        const val ACTION_PLAY = "dev.mandel.layer.pods.ACTION_PLAY"
        const val ACTION_PAUSE = "dev.mandel.layer.pods.ACTION_PAUSE"
        const val ACTION_SKIP_FORWARD = "dev.mandel.layer.pods.ACTION_SKIP_FORWARD"
        const val ACTION_SKIP_BACKWARD = "dev.mandel.layer.pods.ACTION_SKIP_BACKWARD"
        const val ACTION_WIDGETS_CHANGED = "dev.mandel.layer.pods.ACTION_WIDGETS_CHANGED"
        const val EXTRA_TARGET = "target"

        fun decode(raw: String?): PlayTarget? {
            if (raw.isNullOrBlank()) return null
            return when {
                raw == "resume" || raw == "queue" -> Resume
                raw == "suggested" -> Suggested
                raw.startsWith("latest:") -> raw.removePrefix("latest:").takeIf { it.isNotEmpty() }?.let(::Latest)
                raw.startsWith("next:") -> raw.removePrefix("next:").takeIf { it.isNotEmpty() }?.let(::NextUnplayed)
                raw.startsWith("search:") -> {
                    val q = raw.removePrefix("search:").trim()
                    if (q.isEmpty()) Resume else Search(q)
                }
                raw.startsWith("ep:") -> {
                    val parts = raw.removePrefix("ep:").split(":", limit = 2)
                    if (parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) {
                        SpecificEpisode(parts[0], parts[1])
                    } else null
                }
                else -> null
            }
        }

        /** Broadcast intent for headless `PlayTargetReceiver` (used by RemoteViews widgets). */
        fun broadcastIntent(context: Context, target: PlayTarget): Intent =
            Intent(ACTION_PLAY_TARGET)
                .setClassName(context, "dev.mandel.layer.pods.playback.PlayTargetReceiver")
                .putExtra(EXTRA_TARGET, target.encode())

        /** Activity intent for pinned/dynamic launcher shortcuts (dispatched to MainActivity). */
        fun activityIntent(context: Context, target: PlayTarget): Intent =
            Intent(ACTION_PLAY_TARGET)
                .setClassName(context, "dev.mandel.layer.pods.ui.MainActivity")
                .putExtra(EXTRA_TARGET, target.encode())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        fun togglePlayBroadcast(context: Context): Intent =
            Intent(ACTION_TOGGLE_PLAY)
                .setClassName(context, "dev.mandel.layer.pods.playback.PlayTargetReceiver")

        fun playBroadcast(context: Context): Intent =
            Intent(ACTION_PLAY)
                .setClassName(context, "dev.mandel.layer.pods.playback.PlayTargetReceiver")

        fun pauseBroadcast(context: Context): Intent =
            Intent(ACTION_PAUSE)
                .setClassName(context, "dev.mandel.layer.pods.playback.PlayTargetReceiver")

        fun skipForwardBroadcast(context: Context): Intent =
            Intent(ACTION_SKIP_FORWARD)
                .setClassName(context, "dev.mandel.layer.pods.playback.PlayTargetReceiver")

        fun skipBackwardBroadcast(context: Context): Intent =
            Intent(ACTION_SKIP_BACKWARD)
                .setClassName(context, "dev.mandel.layer.pods.playback.PlayTargetReceiver")
    }
}
