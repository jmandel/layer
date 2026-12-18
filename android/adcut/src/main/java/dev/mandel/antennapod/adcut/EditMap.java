package dev.mandel.antennapod.adcut;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Immutable, thread-safe bidirectional timeline mapping between an original (possibly DAI-stitched)
 * media timeline and the virtual ad-free programme timeline, in microseconds.
 * <p>
 * Active spans are sorted, non-overlapping intervals {@code [startUs, endUs)} that are skipped
 * during playback and removed from the reported duration. Individual spans may be marked bypassed
 * (for example, after an Undo or when the listener explicitly rewinds into a skipped ad) without
 * modifying or reloading any underlying media bytes.
 */
public final class EditMap {
    public static final EditMap EMPTY = new EditMap(Collections.emptyList(), Collections.emptyList(), false);

    /** A half-open interval {@code [startUs, endUs)} on the original media timeline. */
    public static final class Span implements Comparable<Span> {
        public final long startUs;
        public final long endUs;
        public final String rule;
        public final boolean provisional;

        public Span(long startUs, long endUs, String rule, boolean provisional) {
            if (startUs < 0 || endUs <= startUs) {
                throw new IllegalArgumentException("invalid span: [" + startUs + ", " + endUs + ")");
            }
            this.startUs = startUs;
            this.endUs = endUs;
            this.rule = rule;
            this.provisional = provisional;
        }

        public long durationUs() {
            return endUs - startUs;
        }

        public long startMs() {
            return startUs / 1000L;
        }

        public long endMs() {
            return endUs / 1000L;
        }

        public long durationMs() {
            return (endUs - startUs) / 1000L;
        }

        public boolean containsUs(long origUs) {
            return origUs >= startUs && origUs < endUs;
        }

        public boolean overlaps(Span other) {
            return startUs < other.endUs && other.startUs < endUs;
        }

        @Override
        public int compareTo(Span o) {
            int c = Long.compare(startUs, o.startUs);
            return c != 0 ? c : Long.compare(endUs, o.endUs);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Span)) {
                return false;
            }
            Span s = (Span) o;
            return startUs == s.startUs && endUs == s.endUs && provisional == s.provisional
                    && Objects.equals(rule, s.rule);
        }

        @Override
        public int hashCode() {
            return Objects.hash(startUs, endUs, rule, provisional);
        }

        @Override
        public String toString() {
            return String.format(Locale.US, "[%.2f-%.2fs%s%s]",
                    startUs / 1e6, endUs / 1e6,
                    rule != null ? " " + rule : "",
                    provisional ? " provisional" : "");
        }
    }

    public final List<Span> allSpans;
    public final List<Span> bypassedSpans;
    public final List<Span> activeSpans;
    public final boolean isFinal;

    private final long[] activeStartUs;
    private final long[] activeEndUs;
    /** {@code cumCutBefore[i]} is the sum of durations of active spans strictly before index {@code i}. */
    private final long[] cumCutBefore;
    private final long totalActiveCutUs;

    private EditMap(List<Span> allSpans, List<Span> bypassedSpans, boolean isFinal) {
        this.allSpans = Collections.unmodifiableList(normalize(allSpans));
        this.bypassedSpans = Collections.unmodifiableList(normalize(bypassedSpans));
        this.isFinal = isFinal;

        List<Span> active = new ArrayList<>();
        for (Span s : this.allSpans) {
            if (!isBypassed(s, this.bypassedSpans)) {
                active.add(s);
            }
        }
        this.activeSpans = Collections.unmodifiableList(active);
        int n = active.size();
        this.activeStartUs = new long[n];
        this.activeEndUs = new long[n];
        this.cumCutBefore = new long[n + 1];
        long cum = 0;
        for (int i = 0; i < n; i++) {
            Span s = active.get(i);
            activeStartUs[i] = s.startUs;
            activeEndUs[i] = s.endUs;
            cumCutBefore[i] = cum;
            cum += s.durationUs();
        }
        cumCutBefore[n] = cum;
        this.totalActiveCutUs = cum;
    }

    public static EditMap of(List<Span> detectedSpans) {
        return of(detectedSpans, Collections.emptyList(), true);
    }

    public static EditMap of(List<Span> detectedSpans, List<Span> bypassedSpans, boolean isFinal) {
        if ((detectedSpans == null || detectedSpans.isEmpty())
                && (bypassedSpans == null || bypassedSpans.isEmpty())
                && !isFinal) {
            return EMPTY;
        }
        return new EditMap(
                detectedSpans != null ? detectedSpans : Collections.emptyList(),
                bypassedSpans != null ? bypassedSpans : Collections.emptyList(),
                isFinal);
    }

    public static EditMap fromPlan(InsertedAudio.Plan plan, boolean isFinal) {
        if (plan == null || plan.cut.isEmpty()) {
            return new EditMap(Collections.emptyList(), Collections.emptyList(), isFinal);
        }
        List<Span> spans = new ArrayList<>(plan.cut.size());
        for (InsertedAudio.Span s : plan.cut) {
            long startUs = Math.round(s.startSeconds * 1_000_000.0);
            long endUs = Math.round((s.startSeconds + s.seconds) * 1_000_000.0);
            if (endUs > startUs) {
                spans.add(new Span(startUs, endUs, plan.rule, !isFinal));
            }
        }
        return new EditMap(spans, Collections.emptyList(), isFinal);
    }

    public boolean isEmpty() {
        return activeSpans.isEmpty();
    }

    public long totalCutUs() {
        return totalActiveCutUs;
    }

    public long totalCutMs() {
        return totalActiveCutUs / 1000L;
    }

    /**
     * Maps an original timeline timestamp (us) to the virtual ad-free timeline (us).
     * Points inside an active cut span collapse to the virtual position where the span was excised.
     */
    public long origToVirtualUs(long origUs) {
        if (origUs <= 0 || activeStartUs.length == 0) {
            return Math.max(0, origUs);
        }
        int idx = upperBound(activeStartUs, origUs) - 1;
        if (idx < 0) {
            return origUs;
        }
        if (origUs < activeEndUs[idx]) {
            return activeStartUs[idx] - cumCutBefore[idx];
        }
        return origUs - cumCutBefore[idx + 1];
    }

    /**
     * Maps a virtual ad-free timeline timestamp (us) back to the original timeline (us).
     * Guarantees the result is never strictly inside an active cut span: if a cut sits right at
     * {@code virtualUs} (including a pre-roll at 0), this maps to that span's {@code endUs}.
     */
    public long virtualToOrigUs(long virtualUs) {
        if (virtualUs < 0) {
            return 0;
        }
        int n = activeStartUs.length;
        if (n == 0) {
            return virtualUs;
        }
        // Virtual start of active span i is activeStartUs[i] - cumCutBefore[i].
        // Find the count k of active spans whose virtual start <= virtualUs.
        int lo = 0;
        int hi = n;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            long vStart = activeStartUs[mid] - cumCutBefore[mid];
            if (vStart <= virtualUs) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return virtualUs + cumCutBefore[lo];
    }

    /** Virtual ad-free duration (us) corresponding to an original duration (us). */
    public long virtualDurationUs(long origDurationUs) {
        if (origDurationUs <= 0) {
            return origDurationUs;
        }
        return origToVirtualUs(origDurationUs);
    }

    public long origToVirtualMs(long origMs) {
        if (origMs <= 0) {
            return Math.max(0, origMs);
        }
        return origToVirtualUs(origMs * 1000L) / 1000L;
    }

    public long virtualToOrigMs(long virtualMs) {
        if (virtualMs < 0) {
            return 0;
        }
        return virtualToOrigUs(virtualMs * 1000L) / 1000L;
    }

    public long virtualDurationMs(long origDurationMs) {
        if (origDurationMs <= 0) {
            return origDurationMs;
        }
        return virtualDurationUs(origDurationMs * 1000L) / 1000L;
    }

    /** Active cut span containing {@code origUs} ({@code startUs <= origUs < endUs}), or null. */
    public Span spanContainingUs(long origUs) {
        if (origUs < 0 || activeStartUs.length == 0) {
            return null;
        }
        int idx = upperBound(activeStartUs, origUs) - 1;
        if (idx >= 0 && origUs < activeEndUs[idx]) {
            return activeSpans.get(idx);
        }
        return null;
    }

    /** Any detected span (active or bypassed) containing {@code origUs}, or null. */
    public Span anySpanContainingUs(long origUs) {
        for (Span s : allSpans) {
            if (s.containsUs(origUs)) {
                return s;
            }
            if (s.startUs > origUs) {
                break;
            }
        }
        return null;
    }

    /** First active cut span with {@code startUs >= origUs}, or null if none remains. */
    public Span nextActiveSpanAfterUs(long origUs) {
        if (activeStartUs.length == 0) {
            return null;
        }
        int idx = lowerBound(activeStartUs, Math.max(0, origUs));
        return idx < activeSpans.size() ? activeSpans.get(idx) : null;
    }

    /** Returns a new EditMap with {@code span} marked bypassed (for Undo / rewind-into-ad). */
    public EditMap withBypassed(Span span) {
        if (span == null) {
            return this;
        }
        List<Span> next = new ArrayList<>(bypassedSpans.size() + 1);
        next.addAll(bypassedSpans);
        next.add(new Span(span.startUs, span.endUs, null, false));
        return new EditMap(allSpans, next, isFinal);
    }

    /** Returns a new EditMap with newly detected spans while preserving existing user bypasses. */
    public EditMap withDetectedSpans(List<Span> newSpans, boolean nextFinal) {
        return new EditMap(newSpans != null ? newSpans : Collections.emptyList(), bypassedSpans, nextFinal);
    }

    /** Compact JSON serialization for sidecar persistence (no external dependencies). */
    public String toJson() {
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"v\":1,\"final\":").append(isFinal).append(",\"spans\":[");
        for (int i = 0; i < allSpans.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            Span s = allSpans.get(i);
            sb.append('[').append(s.startUs).append(',').append(s.endUs).append(',');
            if (s.rule == null) {
                sb.append("null");
            } else {
                appendJsonString(sb, s.rule);
            }
            sb.append(',').append(s.provisional).append(']');
        }
        sb.append("],\"bypassed\":[");
        for (int i = 0; i < bypassedSpans.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            Span s = bypassedSpans.get(i);
            sb.append('[').append(s.startUs).append(',').append(s.endUs).append(']');
        }
        sb.append("]}");
        return sb.toString();
    }

    public static EditMap fromJson(String json) {
        if (json == null || json.isEmpty()) {
            return EMPTY;
        }
        JsonReader r = new JsonReader(json);
        r.expect('{');
        boolean fin = true;
        List<Span> spans = new ArrayList<>();
        List<Span> bypassed = new ArrayList<>();
        while (r.peek() != '}') {
            String key = r.readString();
            r.expect(':');
            if ("v".equals(key)) {
                r.readLong();
            } else if ("final".equals(key)) {
                fin = r.readBoolean();
            } else if ("spans".equals(key)) {
                r.expect('[');
                while (r.peek() != ']') {
                    r.expect('[');
                    long start = r.readLong();
                    r.expect(',');
                    long end = r.readLong();
                    r.expect(',');
                    String rule = r.readNullableString();
                    r.expect(',');
                    boolean prov = r.readBoolean();
                    r.expect(']');
                    if (start >= 0 && end > start) {
                        spans.add(new Span(start, end, rule, prov));
                    }
                    if (r.peek() == ',') {
                        r.expect(',');
                    }
                }
                r.expect(']');
            } else if ("bypassed".equals(key)) {
                r.expect('[');
                while (r.peek() != ']') {
                    r.expect('[');
                    long start = r.readLong();
                    r.expect(',');
                    long end = r.readLong();
                    r.expect(']');
                    if (start >= 0 && end > start) {
                        bypassed.add(new Span(start, end, null, false));
                    }
                    if (r.peek() == ',') {
                        r.expect(',');
                    }
                }
                r.expect(']');
            } else {
                throw new IllegalArgumentException("unknown key: " + key);
            }
            if (r.peek() == ',') {
                r.expect(',');
            }
        }
        r.expect('}');
        return new EditMap(spans, bypassed, fin);
    }

    private static List<Span> normalize(List<Span> in) {
        if (in == null || in.isEmpty()) {
            return Collections.emptyList();
        }
        List<Span> sorted = new ArrayList<>(in);
        Collections.sort(sorted);
        List<Span> merged = new ArrayList<>(sorted.size());
        for (Span s : sorted) {
            if (merged.isEmpty()) {
                merged.add(s);
            } else {
                Span last = merged.get(merged.size() - 1);
                if (s.startUs <= last.endUs) {
                    long end = Math.max(last.endUs, s.endUs);
                    String rule = last.rule != null ? last.rule : s.rule;
                    merged.set(merged.size() - 1,
                            new Span(last.startUs, end, rule, last.provisional || s.provisional));
                } else {
                    merged.add(s);
                }
            }
        }
        return merged;
    }

    private static boolean isBypassed(Span span, List<Span> bypassed) {
        for (Span b : bypassed) {
            if (span.overlaps(b)) {
                return true;
            }
            if (b.startUs >= span.endUs) {
                break;
            }
        }
        return false;
    }

    private static int lowerBound(long[] a, long key) {
        int lo = 0;
        int hi = a.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (a[mid] < key) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static int upperBound(long[] a, long key) {
        int lo = 0;
        int hi = a.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (a[mid] <= key) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    private static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\t') {
                sb.append("\\t");
            } else {
                sb.append(c);
            }
        }
        sb.append('"');
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof EditMap)) {
            return false;
        }
        EditMap other = (EditMap) o;
        return isFinal == other.isFinal && allSpans.equals(other.allSpans)
                && bypassedSpans.equals(other.bypassedSpans);
    }

    @Override
    public int hashCode() {
        return Objects.hash(allSpans, bypassedSpans, isFinal);
    }

    @Override
    public String toString() {
        return "EditMap{active=" + activeSpans + ", bypassed=" + bypassedSpans + ", final=" + isFinal + "}";
    }

    private static final class JsonReader {
        private final String s;
        private int p;

        JsonReader(String s) {
            this.s = s;
        }

        private void skipWs() {
            while (p < s.length() && Character.isWhitespace(s.charAt(p))) {
                p++;
            }
        }

        char peek() {
            skipWs();
            if (p >= s.length()) {
                throw new IllegalArgumentException("unexpected EOF");
            }
            return s.charAt(p);
        }

        void expect(char c) {
            skipWs();
            if (p >= s.length() || s.charAt(p) != c) {
                throw new IllegalArgumentException("expected '" + c + "' at " + p);
            }
            p++;
        }

        long readLong() {
            skipWs();
            int start = p;
            if (p < s.length() && s.charAt(p) == '-') {
                p++;
            }
            while (p < s.length() && Character.isDigit(s.charAt(p))) {
                p++;
            }
            if (p == start) {
                throw new IllegalArgumentException("expected integer at " + p);
            }
            return Long.parseLong(s.substring(start, p));
        }

        boolean readBoolean() {
            skipWs();
            if (s.startsWith("true", p)) {
                p += 4;
                return true;
            }
            if (s.startsWith("false", p)) {
                p += 5;
                return false;
            }
            throw new IllegalArgumentException("expected boolean at " + p);
        }

        String readNullableString() {
            skipWs();
            if (s.startsWith("null", p)) {
                p += 4;
                return null;
            }
            return readString();
        }

        String readString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (p < s.length()) {
                char c = s.charAt(p++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (p >= s.length()) {
                        throw new IllegalArgumentException("unterminated escape");
                    }
                    char e = s.charAt(p++);
                    if (e == 'n') {
                        sb.append('\n');
                    } else if (e == 'r') {
                        sb.append('\r');
                    } else if (e == 't') {
                        sb.append('\t');
                    } else {
                        sb.append(e);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }
    }
}
