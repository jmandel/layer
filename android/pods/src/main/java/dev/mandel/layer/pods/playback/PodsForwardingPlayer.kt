package dev.mandel.layer.pods.playback

import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import dev.mandel.adcut.media3.AdSkipController

/**
 * Projecting [ForwardingPlayer] wrapped by `PodsPlaybackService`'s `MediaLibrarySession`.
 *
 * Delegates timeline & position projection to shared [AdSkipController] (using [UnsplicingTimeline]
 * & [EditMap]) so Compose UI, Nightstand, and Android Auto all see exact programme-time duration
 * and position, `-10 s` triple-tap across a cut boundary lands cleanly in programme audio, and
 * `STATE_BUFFERING` is reported while an initial pre-roll probe is running.
 */
@UnstableApi
class PodsForwardingPlayer(
    player: Player,
    private val adSkipController: AdSkipController? = null,
    private val onExternalMediaItemSelected: ((mediaId: String, startPositionMs: Long) -> Boolean)? = null,
) : ForwardingPlayer(player) {

    @Volatile
    var adCutPlan: AdCutPlan = AdCutPlan.EMPTY

    @Volatile
    var probingPreRoll: Boolean = false

    @Volatile
    var fallbackDurationMs: Long = C.TIME_UNSET

    override fun setMediaItems(
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ) {
        val target = mediaItems.getOrNull(startIndex.coerceAtLeast(0))
        if (target != null && onExternalMediaItemSelected != null) {
            if (onExternalMediaItemSelected.invoke(target.mediaId, startPositionMs)) {
                return
            }
        }
        super.setMediaItems(mediaItems, startIndex, startPositionMs)
    }

    override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) {
        val target = mediaItems.firstOrNull()
        if (target != null && onExternalMediaItemSelected != null) {
            val pos = if (resetPosition) 0L else C.TIME_UNSET
            if (onExternalMediaItemSelected.invoke(target.mediaId, pos)) {
                return
            }
        }
        super.setMediaItems(mediaItems, resetPosition)
    }

    override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
        if (onExternalMediaItemSelected != null && onExternalMediaItemSelected.invoke(mediaItem.mediaId, startPositionMs)) {
            return
        }
        super.setMediaItem(mediaItem, startPositionMs)
    }

    override fun getPlaybackState(): Int {
        if (probingPreRoll) return Player.STATE_BUFFERING
        return super.getPlaybackState()
    }

    override fun getCurrentTimeline(): Timeline {
        val raw = super.getCurrentTimeline()
        return adSkipController?.projectTimeline(raw) ?: raw
    }

    override fun getDuration(): Long {
        val raw = super.getDuration()
        val ctrl = adSkipController
        if (ctrl != null && raw != C.TIME_UNSET && raw > 0L) {
            return ctrl.projectDurationMs(raw)
        }
        val plan = adCutPlan
        if (plan.programmeDurationMs > 0L) return plan.programmeDurationMs
        if (raw != C.TIME_UNSET && raw > 0L) {
            return (raw - plan.totalCutMs).coerceAtLeast(0L)
        }
        return fallbackDurationMs
    }

    override fun getCurrentPosition(): Long {
        val raw = super.getCurrentPosition()
        val ctrl = adSkipController
        if (ctrl != null && !ctrl.editMap.isEmpty) {
            return ctrl.projectPositionMs(raw)
        }
        return adCutPlan.rawToProgrammeMs(raw)
    }

    override fun getContentPosition(): Long {
        val raw = super.getContentPosition()
        val ctrl = adSkipController
        if (ctrl != null && !ctrl.editMap.isEmpty) {
            return ctrl.projectPositionMs(raw)
        }
        return adCutPlan.rawToProgrammeMs(raw)
    }

    override fun seekTo(positionMs: Long) {
        adSkipController?.clearPendingResume()
        val rawTarget = projectSeekToRaw(positionMs.coerceAtLeast(0L))
        super.seekTo(rawTarget)
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        adSkipController?.clearPendingResume()
        val rawTarget = projectSeekToRaw(positionMs.coerceAtLeast(0L))
        super.seekTo(mediaItemIndex, rawTarget)
    }

    override fun seekForward() {
        seekTo(currentPosition + 30_000L)
    }

    override fun seekBack() {
        seekTo((currentPosition - 10_000L).coerceAtLeast(0L))
    }

    /** Seeks raw player directly (used only by explicit "Undo ad skip"). */
    fun seekToRaw(rawPositionMs: Long) {
        super.seekTo(rawPositionMs.coerceAtLeast(0L))
    }

    private fun projectSeekToRaw(programmePosMs: Long): Long {
        val ctrl = adSkipController
        if (ctrl != null && !ctrl.editMap.isEmpty) {
            return ctrl.unprojectSeekMs(programmePosMs)
        }
        return adCutPlan.programmeToRawMs(programmePosMs)
    }
}
