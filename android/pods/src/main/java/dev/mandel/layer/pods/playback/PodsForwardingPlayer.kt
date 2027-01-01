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
    private val onExternalMediaItemSelected: ((mediaId: String, startPositionMs: Long, playWhenReady: Boolean) -> Boolean)? = null,
    private val onExternalPlay: (() -> Boolean)? = null,
    private val onExternalPause: (() -> Unit)? = null,
    /** True to ignore `prepare()`: MediaSession calls it before `play()` on an idle player, and controllers may on their own. */
    private val onExternalPrepare: (() -> Boolean)? = null,
    /** Invoked after a seek through MediaSession so the service can clear undo state and refresh UI/persistence. */
    private val onExternalSeek: ((programmePositionMs: Long) -> Unit)? = null,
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
            if (onExternalMediaItemSelected.invoke(target.mediaId, startPositionMs, super.getPlayWhenReady())) {
                return
            }
        }
        super.setMediaItems(mediaItems, startIndex, startPositionMs)
    }

    override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) {
        val target = mediaItems.firstOrNull()
        if (target != null && onExternalMediaItemSelected != null) {
            val pos = if (resetPosition) 0L else C.TIME_UNSET
            if (onExternalMediaItemSelected.invoke(target.mediaId, pos, super.getPlayWhenReady())) {
                return
            }
        }
        super.setMediaItems(mediaItems, resetPosition)
    }

    override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
        if (onExternalMediaItemSelected != null &&
            onExternalMediaItemSelected.invoke(mediaItem.mediaId, startPositionMs, super.getPlayWhenReady())
        ) {
            return
        }
        super.setMediaItem(mediaItem, startPositionMs)
    }

    override fun prepare() {
        if (onExternalPrepare?.invoke() == true) return
        super.prepare()
    }

    override fun play() {
        if (onExternalPlay?.invoke() == true) {
            return
        }
        super.play()
    }

    override fun pause() {
        onExternalPause?.invoke()
        super.setPlayWhenReady(false)
        super.pause()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (!playWhenReady) {
            onExternalPause?.invoke()
        } else if (onExternalPlay?.invoke() == true) {
            return
        }
        super.setPlayWhenReady(playWhenReady)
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
        val clamped = clampProgrammePosition(positionMs)
        val rawTarget = projectSeekToRaw(clamped)
        super.seekTo(rawTarget)
        onExternalSeek?.invoke(clamped)
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        adSkipController?.clearPendingResume()
        val clamped = clampProgrammePosition(positionMs)
        val rawTarget = projectSeekToRaw(clamped)
        super.seekTo(mediaItemIndex, rawTarget)
        onExternalSeek?.invoke(clamped)
    }

    override fun getAvailableCommands(): Player.Commands {
        val base = super.getAvailableCommands()
        if (!base.contains(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) return base
        return base.buildUpon()
            .addAll(
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            )
            .build()
    }

    override fun isCommandAvailable(command: Int): Boolean {
        if (command == Player.COMMAND_SEEK_TO_PREVIOUS ||
            command == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM ||
            command == Player.COMMAND_SEEK_TO_NEXT ||
            command == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
        ) {
            return super.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
        }
        return super.isCommandAvailable(command)
    }

    override fun getSeekForwardIncrement() = 30_000L
    override fun getSeekBackIncrement() = 10_000L

    override fun seekForward() {
        val pos = currentPosition.coerceAtLeast(0L)
        val dur = duration
        val rawNext = pos + 30_000L
        val target = if (dur != C.TIME_UNSET && dur > 2_000L && pos < dur - 2_000L) {
            rawNext.coerceAtMost(dur - 1_000L)
        } else {
            rawNext
        }
        seekTo(target)
    }

    override fun seekBack() {
        seekTo((currentPosition - 10_000L).coerceAtLeast(0L))
    }

    override fun seekToNext() {
        seekForward()
    }

    override fun seekToNextMediaItem() {
        seekForward()
    }

    override fun seekToPrevious() {
        seekBack()
    }

    override fun seekToPreviousMediaItem() {
        seekBack()
    }

    /** Seeks raw player directly (used only by explicit "Undo ad skip"). */
    fun seekToRaw(rawPositionMs: Long) {
        super.seekTo(rawPositionMs.coerceAtLeast(0L))
    }

    private fun clampProgrammePosition(positionMs: Long): Long {
        val nonNeg = positionMs.coerceAtLeast(0L)
        val dur = duration
        return if (dur != C.TIME_UNSET && dur > 0L) nonNeg.coerceAtMost(dur) else nonNeg
    }

    private fun projectSeekToRaw(programmePosMs: Long): Long {
        val ctrl = adSkipController
        if (ctrl != null && !ctrl.editMap.isEmpty) {
            return ctrl.unprojectSeekMs(programmePosMs)
        }
        return adCutPlan.programmeToRawMs(programmePosMs)
    }
}
