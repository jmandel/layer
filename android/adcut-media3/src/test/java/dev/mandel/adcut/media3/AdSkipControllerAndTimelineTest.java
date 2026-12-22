package dev.mandel.adcut.media3;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.exoplayer.source.SinglePeriodTimeline;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import dev.mandel.antennapod.adcut.EditMap;
import dev.mandel.antennapod.adcut.InsertedAudio;
import dev.mandel.antennapod.adcut.Mp3FrameIndex;
import dev.mandel.antennapod.adcut.StreamingMp3Analyzer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class AdSkipControllerAndTimelineTest {
    private static final long S = 1_000_000L;

    private static final class FakeEngine implements AdSkipController.Engine {
        long positionMs;
        long durationMs = 600_000L;
        int state = Player.STATE_READY;
        MediaItem item;
        long clockMs = 1_000L;
        final List<Long> seeks = new ArrayList<>();
        final List<Scheduled> scheduled = new ArrayList<>();

        static final class Scheduled implements AdSkipController.ScheduledMessage {
            final long posMs;
            final Runnable action;
            boolean cancelled;

            Scheduled(long posMs, Runnable action) {
                this.posMs = posMs;
                this.action = action;
            }

            @Override
            public void cancel() {
                cancelled = true;
            }
        }

        @Override
        public long getCurrentPositionMs() {
            return positionMs;
        }

        @Override
        public long getDurationMs() {
            return durationMs;
        }

        @Override
        public int getPlaybackState() {
            return state;
        }

        @Nullable
        @Override
        public MediaItem getCurrentMediaItem() {
            return item;
        }

        @Override
        public void seekTo(long origPositionMs) {
            seeks.add(origPositionMs);
            positionMs = origPositionMs;
        }

        @Override
        public AdSkipController.ScheduledMessage scheduleAt(long origPositionMs, Runnable action) {
            Scheduled s = new Scheduled(origPositionMs, action);
            scheduled.add(s);
            return s;
        }

        @Override
        public void postToMain(Runnable action) {
            action.run();
        }

        @Override
        public long elapsedRealtimeMs() {
            return clockMs;
        }

        Scheduled lastActiveScheduled() {
            for (int i = scheduled.size() - 1; i >= 0; i--) {
                if (!scheduled.get(i).cancelled) {
                    return scheduled.get(i);
                }
            }
            return null;
        }
    }

    @Test
    public void unsplicingTimelineProjectsTargetMediaDurationOnly() {
        MediaItem target = new MediaItem.Builder().setMediaId("42").setUri("https://x/a.mp3").build();
        MediaItem other = new MediaItem.Builder().setMediaId("99").setUri("https://x/b.mp3").build();
        EditMap map = EditMap.of(Collections.singletonList(new EditMap.Span(60 * S, 120 * S, "r1", false)));

        Timeline rawTarget = new SinglePeriodTimeline(600 * S, true, false, false, null, target);
        UnsplicingTimeline projected = new UnsplicingTimeline(rawTarget, map, "42");
        Timeline.Window w = projected.getWindow(0, new Timeline.Window());
        Timeline.Period p = projected.getPeriod(0, new Timeline.Period());
        assertEquals(540 * S, w.durationUs);
        assertEquals(540 * S, p.durationUs);

        Timeline rawOther = new SinglePeriodTimeline(600 * S, true, false, false, null, other);
        UnsplicingTimeline projectedOther = new UnsplicingTimeline(rawOther, map, "42");
        assertEquals(600 * S, projectedOther.getWindow(0, new Timeline.Window()).durationUs);
    }

    @Test
    public void midRollSkipPostRollEndAndUndoBypass() {
        FakeEngine eng = new FakeEngine();
        eng.item = new MediaItem.Builder().setMediaId("1").setUri("https://x/e.mp3").build();
        eng.durationMs = 600_000L;
        eng.positionMs = 10_000L;

        EditMap.Span mid = new EditMap.Span(100 * S, 160 * S, "r1", false);
        EditMap.Span post = new EditMap.Span(560 * S, 600 * S, "r1", false);
        EditMap map = EditMap.of(Arrays.asList(mid, post));

        List<EditMap.Span> bypassed = new ArrayList<>();
        AdSkipController ctrl = new AdSkipController(eng, new CrossfadeAudioProcessor());
        ctrl.bindEpisode("1", "https://x/e.mp3", map, true, bypassed::add);

        // Next scheduled skip should fire at mid-roll start (100_000 ms)
        FakeEngine.Scheduled skipMsg = eng.lastActiveScheduled();
        assertNotNull(skipMsg);
        assertEquals(100_000L, skipMsg.posMs);

        // Fire mid-roll boundary -> seeks to 160_000 ms and schedules post-roll at 560_000 ms
        eng.positionMs = 100_000L;
        skipMsg.action.run();
        assertEquals(160_000L, (long) eng.seeks.get(0));
        FakeEngine.Scheduled postMsg = eng.lastActiveScheduled();
        assertNotNull(postMsg);
        assertEquals(560_000L, postMsg.posMs);

        // Undo within 5 s -> bypasses mid-roll, invokes callback, rewinds to 100_000 ms
        eng.clockMs += 2_000L;
        assertTrue(ctrl.undoLastSkip());
        assertEquals(1, bypassed.size());
        assertEquals(mid, bypassed.get(0));
        assertEquals(100_000L, eng.positionMs);
        // Must NOT re-skip mid-roll!
        ctrl.onPlayerPositionOrStateChanged();
        assertEquals(100_000L, eng.positionMs);

        // Fire post-roll -> jumps to origDurationMs (600_000 ms -> STATE_ENDED)
        eng.positionMs = 560_000L;
        eng.lastActiveScheduled().action.run();
        assertEquals(600_000L, eng.positionMs);
    }

    @Test
    public void lateDetectionSoftSkipsAndPositionInfoProjectsCleanly() {
        FakeEngine eng = new FakeEngine();
        eng.item = new MediaItem.Builder().setMediaId("7").setUri("https://x/e.mp3").build();
        eng.positionMs = 15_000L; // already playing inside pre-roll [0, 45s)

        AdSkipController ctrl = new AdSkipController(eng, null);
        ctrl.bindEpisode("7", "https://x/e.mp3", EditMap.EMPTY, false, null);
        assertFalse(ctrl.isDurationSettled());

        // Pre-roll finishes detecting while playhead is at 15 s -> immediate soft-skip to 45 s
        EditMap updated = EditMap.of(Collections.singletonList(new EditMap.Span(0, 45 * S, "r1", true)));
        ctrl.updateEditMap("https://x/e.mp3", updated, true);
        assertTrue(ctrl.isDurationSettled());
        assertEquals(45_000L, eng.positionMs);

        // PositionInfo projection: orig 0 ms and orig 45_000 ms both map to virtual 0 ms
        Player.PositionInfo oldP = new Player.PositionInfo(null, 0, eng.item, null, 0, 15_000L, 15_000L, -1, -1);
        Player.PositionInfo newP = new Player.PositionInfo(null, 0, eng.item, null, 0, 45_000L, 45_000L, -1, -1);
        assertEquals(0L, ctrl.projectPositionInfo(oldP).positionMs);
        assertEquals(0L, ctrl.projectPositionInfo(newP).positionMs);
    }

    @Test
    public void skipLandsPastSubMillisecondSpanEndAndDoesNotRepeat() {
        FakeEngine eng = new FakeEngine();
        eng.item = new MediaItem.Builder().setMediaId("7").setUri("https://x/e.mp3").build();
        eng.positionMs = 4_400L;
        AdSkipController ctrl = new AdSkipController(eng, null);
        ctrl.bindEpisode("7", "https://x/e.mp3", EditMap.EMPTY, false, null);

        EditMap map = EditMap.of(Collections.singletonList(
                new EditMap.Span(4_362_449L, 115_356_735L, "r1", false)));
        ctrl.updateEditMap("https://x/e.mp3", map, false);
        ctrl.updateEditMap("https://x/e.mp3", map, true);
        ctrl.onPlayerPositionOrStateChanged();

        assertEquals(Collections.singletonList(115_357L), eng.seeks);
    }

    @Test
    public void pendingResumeAlignsPastPreRollOnBind() {
        FakeEngine eng = new FakeEngine();
        eng.item = new MediaItem.Builder().setMediaId("8").setUri("https://x/r.mp3").build();
        eng.positionMs = 120_000L; // saved virtual 2:00

        AdSkipController ctrl = new AdSkipController(eng, null);
        ctrl.setPendingResumePositionMs("https://x/r.mp3", 120_000L);
        EditMap withPreRoll = EditMap.of(Collections.singletonList(new EditMap.Span(0, 30 * S, "r1", false)));
        ctrl.bindEpisode("8", "https://x/r.mp3", withPreRoll, true, null);

        // Original timeline position should align to 150_000 ms (virtual 120_000 ms)
        assertEquals(150_000L, eng.positionMs);
        assertEquals(120_000L, ctrl.projectPositionMs(eng.positionMs));
    }

    @Test
    public void latePreRollAlignsPendingResumeAndNotifiesEditMapListener() {
        FakeEngine eng = new FakeEngine();
        eng.item = new MediaItem.Builder().setMediaId("9").setUri("https://x/late.mp3").build();
        eng.positionMs = 120_000L; // saved virtual 2:00

        List<EditMap> notified = new ArrayList<>();
        AdSkipController ctrl = new AdSkipController(eng, null);
        ctrl.setEditMapChangeListener(notified::add);
        ctrl.setPendingResumePositionMs("https://x/late.mp3", 120_000L);

        // Initial probe timed out -> bound with empty map, unsettled
        ctrl.bindEpisode("9", "https://x/late.mp3", EditMap.EMPTY, false, null);
        assertEquals(120_000L, eng.positionMs);

        // Playback advances 3 s while pre-roll finishes detecting (orig 123_000 ms)
        eng.positionMs = 123_000L;
        EditMap latePreRoll = EditMap.of(Collections.singletonList(new EditMap.Span(0, 30 * S, "r1", true)));
        ctrl.updateEditMap("https://x/late.mp3", latePreRoll, false);

        // Should align to virtual (120 + 3) = 123 s -> orig 153_000 ms, and notify listener
        assertEquals(153_000L, eng.positionMs);
        assertEquals(1, notified.size());
        assertEquals(latePreRoll, notified.get(0));

        // Bypassing span notifies listener again
        ctrl.bypassSpan(latePreRoll.activeSpans.get(0));
        assertEquals(2, notified.size());
        assertTrue(notified.get(1).isEmpty());
    }

    @Test
    public void indexedSeekMapUsesFrameIndexAndFallsBackBeyondPrefix() {
        // Build a small 10-second MP3 stream and index it
        int frameCount = (int) Math.round(10.0 / (1152.0 / 44100.0));
        int header = 0xFFFB9044; // MPEG-1 L3 128 kbps 44.1 kHz
        byte[] raw = new byte[frameCount * 417];
        for (int i = 0; i < frameCount; i++) {
            int p = i * 417;
            raw[p] = (byte) (header >>> 24);
            raw[p + 1] = (byte) (header >>> 16);
            raw[p + 2] = (byte) (header >>> 8);
            raw[p + 3] = (byte) header;
        }
        StreamingMp3Analyzer analyzer = new StreamingMp3Analyzer(new InsertedAudio.Rules(), raw.length * 4L, true);
        analyzer.append(raw, 0, raw.length);
        Mp3FrameIndex idx = analyzer.frameIndex();

        SeekMap fallback = new SeekMap() {
            @Override
            public boolean isSeekable() {
                return true;
            }

            @Override
            public long getDurationUs() {
                return 40 * S;
            }

            @Override
            public SeekPoints getSeekPoints(long timeUs) {
                return new SeekPoints(new SeekPoint(timeUs, 999_999L));
            }
        };

        IndexedMp3Extractor.IndexedSeekMap seekMap = new IndexedMp3Extractor.IndexedSeekMap(
                fallback, () -> idx, analyzer::estimatedTotalDurationUs);
        assertTrue(seekMap.isSeekable());
        assertEquals(40 * S, seekMap.getDurationUs());

        // Inside indexed prefix (5 s) -> exact frame byte offset from Mp3FrameIndex
        SeekMap.SeekPoints inside = seekMap.getSeekPoints(5 * S);
        assertEquals(idx.findByteOffsetForTimeUs(5 * S), inside.first.position);
        assertTrue(inside.first.position > 0 && inside.first.position < raw.length);

        // Beyond indexed prefix (25 s) -> falls back to delegate SeekMap
        SeekMap.SeekPoints beyond = seekMap.getSeekPoints(25 * S);
        assertEquals(999_999L, beyond.first.position);
    }

    @Test
    public void staleBindForSupersededEpisodeDoesNotHijackCurrentPlayback() {
        FakeEngine eng = new FakeEngine();
        eng.item = new MediaItem.Builder().setMediaId("2").setUri("https://x/ep2.mp3").build();
        eng.positionMs = 10_000L;
        AdSkipController ctrl = new AdSkipController(eng, null);

        EditMap ep2Map = EditMap.of(Collections.singletonList(new EditMap.Span(60 * S, 120 * S, "r1", false)));
        ctrl.bindEpisode("2", "https://x/ep2.mp3", ep2Map, true, null);
        assertEquals("2", ctrl.getActiveMediaId());
        assertEquals(ep2Map, ctrl.getEditMap());

        // Late probe callback from previously tapped episode 1 must be ignored
        EditMap ep1Map = EditMap.of(Collections.singletonList(new EditMap.Span(0, 90 * S, "r1", true)));
        ctrl.bindEpisode("1", "https://x/ep1.mp3", ep1Map, false, null);

        assertEquals("2", ctrl.getActiveMediaId());
        assertEquals(ep2Map, ctrl.getEditMap());
        assertTrue(ctrl.isDurationSettled());
        assertTrue(eng.seeks.isEmpty());
    }

    @Test
    public void pendingResumeKeepsRealigningAcrossMultipleDiscoveredAdBreaksUntilSettled() {
        FakeEngine eng = new FakeEngine();
        eng.item = new MediaItem.Builder().setMediaId("10").setUri("https://x/multi.mp3").build();
        eng.durationMs = 3_600_000L;
        eng.positionMs = 1_500_000L; // saved virtual 25:00

        AdSkipController ctrl = new AdSkipController(eng, null);
        ctrl.setPendingResumePositionMs("https://x/multi.mp3", 1_500_000L);

        // Initial bind before any ads are discovered
        ctrl.bindEpisode("10", "https://x/multi.mp3", EditMap.EMPTY, false, null);
        assertEquals(1_500_000L, eng.positionMs);
        assertTrue(eng.seeks.isEmpty());

        // 1. Pre-roll [0, 60s) discovered after 2 s of playback -> must align to raw 1562s (virtual 1502s)
        eng.positionMs = 1_502_000L;
        EditMap.Span preRoll = new EditMap.Span(0, 60 * S, "r1", true);
        ctrl.updateEditMap("https://x/multi.mp3", EditMap.of(Collections.singletonList(preRoll), Collections.emptyList(), false), false);
        assertEquals(1_562_000L, eng.positionMs);
        assertEquals(1_502_000L, ctrl.projectPositionMs(eng.positionMs));

        // 2. Mid-roll 1 [600s, 720s) discovered after 3 s more playback -> must align to raw 1685s (virtual 1505s)
        eng.positionMs = 1_565_000L;
        EditMap.Span mid1 = new EditMap.Span(600 * S, 720 * S, "r1", true);
        ctrl.updateEditMap("https://x/multi.mp3", EditMap.of(Arrays.asList(preRoll, mid1), Collections.emptyList(), false), false);
        assertEquals(1_685_000L, eng.positionMs);
        assertEquals(1_505_000L, ctrl.projectPositionMs(eng.positionMs));

        // 3. Mid-roll 2 [1200s, 1320s) discovered after 1 s more playback -> must align to raw 1806s (virtual 1506s)
        eng.positionMs = 1_686_000L;
        EditMap.Span mid2 = new EditMap.Span(1200 * S, 1320 * S, "r1", true);
        ctrl.updateEditMap("https://x/multi.mp3", EditMap.of(Arrays.asList(preRoll, mid1, mid2), Collections.emptyList(), false), false);
        assertEquals(1_806_000L, eng.positionMs);
        assertEquals(1_506_000L, ctrl.projectPositionMs(eng.positionMs));

        // 4. Post-roll [3000s, 3060s) + settled -> no further seek; pending resume cleared
        eng.positionMs = 1_811_000L;
        EditMap.Span post = new EditMap.Span(3000 * S, 3060 * S, "r1", false);
        ctrl.updateEditMap("https://x/multi.mp3", EditMap.of(Arrays.asList(preRoll, mid1, mid2, post), Collections.emptyList(), true), true);
        assertEquals(1_811_000L, eng.positionMs);
        assertEquals(3, eng.seeks.size());
        assertEquals(1_511_000L, ctrl.projectPositionMs(eng.positionMs));
    }

    @Test
    public void pendingResumeClearsOnceAnalysisPassesTargetRawPosition() {
        FakeEngine eng = new FakeEngine();
        eng.item = new MediaItem.Builder().setMediaId("11").setUri("https://x/horizon.mp3").build();
        eng.durationMs = 3_600_000L;
        eng.positionMs = 300_000L; // saved virtual 5:00

        AdSkipController ctrl = new AdSkipController(eng, null);
        ctrl.setPendingResumePositionMs("https://x/horizon.mp3", 300_000L);

        // Pre-roll [0, 30s) discovered while analysis horizon is 400s (> target 330s) -> aligns & clears
        EditMap.Span preRoll = new EditMap.Span(0, 30 * S, "r1", true);
        ctrl.bindEpisode("11", "https://x/horizon.mp3",
                EditMap.of(Collections.singletonList(preRoll), Collections.emptyList(), false),
                false, 400_000L, null);
        assertEquals(330_000L, eng.positionMs);
        assertEquals(1, eng.seeks.size());

        // Subsequent unsettled map update after user plays forward must NOT re-seek
        eng.positionMs = 340_000L;
        EditMap.Span laterMid = new EditMap.Span(900 * S, 960 * S, "r1", true);
        ctrl.updateEditMap("https://x/horizon.mp3",
                EditMap.of(Arrays.asList(preRoll, laterMid), Collections.emptyList(), false),
                false, 1_000_000L);
        assertEquals(340_000L, eng.positionMs);
        assertEquals(1, eng.seeks.size());
    }
}
