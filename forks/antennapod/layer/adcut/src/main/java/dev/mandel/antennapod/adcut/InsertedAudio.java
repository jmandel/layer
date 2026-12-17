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
 * encoded files. Two things in the stream give that away:
 * <ul>
 * <li>a <b>fingerprint</b> of the header flags that one encoder run writes the same
 *     way in every frame (version, sample rate, channel mode, CRC, private /
 *     copyright / original bits, emphasis, and the bitrate when the programme is
 *     constant-bitrate) changes at the splice;</li>
 * <li>a freshly started encoder has an empty bit reservoir, so the first frame of
 *     every spliced piece has main_data_begin 0, which a continuous encode
 *     practically never writes.</li>
 * </ul>
 * The programme frame right after a mid-stream span usually has
 * main_data_begin &gt; 0: the host split the programme at a frame boundary and
 * that frame's audio data starts in the programme frame before the span. Removing
 * the span puts the two back together, so the back-reference is valid again.
 * After a span at the very start the programme must begin with main_data_begin 0.
 * <p>
 * The programme is the fingerprint holding most of the duration. A span of
 * frames with other fingerprints is cut only when the evidence is unambiguous;
 * otherwise nothing is cut (see {@link Rules}).
 */
public final class InsertedAudio {
    private InsertedAudio() {
    }

    /** Thresholds. Defaults are what LAYER.md documents and the corpus was measured with. */
    public static final class Rules {
        /** The programme fingerprint must hold at least this share of the duration. */
        public double minProgrammeShare = 0.75;
        public double minSpanSeconds = 5;
        public double maxSpanSeconds = 300;
        /**
         * The programme counts as constant-bitrate (so the bitrate joins the fingerprint) when the
         * bitrate changes between consecutive programme-flag frames at most this often.
         */
        public int maxCbrBitrateChanges = 40;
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
        /** Minority-fingerprint spans that were found, cut or not. */
        public final List<Span> candidates;

        Plan(List<Span> cut, String refused, double totalSeconds, List<Span> candidates) {
            this.cut = cut;
            this.refused = refused;
            this.totalSeconds = totalSeconds;
            this.candidates = candidates;
        }

        public double cutSeconds() {
            double s = 0;
            for (Span x : cut) {
                s += x.seconds;
            }
            return s;
        }

        @Override
        public String toString() {
            if (refused != null) {
                return "not cut: " + refused + (candidates.isEmpty() ? "" : "; candidates " + candidates);
            }
            if (cut.isEmpty()) {
                return "nothing inserted";
            }
            return String.format(Locale.US, "cut %.1f s of %.1f s: %s", cutSeconds(), totalSeconds, cut);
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

    public static Plan analyze(Mp3Stream s, Rules rules) {
        if (s.unsupported != null) {
            return new Plan(Collections.emptyList(), s.unsupported, 0, Collections.emptyList());
        }
        int first = s.infoFrame == 0 ? 1 : 0;
        int n = s.count;
        double[] start = new double[n + 1];
        for (int i = 0; i < n; i++) {
            start[i + 1] = start[i] + (i < first ? 0 : s.seconds(i));
        }
        double total = start[n];
        if (n - first < 2) {
            return new Plan(Collections.emptyList(), "too short", total, Collections.emptyList());
        }

        Map<Integer, Double> byFlags = new HashMap<>();
        for (int i = first; i < n; i++) {
            byFlags.merge(s.header(i) & FLAG_MASK, s.seconds(i), Double::sum);
        }
        int programmeFlags = argmax(byFlags);

        Map<Integer, Double> bitrates = new HashMap<>();
        int changes = 0;
        int last = -1;
        for (int i = first; i < n; i++) {
            if ((s.header(i) & FLAG_MASK) == programmeFlags) {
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
            int h = s.header(i);
            programme[i] = (h & FLAG_MASK) == programmeFlags
                    && (cbrBitrate < 0 || Mp3Stream.bitrateIndex(h) == cbrBitrate);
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
            spans.add(new Span(i, j, start[i], start[j] - start[i]));
            i = j;
        }
        if (spans.isEmpty()) {
            return new Plan(Collections.emptyList(), null, total, spans);
        }
        if (programmeSeconds < rules.minProgrammeShare * total) {
            return new Plan(Collections.emptyList(), String.format(Locale.US,
                    "main fingerprint only %.0f%% of the duration", 100 * programmeSeconds / total), total, spans);
        }
        for (Span x : spans) {
            if (x.seconds < rules.minSpanSeconds || x.seconds > rules.maxSpanSeconds) {
                return new Plan(Collections.emptyList(), "span length out of range: " + x, total, spans);
            }
            if (x.startFrame != first && s.mainDataBegin(x.startFrame) != 0) {
                return new Plan(Collections.emptyList(), "no reservoir reset at span start: " + x, total, spans);
            }
            if (x.endFrame != n && s.mainDataBegin(x.endFrame) != 0 && x.startFrame == first) {
                return new Plan(Collections.emptyList(),
                        "programme after a leading span continues an earlier encode: " + x, total, spans);
            }
        }
        return new Plan(spans, null, total, spans);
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
