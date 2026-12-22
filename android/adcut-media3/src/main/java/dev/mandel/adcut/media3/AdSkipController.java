package dev.mandel.adcut.media3;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.PlayerMessage;

import dev.mandel.antennapod.adcut.EditMap;

/**
 * Sample-accurate, zero-reload ad skipper attached to an {@link ExoPlayer}.
 * <p>
 * Maintains the live {@link EditMap} for the currently playing episode and schedules a single
 * playback-thread {@link PlayerMessage} at the next active ad boundary (plus a 15 ms pre-trigger
 * fade-out on {@link CrossfadeAudioProcessor}). When an ad span finishes detecting while playback
 * is already inside it, performs an immediate soft-skip. Supports Undo / rewind-into-ad by marking
 * the span bypassed so playback never bounce-skips back over it.
 */
@OptIn(markerClass = UnstableApi.class)
public final class AdSkipController {
    private static final String TAG = "InsertedAudio";
    static final long POST_ROLL_END_TOLERANCE_MS = 500L;
    static final long UNDO_WINDOW_MS = 5_000L;

    public interface BypassCallback {
        void onSpanBypassed(EditMap.Span span);
    }

    public interface SkipListener {
        void onAdSkipped(EditMap.Span span);
    }

    public interface EditMapChangeListener {
        void onEditMapChanged(EditMap editMap);
    }

    /** Minimal playback abstraction so unit tests can drive {@link AdSkipController} deterministically. */
    interface Engine {
        long getCurrentPositionMs();
        long getDurationMs();
        int getPlaybackState();
        @Nullable MediaItem getCurrentMediaItem();
        void seekTo(long origPositionMs);
        @Nullable ScheduledMessage scheduleAt(long origPositionMs, Runnable playbackThreadAction);
        void postToMain(Runnable action);
        long elapsedRealtimeMs();
    }

    interface ScheduledMessage {
        void cancel();
    }

    private final Engine engine;
    @Nullable
    private final CrossfadeAudioProcessor crossfade;
    @Nullable
    private SkipListener skipListener;
    @Nullable
    private EditMapChangeListener editMapChangeListener;

    @Nullable
    private String activeMediaId;
    @Nullable
    private String activeMediaUrl;
    private volatile EditMap editMap = EditMap.EMPTY;
    private volatile boolean durationSettled = true;
    @Nullable
    private BypassCallback bypassCallback;

    @Nullable
    private ScheduledMessage pendingFadeMessage;
    @Nullable
    private ScheduledMessage pendingSkipMessage;
    @Nullable
    private EditMap.Span lastSkippedSpan;
    private long lastSkipWallMs;
    private boolean internalSkipInFlight;
    @Nullable
    private String pendingResumeUrl;
    private long pendingResumeVirtualMs = C.TIME_UNSET;
    private long pendingResumeBaseOrigMs = C.TIME_UNSET;

    public AdSkipController(@NonNull ExoPlayer exoPlayer, @Nullable CrossfadeAudioProcessor crossfade) {
        this(new ExoEngine(exoPlayer), crossfade);
    }

    AdSkipController(@NonNull Engine engine, @Nullable CrossfadeAudioProcessor crossfade) {
        this.engine = engine;
        this.crossfade = crossfade;
    }

    public void setSkipListener(@Nullable SkipListener listener) {
        this.skipListener = listener;
    }

    public void setEditMapChangeListener(@Nullable EditMapChangeListener listener) {
        this.editMapChangeListener = listener;
    }

    @NonNull
    public EditMap getEditMap() {
        return editMap;
    }

    @Nullable
    public String getActiveMediaId() {
        return activeMediaId;
    }

    public boolean isDurationSettled() {
        return durationSettled;
    }

    /** True when this controller is actively bound to a canonical stream for {@code mediaUrl}. */
    public boolean isBoundToUrl(@Nullable String mediaUrl) {
        return mediaUrl != null && mediaUrl.equals(activeMediaUrl);
    }

    /**
     * Records a virtual resume position requested via {@code setMediaItem(item, startPositionMs)}
     * before the stream's {@link EditMap} was known. If a leading pre-roll is discovered during
     * either the initial probe ({@link #bindEpisode}) or shortly thereafter ({@link #updateEditMap}),
     * the player is aligned to the matching programme position. Cleared on any explicit user seek.
     */
    public void setPendingResumePositionMs(@Nullable String mediaUrl, long virtualPositionMs) {
        if (mediaUrl != null && virtualPositionMs > 0 && virtualPositionMs != C.TIME_UNSET) {
            pendingResumeUrl = mediaUrl;
            pendingResumeVirtualMs = virtualPositionMs;
            pendingResumeBaseOrigMs = virtualPositionMs;
        } else {
            clearPendingResume();
        }
    }

    /** Clears any pending resume alignment after an explicit user seek. */
    public void clearPendingResume() {
        pendingResumeUrl = null;
        pendingResumeVirtualMs = C.TIME_UNSET;
        pendingResumeBaseOrigMs = C.TIME_UNSET;
    }

    private void maybeAlignPendingResume(
            @Nullable String mediaUrl,
            @NonNull EditMap prevMap,
            @NonNull EditMap map,
            boolean settled,
            long analyzedThroughMs) {
        if (mediaUrl == null || !mediaUrl.equals(pendingResumeUrl) || pendingResumeVirtualMs <= 0) {
            return;
        }
        long curOrigMs = Math.max(0, engine.getCurrentPositionMs());
        long elapsedProgrammeMs = 0L;
        if (pendingResumeBaseOrigMs >= 0 && curOrigMs >= pendingResumeBaseOrigMs) {
            long prevBaseVirtualMs = prevMap.isEmpty()
                    ? pendingResumeBaseOrigMs
                    : prevMap.origToVirtualMs(pendingResumeBaseOrigMs);
            long curVirtualUnderPrev = prevMap.isEmpty()
                    ? curOrigMs
                    : prevMap.origToVirtualMs(curOrigMs);
            elapsedProgrammeMs = Math.max(0L, curVirtualUnderPrev - prevBaseVirtualMs);
        }
        long desiredVirtualMs = pendingResumeVirtualMs + elapsedProgrammeMs;
        long targetOrigMs = map.isEmpty() ? desiredVirtualMs : map.virtualToOrigMs(desiredVirtualMs);

        if (!map.isEmpty() && Math.abs(targetOrigMs - curOrigMs) > 500) {
            internalSkipInFlight = true;
            Log.i(TAG, "stream: aligning resume position to " + targetOrigMs + " ms (programme)");
            engine.seekTo(targetOrigMs);
            pendingResumeVirtualMs = desiredVirtualMs;
            pendingResumeBaseOrigMs = targetOrigMs;
        } else {
            pendingResumeVirtualMs = desiredVirtualMs;
            pendingResumeBaseOrigMs = curOrigMs;
        }

        boolean analysisPassedTarget =
                (analyzedThroughMs != C.TIME_UNSET && analyzedThroughMs > targetOrigMs)
                        || hasSpanAfterMs(map, targetOrigMs);
        if (settled || analysisPassedTarget) {
            clearPendingResume();
        }
    }

    private static boolean hasSpanAfterMs(@NonNull EditMap map, long targetOrigMs) {
        for (int i = map.allSpans.size() - 1; i >= 0; i--) {
            if (map.allSpans.get(i).startMs() > targetOrigMs) {
                return true;
            }
        }
        return false;
    }

    /** Binds a new episode (or clears state when {@code mediaUrl} is null). Main thread. */
    public void bindEpisode(@Nullable String mediaId, @Nullable String mediaUrl,
                            @NonNull EditMap initialMap, boolean settled,
                            @Nullable BypassCallback callback) {
        bindEpisode(mediaId, mediaUrl, initialMap, settled, C.TIME_UNSET, callback);
    }

    /**
     * Binds a new episode with an optional sequential analysis horizon ({@code analyzedThroughMs},
     * or {@link C#TIME_UNSET} if unknown). Main thread.
     */
    public void bindEpisode(@Nullable String mediaId, @Nullable String mediaUrl,
                            @NonNull EditMap initialMap, boolean settled, long analyzedThroughMs,
                            @Nullable BypassCallback callback) {
        if (mediaUrl != null) {
            MediaItem current = engine.getCurrentMediaItem();
            String currentUrl = current != null && current.localConfiguration != null
                    ? current.localConfiguration.uri.toString() : null;
            if (currentUrl != null && !mediaUrl.equals(currentUrl)) {
                return;
            }
        }
        cancelMessages();
        EditMap prev = editMap;
        activeMediaId = mediaId;
        activeMediaUrl = mediaUrl;
        editMap = initialMap;
        durationSettled = settled;
        bypassCallback = callback;
        lastSkippedSpan = null;
        lastSkipWallMs = 0;
        internalSkipInFlight = false;
        if (mediaUrl == null) {
            clearPendingResume();
        }
        if (crossfade != null) {
            crossfade.cancelFade();
        }
        maybeAlignPendingResume(mediaUrl, EditMap.EMPTY, initialMap, settled, analyzedThroughMs);
        reschedule(true);
        if (!initialMap.equals(prev)) {
            notifyEditMapChanged(initialMap);
        }
    }

    /** Resets all state when switching to an unmanaged / local / cast item. Main thread. */
    public void clear() {
        bindEpisode(null, null, EditMap.EMPTY, true, null);
    }

    /** Updates the live {@link EditMap} for {@code mediaUrl} without reloading the player. Main thread. */
    public void updateEditMap(@Nullable String mediaUrl, @NonNull EditMap nextMap, boolean settled) {
        updateEditMap(mediaUrl, nextMap, settled, C.TIME_UNSET);
    }

    /**
     * Updates the live {@link EditMap} for {@code mediaUrl} with an optional sequential analysis
     * horizon ({@code analyzedThroughMs}, or {@link C#TIME_UNSET} if unknown). Main thread.
     */
    public void updateEditMap(@Nullable String mediaUrl, @NonNull EditMap nextMap, boolean settled,
                              long analyzedThroughMs) {
        if (mediaUrl == null || !mediaUrl.equals(activeMediaUrl)) {
            // Auto-bind if the player is already on this URL
            MediaItem current = engine.getCurrentMediaItem();
            String currentUrl = current != null && current.localConfiguration != null
                    ? current.localConfiguration.uri.toString() : null;
            if (mediaUrl == null || !mediaUrl.equals(currentUrl)) {
                return;
            }
            activeMediaId = current.mediaId;
            activeMediaUrl = mediaUrl;
        }
        EditMap prev = editMap;
        editMap = nextMap;
        durationSettled = settled;
        maybeAlignPendingResume(mediaUrl, prev, nextMap, settled, analyzedThroughMs);
        reschedule(true);
        if (!nextMap.equals(prev)) {
            notifyEditMapChanged(nextMap);
        }
    }

    /** Call when the underlying player finishes seeking, prepares, or transitions items. Main thread. */
    public void onPlayerPositionOrStateChanged() {
        boolean wasInternal = internalSkipInFlight;
        internalSkipInFlight = false;
        MediaItem current = engine.getCurrentMediaItem();
        if (activeMediaUrl != null) {
            String currentUrl = current != null && current.localConfiguration != null
                    ? current.localConfiguration.uri.toString() : null;
            if (currentUrl == null || !activeMediaUrl.equals(currentUrl)) {
                clear();
                return;
            }
            if (current.mediaId != null) {
                activeMediaId = current.mediaId;
            }
        }
        reschedule(!wasInternal);
    }

    /**
     * Undoes the most recent auto-skip if within {@link #UNDO_WINDOW_MS}, marking the span
     * bypassed and seeking back to its start. Returns {@code true} if an undo occurred.
     */
    public boolean undoLastSkip() {
        EditMap.Span span = lastSkippedSpan;
        if (span == null || engine.elapsedRealtimeMs() - lastSkipWallMs > UNDO_WINDOW_MS) {
            return false;
        }
        lastSkippedSpan = null;
        lastSkipWallMs = 0;
        clearPendingResume();
        bypassSpan(span);
        if (crossfade != null) {
            crossfade.cancelFade();
        }
        Log.i(TAG, "stream: undo skip, rewinding to " + span.startMs() + " ms (" + span + ")");
        engine.seekTo(span.startMs());
        return true;
    }

    /** Marks {@code span} bypassed so future playback and reschedules will not skip it. */
    public void bypassSpan(@NonNull EditMap.Span span) {
        EditMap prev = editMap;
        EditMap next = editMap.withBypassed(span);
        editMap = next;
        if (bypassCallback != null) {
            bypassCallback.onSpanBypassed(span);
        }
        reschedule(false);
        if (!next.equals(prev)) {
            notifyEditMapChanged(next);
        }
    }

    private void notifyEditMapChanged(EditMap map) {
        EditMapChangeListener l = editMapChangeListener;
        if (l != null) {
            l.onEditMapChanged(map);
        }
    }

    /** Projects an original timeline into a virtual ad-free timeline when active. */
    @NonNull
    public Timeline projectTimeline(@NonNull Timeline original) {
        EditMap map = editMap;
        if (map.isEmpty() || original.isEmpty()) {
            return original;
        }
        return new UnsplicingTimeline(original, map, activeMediaId);
    }

    /** Projects a {@link Player.PositionInfo} to virtual programme coordinates. */
    @NonNull
    public Player.PositionInfo projectPositionInfo(@NonNull Player.PositionInfo info) {
        EditMap map = editMap;
        if (map.isEmpty() || !matchesMediaItem(info.mediaItem)) {
            return info;
        }
        long vPos = info.positionMs == C.TIME_UNSET ? C.TIME_UNSET : map.origToVirtualMs(info.positionMs);
        long vContent = info.contentPositionMs == C.TIME_UNSET
                ? C.TIME_UNSET : map.origToVirtualMs(info.contentPositionMs);
        return new Player.PositionInfo(
                info.windowUid, info.mediaItemIndex, info.mediaItem,
                info.periodUid, info.periodIndex,
                vPos, vContent, info.adGroupIndex, info.adIndexInAdGroup);
    }

    public long projectDurationMs(long origDurationMs) {
        if (origDurationMs == C.TIME_UNSET || origDurationMs <= 0) {
            return origDurationMs;
        }
        return editMap.virtualDurationMs(origDurationMs);
    }

    public long projectPositionMs(long origPositionMs) {
        if (origPositionMs == C.TIME_UNSET || origPositionMs <= 0) {
            return origPositionMs;
        }
        return editMap.origToVirtualMs(origPositionMs);
    }

    public long unprojectSeekMs(long virtualPositionMs) {
        if (virtualPositionMs == C.TIME_UNSET || virtualPositionMs < 0) {
            return virtualPositionMs;
        }
        return editMap.virtualToOrigMs(virtualPositionMs);
    }

    private boolean matchesMediaItem(@Nullable MediaItem item) {
        return activeMediaId == null || (item != null && activeMediaId.equals(item.mediaId));
    }

    private void reschedule(boolean allowImmediateSoftSkip) {
        cancelMessages();
        EditMap map = editMap;
        if (map.isEmpty()) {
            return;
        }
        int state = engine.getPlaybackState();
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
            return;
        }
        long origPosMs = Math.max(0, engine.getCurrentPositionMs());
        long origPosUs = origPosMs * 1000L;

        // If playback is currently inside an active ad span (e.g. late detection or pre-roll),
        // soft-skip immediately without stalling.
        EditMap.Span inside = map.spanContainingUs(origPosUs);
        if (inside != null && allowImmediateSoftSkip) {
            if (crossfade != null) {
                crossfade.armFadeIn();
            }
            performSkip(inside);
            return;
        }

        long searchFromUs = inside != null ? inside.endUs : origPosUs;
        EditMap.Span next = map.nextActiveSpanAfterUs(searchFromUs);
        if (next == null) {
            return;
        }
        long fadeAtMs = Math.max(origPosMs, next.startMs() - CrossfadeAudioProcessor.FADE_DURATION_MS);
        if (crossfade != null && fadeAtMs < next.startMs()) {
            pendingFadeMessage = engine.scheduleAt(fadeAtMs, crossfade::startFadeOut);
        }
        final EditMap.Span targetSpan = next;
        pendingSkipMessage = engine.scheduleAt(next.startMs(), () -> {
            if (crossfade != null) {
                crossfade.armFadeIn();
            }
            engine.postToMain(() -> onSkipBoundaryReached(targetSpan));
        });
    }

    private void onSkipBoundaryReached(EditMap.Span span) {
        EditMap map = editMap;
        // Verify span is still active (not bypassed or retracted in the meantime)
        EditMap.Span active = map.spanContainingUs(span.startUs);
        if (active == null) {
            if (crossfade != null) {
                crossfade.cancelFade();
            }
            reschedule(false);
            return;
        }
        performSkip(active);
    }

    private void performSkip(EditMap.Span span) {
        cancelMessages();
        long origDurMs = engine.getDurationMs();
        long targetMs;
        boolean postRoll = origDurMs != C.TIME_UNSET && origDurMs > 0
                && span.endMs() >= origDurMs - POST_ROLL_END_TOLERANCE_MS;
        if (postRoll) {
            targetMs = origDurMs;
        } else {
            targetMs = (span.endUs + 999) / 1000;
        }
        lastSkippedSpan = span;
        lastSkipWallMs = engine.elapsedRealtimeMs();
        internalSkipInFlight = true;
        Log.i(TAG, "stream: skipping " + span + " -> " + targetMs + " ms" + (postRoll ? " (post-roll)" : ""));
        engine.seekTo(targetMs);
        if (skipListener != null) {
            skipListener.onAdSkipped(span);
        }
        if (!postRoll) {
            // Pre-schedule next span after the target
            EditMap.Span following = editMap.nextActiveSpanAfterUs(targetMs * 1000L);
            if (following != null) {
                long fadeAtMs = Math.max(targetMs, following.startMs() - CrossfadeAudioProcessor.FADE_DURATION_MS);
                if (crossfade != null && fadeAtMs < following.startMs()) {
                    pendingFadeMessage = engine.scheduleAt(fadeAtMs, crossfade::startFadeOut);
                }
                final EditMap.Span nextTarget = following;
                pendingSkipMessage = engine.scheduleAt(following.startMs(), () -> {
                    if (crossfade != null) {
                        crossfade.armFadeIn();
                    }
                    engine.postToMain(() -> onSkipBoundaryReached(nextTarget));
                });
            }
        }
    }

    private void cancelMessages() {
        if (pendingFadeMessage != null) {
            pendingFadeMessage.cancel();
            pendingFadeMessage = null;
        }
        if (pendingSkipMessage != null) {
            pendingSkipMessage.cancel();
            pendingSkipMessage = null;
        }
    }

    private static final class ExoEngine implements Engine {
        private final ExoPlayer player;
        private final Handler mainHandler;

        ExoEngine(ExoPlayer player) {
            this.player = player;
            this.mainHandler = new Handler(player.getApplicationLooper());
        }

        @Override
        public long getCurrentPositionMs() {
            return player.getCurrentPosition();
        }

        @Override
        public long getDurationMs() {
            return player.getDuration();
        }

        @Override
        public int getPlaybackState() {
            return player.getPlaybackState();
        }

        @Nullable
        @Override
        public MediaItem getCurrentMediaItem() {
            return player.getCurrentMediaItem();
        }

        @Override
        public void seekTo(long origPositionMs) {
            player.seekTo(origPositionMs);
        }

        @Nullable
        @Override
        public ScheduledMessage scheduleAt(long origPositionMs, Runnable playbackThreadAction) {
            if (player.getCurrentTimeline().isEmpty()) {
                return null;
            }
            Looper looper = player.getPlaybackLooper();
            PlayerMessage msg = player.createMessage((messageType, payload) -> playbackThreadAction.run())
                    .setLooper(looper)
                    .setPosition(origPositionMs)
                    .setDeleteAfterDelivery(true)
                    .send();
            return msg::cancel;
        }

        @Override
        public void postToMain(Runnable action) {
            mainHandler.post(action);
        }

        @Override
        public long elapsedRealtimeMs() {
            return System.currentTimeMillis();
        }
    }
}
