package de.danoeh.antennapod.playback.service.internal;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Timeline;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.source.ForwardingTimeline;

import dev.mandel.antennapod.adcut.EditMap;

/**
 * {@link ForwardingTimeline} that projects an episode's duration and default position through its
 * active {@link EditMap} so Media3 UI, MediaSession, Android Auto, widgets, and seekbars display
 * exact ad-free programme duration without modifying or reloading the underlying media source.
 */
@OptIn(markerClass = UnstableApi.class)
public final class UnsplicingTimeline extends ForwardingTimeline {
    private final EditMap editMap;
    @Nullable
    private final String targetMediaId;

    public UnsplicingTimeline(@NonNull Timeline timeline, @NonNull EditMap editMap,
                              @Nullable String targetMediaId) {
        super(timeline);
        this.editMap = editMap;
        this.targetMediaId = targetMediaId;
    }

    @NonNull
    @Override
    public Window getWindow(int windowIndex, @NonNull Window window, long defaultPositionProjectionUs) {
        super.getWindow(windowIndex, window, defaultPositionProjectionUs);
        if (!editMap.isEmpty() && matches(window.mediaItem)) {
            if (window.durationUs != C.TIME_UNSET && window.durationUs > 0) {
                window.durationUs = editMap.virtualDurationUs(window.durationUs);
            }
            if (window.defaultPositionUs > 0) {
                window.defaultPositionUs = editMap.origToVirtualUs(window.defaultPositionUs);
            }
        }
        return window;
    }

    @NonNull
    @Override
    public Period getPeriod(int periodIndex, @NonNull Period period, boolean setIds) {
        super.getPeriod(periodIndex, period, setIds);
        if (!editMap.isEmpty() && period.durationUs != C.TIME_UNSET && period.durationUs > 0) {
            if (targetMediaId == null || windowMatches(period.windowIndex)) {
                period.durationUs = editMap.virtualDurationUs(period.durationUs);
            }
        }
        return period;
    }

    private boolean windowMatches(int windowIndex) {
        if (windowIndex < 0 || windowIndex >= timeline.getWindowCount()) {
            return false;
        }
        Window w = timeline.getWindow(windowIndex, new Window());
        return matches(w.mediaItem);
    }

    private boolean matches(@Nullable MediaItem item) {
        return targetMediaId == null || (item != null && targetMediaId.equals(item.mediaId));
    }
}
