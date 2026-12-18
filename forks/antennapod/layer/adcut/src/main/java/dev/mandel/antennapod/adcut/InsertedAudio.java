package dev.mandel.antennapod.adcut;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Finds audio spliced into an MP3 after it was encoded (dynamic ad insertion)
 * from the encoded stream alone.
 *
 * Hosts that stitch ads at download time copy whole frames of separately
 * encoded files. Three kinds of evidence are used, each by its own rule; the
 * first rule that finds a clean plan wins, and a rule cuts all of its spans or
 * none (see LAYER.md for the measurements behind each):
 * <ol>
 * <li><b>Reservoir-free runs</b> (Omny/Triton): the programme's encoder uses the
 *     bit reservoir (main_data_begin &gt; 0 on practically every frame) and the
 *     inserted pieces were encoded without it (main_data_begin 0 on every frame).</li>
 * <li><b>Header fingerprint</b> (simplecast): the header flags one encoder run writes
 *     the same way in every frame (version, sample rate, channel mode, CRC, private /
 *     copyright / original bits, emphasis, and the bitrate when the programme is
 *     constant-bitrate) differ between programme and inserted pieces.</li>
 * <li><b>Reset-bounded pre/post-roll</b> (Acast): flags and reservoir behaviour
 *     match, but a freshly started encoder has an empty reservoir, so every spliced
 *     piece starts with main_data_begin 0, which a continuous encode practically never
 *     writes. When such resets are rare, segments of at least five minutes are programme,
 *     and so are shorter ones whose encoder signature (mean main_data_begin, and the share
 *     of LAME-padded frames when the programme has many) matches the longest segment's.
 *     Only what lies before the first and after the last programme segment is cut, and only
 *     when the feed's duration is known.</li>
 * </ol>
 * The programme frame right after a mid-stream span usually has
 * main_data_begin &gt; 0: the host split the programme at a frame boundary and
 * that frame's audio data starts in the programme frame before the span. Removing
 * the span puts the two back together, so the back-reference is valid again.
 * <p>
 * When the feed's duration is known ({@link Rules#expectedSeconds}), no plan may
 * leave noticeably less audio than that.
 */
public final class InsertedAudio {
    private InsertedAudio() {
    }

    /** Thresholds. Defaults are what LAYER.md documents and the corpus was measured with. */
    public static final class Rules {
        /** At least this share of the duration stays (so at most a quarter is cut). */
        public double minProgrammeShare = 0.75;
        public double minSpanSeconds = 5;
        /** Longest span cut on reset evidence alone. */
        public double maxSpanSeconds = 300;
        /** Longest span cut when it is a clean fingerprint switch or a clean reservoir-free run. */
        public double maxCleanSpanSeconds = 600;
        /**
         * The programme counts as constant-bitrate (so the bitrate joins the fingerprint) when the
         * bitrate changes between consecutive programme-flag frames at most this often.
         */
        public int maxCbrBitrateChanges = 40;
        /** Reservoir-free run: at least this share of its frames have main_data_begin 0. */
        public double reservoirFreeShare = 0.95;
        /** Frames of main_data_begin 0 that are too short to be a reservoir-free run are ignored. */
        public double minReservoirFreeRunSeconds = 1;
        /** Outside the runs, at most this share of frames may have main_data_begin 0. */
        public double maxProgrammeResetShare = 0.001;
        /** Reset-bounded rule: at most one reset per this many seconds of audio. */
        public double secondsPerReset = 60;
        /** Reset-bounded rule: segments at least this long are programme. */
        public double programmePieceSeconds = 300;
        /**
         * Reset-bounded rule: a shorter segment is programme too if its encoder signature matches the
         * longest segment's: share of frames with LAME padding within this many percentage points
         * (or a quarter of the programme's share, if more) ...
         */
        public double fillerTolerance = 5;
        /** ... and mean main_data_begin within this fraction. */
        public double reservoirTolerance = 0.15;
        /** The padding share only counts if the programme has at least this percentage of padded frames. */
        public double minProgrammeFiller = 10;
        /** Reset segments shorter than this are joined to the one before (e.g. trailing silence). */
        public double minResetSegmentSeconds = 1;
        /** The programme duration the feed announces, 0 if unknown. */
        public double expectedSeconds;
        /** A plan may leave at most this much less than {@link #expectedSeconds}. */
        public double expectedToleranceSeconds = 30;
    }

    /** A span of frames [startFrame, endFrame) and its place in the original timeline. */
    public static final class Span {
        public final int startFrame;
        public final int endFrame;
        public final double startSeconds;
        public final double seconds;

        Span(int startFrame, int endFrame, double startSeconds, double seconds) {
            this.startFrame = startFrame;
            this.endFrame = endFrame;
            this.startSeconds = startSeconds;
            this.seconds = seconds;
        }

        @Override
        public String toString() {
            return String.format(Locale.US, "%s +%.1f s (frames %d-%d)",
                    clock(startSeconds), seconds, startFrame, endFrame);
        }
    }

    public static final class Plan {
        /** Spans to remove; empty when nothing is removed. */
        public final List<Span> cut;
        /** Why nothing is removed (null when spans are cut, or there was nothing to cut). */
        public final String refused;
        public final double totalSeconds;
        /** Spans that were found, cut or not. */
        public final List<Span> candidates;
        /** The rule the plan comes from, null if none applied. */
        public final String rule;

        Plan(List<Span> cut, String refused, double totalSeconds, List<Span> candidates) {
            this(cut, refused, totalSeconds, candidates, null);
        }

        Plan(List<Span> cut, String refused, double totalSeconds, List<Span> candidates, String rule) {
            this.cut = cut;
            this.refused = refused;
            this.totalSeconds = totalSeconds;
            this.candidates = candidates;
            this.rule = rule;
        }

        public double cutSeconds() {
            double s = 0;
            for (Span x : cut) {
                s += x.seconds;
            }
            return s;
        }

        /**
         * The time in the cut file of [seconds] in the original: minus the cut spans before it; a
         * time inside a span maps to where the span was (the programme right after it).
         */
        public double programmeSeconds(double seconds) {
            double t = seconds;
            for (Span x : cut) {
                if (seconds >= x.startSeconds + x.seconds) {
                    t -= x.seconds;
                } else if (seconds > x.startSeconds) {
                    t -= seconds - x.startSeconds;
                }
            }
            return t;
        }

        @Override
        public String toString() {
            String by = rule == null ? "" : " [" + rule + "]";
            if (refused != null) {
                return "not cut" + by + ": " + refused + (candidates.isEmpty() ? "" : "; candidates " + candidates);
            }
            if (cut.isEmpty()) {
                return "nothing inserted";
            }
            return String.format(Locale.US, "cut %.1f s of %.1f s%s: %s", cutSeconds(), totalSeconds, by, cut);
        }
    }

    static String clock(double seconds) {
        long s = (long) seconds;
        return s >= 3600
                ? String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    /** Header bits one encoder run keeps constant: all but bitrate, padding and mode extension. */
    static final int FLAG_MASK = 0xFFFF0FFF & ~(1 << 9) & ~(3 << 4);

    static final String RESERVOIR = "reservoir-free runs";
    static final String FINGERPRINT = "header fingerprint";
    static final String RESETS = "reset-bounded pre/post-roll";

    /** Frame timing shared by the rules. */
    private static final class Timeline {
        final Mp3Stream s;
        final int first;
        final int n;
        final double[] start;
        final double total;

        Timeline(Mp3Stream s) {
            this.s = s;
            first = s.infoFrame == 0 ? 1 : 0;
            n = s.count;
            start = new double[n + 1];
            for (int i = 0; i < n; i++) {
                start[i + 1] = start[i] + (i < first ? 0 : s.seconds(i));
            }
            total = start[n];
        }

        Span span(int a, int b) {
            return new Span(a, b, start[a], start[b] - start[a]);
        }

        Plan none(String why, List<Span> candidates, String rule) {
            return new Plan(Collections.emptyList(), why, total, candidates, rule);
        }

        boolean zero(int i) {
            return s.mainDataBegin(i) == 0;
        }

        int flags(int i) {
            return s.header(i) & FLAG_MASK;
        }
    }

    public static Plan analyze(Mp3Stream s, Rules rules) {
        if (s.unsupported != null) {
            return new Plan(Collections.emptyList(), s.unsupported, 0, Collections.emptyList());
        }
        Timeline t = new Timeline(s);
        if (t.n - t.first < 2) {
            return t.none("too short", Collections.emptyList(), null);
        }
        Plan[] plans = {reservoirFree(t, rules), fingerprint(t, rules), resetBounded(t, rules)};
        Plan report = null;
        for (Plan p : plans) {
            Plan checked = checkExpected(t, p, rules);
            if (!checked.cut.isEmpty()) {
                return checked;
            }
            if (report == null && !checked.candidates.isEmpty()) {
                report = checked;
            }
        }
        return report != null ? report : t.none(null, Collections.emptyList(), null);
    }

    private static Plan checkExpected(Timeline t, Plan p, Rules rules) {
        if (p.cut.isEmpty() || rules.expectedSeconds <= 0) {
            return p;
        }
        double left = t.total - p.cutSeconds();
        if (left < rules.expectedSeconds - rules.expectedToleranceSeconds) {
            return t.none(String.format(Locale.US, "would leave %.0f s, the feed says %.0f s",
                    left, rules.expectedSeconds), p.cut, p.rule);
        }
        return p;
    }

    /** Spans must stay within the length bounds and leave the programme its share. */
    private static String checkSpans(Timeline t, List<Span> spans, double max, Rules rules) {
        double cut = 0;
        for (Span x : spans) {
            if (x.seconds < rules.minSpanSeconds || x.seconds > max) {
                return "span length out of range: " + x;
            }
            cut += x.seconds;
        }
        if (t.total - cut < rules.minProgrammeShare * t.total) {
            return String.format(Locale.US, "would cut %.0f%% of the duration", 100 * cut / t.total);
        }
        return null;
    }

    // --- rule 1: reservoir-free runs --------------------------------------------------------------

    static Plan reservoirFree(Timeline t, Rules rules) {
        Mp3Stream s = t.s;
        List<int[]> runs = new ArrayList<>();
        int i = t.first;
        while (i < t.n) {
            if (!t.zero(i)) {
                i++;
                continue;
            }
            int a = i;
            int flags = t.flags(a);
            int zeros = 0;
            int b = a;
            int k = a;
            while (k < t.n && t.flags(k) == flags) {
                if (t.zero(k)) {
                    zeros++;
                    b = k + 1;
                } else if (k - b >= 2) {
                    break;
                }
                k++;
            }
            int inRun = b - a;
            if (inRun > 0 && zeros >= rules.reservoirFreeShare * inRun
                    && t.start[b] - t.start[a] >= rules.minReservoirFreeRunSeconds) {
                // A fresh encode's first frame also has main_data_begin 0, and the next frame's data
                // starts exactly where its own ends: that frame belongs to the piece after the run.
                // (A programme frame continuing an earlier encode points further back than that.)
                if (b < t.n && b - 1 > a && t.flags(b) == flags
                        && s.spareBytes(b - 1) == s.mainDataBegin(b)) {
                    b--;
                }
                runs.add(new int[] {a, b});
            }
            i = Math.max(b, a + 1);
        }
        if (runs.isEmpty()) {
            return t.none(null, Collections.emptyList(), RESERVOIR);
        }
        List<Span> spans = new ArrayList<>();
        int inRuns = 0;
        for (int[] r : runs) {
            inRuns += r[1] - r[0];
            if (!spans.isEmpty() && spans.get(spans.size() - 1).endFrame == r[0]) {
                Span last = spans.remove(spans.size() - 1);
                spans.add(t.span(last.startFrame, r[1]));
            } else {
                spans.add(t.span(r[0], r[1]));
            }
        }
        int outside = 0;
        for (int k = t.first + 1; k < t.n; k++) {
            if (t.zero(k)) {
                outside++;
            }
        }
        for (int[] r : runs) {
            for (int k = r[0]; k < r[1]; k++) {
                if (t.zero(k)) {
                    outside--;
                }
            }
        }
        int programmeFrames = t.n - t.first - inRuns;
        if (programmeFrames <= 0 || outside > rules.maxProgrammeResetShare * programmeFrames) {
            return t.none("the programme does not use the bit reservoir either", spans, RESERVOIR);
        }
        String problem = checkSpans(t, spans, rules.maxCleanSpanSeconds, rules);
        if (problem != null) {
            return t.none(problem, spans, RESERVOIR);
        }
        return new Plan(spans, null, t.total, spans, RESERVOIR);
    }

    // --- rule 2: header fingerprint ----------------------------------------------------------------

    static Plan fingerprint(Timeline t, Rules rules) {
        Mp3Stream s = t.s;
        int first = t.first;
        int n = t.n;
        Map<Integer, Double> byFlags = new HashMap<>();
        for (int i = first; i < n; i++) {
            byFlags.merge(t.flags(i), s.seconds(i), Double::sum);
        }
        int programmeFlags = argmax(byFlags);

        Map<Integer, Double> bitrates = new HashMap<>();
        int changes = 0;
        int last = -1;
        for (int i = first; i < n; i++) {
            if (t.flags(i) == programmeFlags) {
                int bi = Mp3Stream.bitrateIndex(s.header(i));
                bitrates.merge(bi, s.seconds(i), Double::sum);
                if (last >= 0 && bi != last) {
                    changes++;
                }
                last = bi;
            }
        }
        int cbrBitrate = changes <= rules.maxCbrBitrateChanges ? argmax(bitrates) : -1;

        boolean[] programme = new boolean[n];
        double programmeSeconds = 0;
        for (int i = first; i < n; i++) {
            programme[i] = t.flags(i) == programmeFlags
                    && (cbrBitrate < 0 || Mp3Stream.bitrateIndex(s.header(i)) == cbrBitrate);
            if (programme[i]) {
                programmeSeconds += s.seconds(i);
            }
        }

        List<Span> spans = new ArrayList<>();
        for (int i = first; i < n; ) {
            if (programme[i]) {
                i++;
                continue;
            }
            int j = i;
            while (j < n && !programme[j]) {
                j++;
            }
            spans.add(t.span(i, j));
            i = j;
        }
        if (spans.isEmpty()) {
            return t.none(null, spans, FINGERPRINT);
        }
        if (programmeSeconds < rules.minProgrammeShare * t.total) {
            return t.none(String.format(Locale.US, "main fingerprint only %.0f%% of the duration",
                    100 * programmeSeconds / t.total), spans, FINGERPRINT);
        }
        String problem = checkSpans(t, spans, rules.maxCleanSpanSeconds, rules);
        if (problem != null) {
            return t.none(problem, spans, FINGERPRINT);
        }
        for (Span x : spans) {
            if (x.startFrame != first && s.mainDataBegin(x.startFrame) != 0) {
                return t.none("no reservoir reset at span start: " + x, spans, FINGERPRINT);
            }
            if (x.endFrame != n && s.mainDataBegin(x.endFrame) != 0 && x.startFrame == first) {
                return t.none("programme after a leading span continues an earlier encode: " + x, spans,
                        FINGERPRINT);
            }
        }
        return new Plan(spans, null, t.total, spans, FINGERPRINT);
    }

    // --- rule 3: reset-bounded pre/post-roll -------------------------------------------------------

    static Plan resetBounded(Timeline t, Rules rules) {
        Mp3Stream s = t.s;
        List<Integer> bounds = new ArrayList<>();
        bounds.add(t.first);
        int zeros = 0;
        for (int i = t.first + 1; i < t.n; i++) {
            if (t.zero(i)) {
                zeros++;
                if (t.start[i] - t.start[bounds.get(bounds.size() - 1)] < rules.minResetSegmentSeconds) {
                    continue; // joined to the segment before
                }
                bounds.add(i);
            }
        }
        bounds.add(t.n);
        // a last segment shorter than the minimum (trailing silence) is joined to the one before
        if (bounds.size() > 3 && t.start[t.n] - t.start[bounds.get(bounds.size() - 2)]
                < rules.minResetSegmentSeconds) {
            bounds.remove(bounds.size() - 2);
        }
        int segments = bounds.size() - 1;
        if (segments < 2) {
            return t.none(null, Collections.emptyList(), RESETS);
        }
        if (zeros > rules.maxProgrammeResetShare * (t.n - t.first)
                || segments - 1 > t.total / rules.secondsPerReset) {
            return t.none("resets are not rare", Collections.emptyList(), RESETS);
        }
        double[] fill = new double[segments];
        double[] reservoir = new double[segments];
        int dominant = 0;
        for (int k = 0; k < segments; k++) {
            int a = bounds.get(k);
            int b = bounds.get(k + 1);
            int f = 0;
            long m = 0;
            for (int i = a; i < b; i++) {
                f += s.filler(i) ? 1 : 0;
                m += s.mainDataBegin(i);
            }
            fill[k] = 100.0 * f / (b - a);
            reservoir[k] = (double) m / (b - a);
            if (len(t, bounds, k) > len(t, bounds, dominant)) {
                dominant = k;
            }
        }
        if (len(t, bounds, dominant) < rules.programmePieceSeconds) {
            return t.none("no long programme segment", Collections.emptyList(), RESETS);
        }
        boolean[] programme = new boolean[segments];
        int firstP = -1;
        int lastP = -1;
        for (int k = 0; k < segments; k++) {
            programme[k] = len(t, bounds, k) >= rules.programmePieceSeconds
                    || ((fill[dominant] < rules.minProgrammeFiller
                            || Math.abs(fill[k] - fill[dominant])
                                <= Math.max(rules.fillerTolerance, 0.25 * fill[dominant]))
                        && Math.abs(reservoir[k] - reservoir[dominant])
                            <= rules.reservoirTolerance * reservoir[dominant]);
            if (programme[k]) {
                if (firstP < 0) {
                    firstP = k;
                }
                lastP = k;
            }
        }
        while (firstP > 0 && len(t, bounds, firstP - 1) < rules.minSpanSeconds) {
            firstP--;
        }
        while (lastP < segments - 1 && len(t, bounds, lastP + 1) < rules.minSpanSeconds) {
            lastP++;
        }
        List<Span> spans = new ArrayList<>();
        if (firstP > 0) {
            spans.add(t.span(t.first, bounds.get(firstP)));
        }
        if (lastP < segments - 1) {
            spans.add(t.span(bounds.get(lastP + 1), t.n));
        }
        if (spans.isEmpty()) {
            return t.none(null, spans, RESETS);
        }
        if (rules.expectedSeconds <= 0) {
            return t.none("needs the feed's duration to confirm", spans, RESETS);
        }
        if (rules.expectedSeconds < 0.5 * t.total) {
            return t.none("the feed's duration doesn't fit the file", spans, RESETS);
        }
        String problem = checkSpans(t, spans, rules.maxSpanSeconds, rules);
        if (problem != null) {
            return t.none(problem, spans, RESETS);
        }
        return new Plan(spans, null, t.total, spans, RESETS);
    }

    private static double len(Timeline t, List<Integer> bounds, int k) {
        return t.start[bounds.get(k + 1)] - t.start[bounds.get(k)];
    }

    private static int argmax(Map<Integer, Double> m) {
        int best = 0;
        double bestValue = -1;
        for (Map.Entry<Integer, Double> e : m.entrySet()) {
            if (e.getValue() > bestValue) {
                best = e.getKey();
                bestValue = e.getValue();
            }
        }
        return best;
    }
}
