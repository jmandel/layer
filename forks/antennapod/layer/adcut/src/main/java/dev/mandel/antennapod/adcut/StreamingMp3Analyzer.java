package dev.mandel.antennapod.adcut;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Incremental MP3 frame parser and streaming inserted-audio detector.
 * <p>
 * Accepts arbitrary byte chunks via {@link #append(byte[], int, int)} without buffering the full
 * file in memory or waiting for EOF. As frames arrive it populates an {@link Mp3FrameIndex} (for
 * exact VBR/CBR seeking) and runs Rules 1–3 incrementally against an early total-duration estimate
 * (from Xing/Info or {@code Content-Length / bitrate}), emitting provisional {@link EditMap}
 * updates and retracting them cleanly if a later guardrail trips. On {@link #finish()} it runs the
 * exact full-file {@link InsertedAudio#analyze} for 100% parity with offline downloads.
 */
public final class StreamingMp3Analyzer {
    public interface Listener {
        void onEditMapChanged(EditMap editMap, InsertedAudio.Plan plan);
    }

    /** Outcome of probing the start of the stream for a possible pre-roll ad. */
    public enum PreRollProbe {
        /** Not enough audio frames parsed yet (< ~1 s). */
        UNKNOWN,
        /** Stream start looks clean (bit reservoir active, duration matches feed): start immediately. */
        LIKELY_CLEAN,
        /** Stream start looks like a pre-roll candidate (mdb=0 run or file longer than feed). */
        LIKELY_PREROLL,
        /** Pre-roll already detected and ended, or confirmed absent, or stream unsupported/finished. */
        RESOLVED
    }

    static final int MAX_TAG = 32 << 20;
    private static final int FIRST_SYNC_SEARCH = 65536;
    private static final int CHAIN_LOOKAHEAD = 3 * 1441 + 4;
    private static final double EVAL_STEP_PREROLL_SECONDS = 1.5;
    private static final double EVAL_STEP_STEADY_SECONDS = 5.0;
    /** Minimum opening-sting length (seconds) before a reservoir-free run to release Stage 2 early. */
    static final double MIN_OPENING_STING_SECONDS = 2.0;
    /** Maximum timestamp (seconds) where an opening sting may end and hand off to a pre-roll. */
    static final double MAX_OPENING_STING_SECONDS = 15.0;
    /** Provisional Rule 3 dominant-segment length during streaming (full 300 s enforced on finish()). */
    static final double PROVISIONAL_PROGRAMME_PIECE_SECONDS = 120.0;

    private enum Stage { ID3, SYNC_FIRST, FRAMES, DONE }

    private final InsertedAudio.Rules rules;
    private final long contentLengthBytes;
    private final boolean allowTimeDependentId3;
    private final boolean incremental;
    private final Listener listener;
    private final Mp3FrameIndex index = new Mp3FrameIndex();

    private Stage stage = Stage.ID3;
    private byte[] buf = new byte[8192];
    private int bufLen;
    private long bufBase;

    private int id3Size = -1;
    private String timeDependentId3;
    private String unsupported;

    private int audioStart;
    private int audioEnd;
    private long junkBytes;
    private int xingFrames = -1;
    private int firstFrameHeader;

    private double estimatedTotalSeconds;
    private double lastEvalSeconds;
    private double firstResetSeconds = -1;
    private boolean leadingSegmentConfirmedProgramme;
    private boolean finished;

    private EditMap editMap = EditMap.EMPTY;
    private InsertedAudio.Plan plan;
    private PreRollProbe preRollProbe = PreRollProbe.UNKNOWN;

    public StreamingMp3Analyzer(InsertedAudio.Rules rules, long contentLengthBytes,
                                boolean allowTimeDependentId3, Listener listener) {
        this(rules, contentLengthBytes, allowTimeDependentId3, true, listener);
    }

    public StreamingMp3Analyzer(InsertedAudio.Rules rules, long contentLengthBytes,
                                boolean allowTimeDependentId3, boolean incremental, Listener listener) {
        this.rules = rules != null ? rules : new InsertedAudio.Rules();
        this.contentLengthBytes = contentLengthBytes;
        this.allowTimeDependentId3 = allowTimeDependentId3;
        this.incremental = incremental;
        this.listener = listener;
    }

    public StreamingMp3Analyzer(InsertedAudio.Rules rules, long contentLengthBytes,
                                boolean allowTimeDependentId3) {
        this(rules, contentLengthBytes, allowTimeDependentId3, true, null);
    }

    public Mp3FrameIndex frameIndex() {
        return index;
    }

    public synchronized EditMap editMap() {
        return editMap;
    }

    public synchronized InsertedAudio.Plan plan() {
        return plan;
    }

    public synchronized String unsupported() {
        return unsupported;
    }

    public synchronized boolean isFinished() {
        return finished;
    }

    public synchronized boolean isMp3Confirmed() {
        return unsupported == null && index.count() > 0;
    }

    public synchronized String timeDependentId3Frame() {
        return timeDependentId3;
    }

    public synchronized double estimatedTotalSeconds() {
        return Math.max(index.durationSeconds(), estimatedTotalSeconds);
    }

    public synchronized long estimatedTotalDurationUs() {
        return Math.round(estimatedTotalSeconds() * 1_000_000.0);
    }

    public synchronized PreRollProbe preRollProbe() {
        return preRollProbe;
    }

    /** Marks a span bypassed (e.g. Undo / rewind-into-ad); preserved across subsequent updates. */
    public synchronized EditMap bypassSpan(EditMap.Span span) {
        EditMap next = editMap.withBypassed(span);
        if (!next.equals(editMap)) {
            editMap = next;
            notifyListener(next, plan);
        }
        return editMap;
    }

    /** Feeds the next contiguous chunk of bytes from the stream. */
    public void append(byte[] data, int off, int len) {
        if (len <= 0) {
            return;
        }
        EditMap changedMap = null;
        InsertedAudio.Plan changedPlan = null;
        synchronized (this) {
            if (finished || stage == Stage.DONE) {
                return;
            }
            appendToBuf(data, off, len);
            process(false);
            if (shouldEvaluateIncremental()) {
                lastEvalSeconds = index.durationSeconds();
                EditMap prev = editMap;
                evaluateIncremental();
                if (!editMap.equals(prev)) {
                    changedMap = editMap;
                    changedPlan = plan;
                }
            }
            updatePreRollProbe();
        }
        if (changedMap != null) {
            notifyListener(changedMap, changedPlan);
        }
    }

    /** Signals EOF; flushes remaining frames and runs the exact full-file verdict. */
    public InsertedAudio.Plan finish() {
        EditMap changedMap = null;
        InsertedAudio.Plan finalPlan;
        synchronized (this) {
            if (finished) {
                return plan;
            }
            finished = true;
            if (stage != Stage.DONE) {
                process(true);
            }
            stage = Stage.DONE;
            buf = new byte[0];
            bufLen = 0;

            EditMap prev = editMap;
            if (unsupported != null) {
                plan = new InsertedAudio.Plan(Collections.emptyList(), unsupported, 0, Collections.emptyList());
                editMap = editMap.withDetectedSpans(Collections.emptyList(), true);
            } else if (!allowTimeDependentId3 && timeDependentId3 != null) {
                plan = new InsertedAudio.Plan(Collections.emptyList(),
                        "ID3 tag has " + timeDependentId3 + " (times would shift)", 0, Collections.emptyList());
                editMap = editMap.withDetectedSpans(Collections.emptyList(), true);
            } else {
                Mp3Stream s = toMp3Stream();
                plan = InsertedAudio.analyze(s, rules);
                estimatedTotalSeconds = plan.totalSeconds;
                List<EditMap.Span> finalSpans = toEditSpans(plan, false);
                editMap = editMap.withDetectedSpans(finalSpans, true);
            }
            preRollProbe = PreRollProbe.RESOLVED;
            if (!editMap.equals(prev)) {
                changedMap = editMap;
            }
            finalPlan = plan;
        }
        if (changedMap != null) {
            notifyListener(changedMap, finalPlan);
        }
        return finalPlan;
    }

    /**
     * Flushes any trailing buffered frames into {@link #frameIndex()} without running full-file
     * {@link InsertedAudio#analyze}. Used when rebuilding the frame index lazily from a cached
     * file whose final {@link EditMap} was already loaded from its sidecar.
     */
    public synchronized void finishIndexOnly() {
        if (finished) {
            return;
        }
        finished = true;
        if (stage != Stage.DONE) {
            process(true);
        }
        stage = Stage.DONE;
        buf = new byte[0];
        bufLen = 0;
        preRollProbe = PreRollProbe.RESOLVED;
    }

    public synchronized Mp3Stream toMp3Stream() {
        if (unsupported != null) {
            return Mp3Stream.unsupported(unsupported);
        }
        return index.toMp3Stream(audioStart, audioEnd, junkBytes);
    }

    private void notifyListener(EditMap map, InsertedAudio.Plan p) {
        if (listener != null) {
            listener.onEditMapChanged(map, p);
        }
    }

    private void appendToBuf(byte[] data, int off, int len) {
        if (bufLen + len > buf.length) {
            int nextCap = Math.max(bufLen + len, buf.length * 2);
            byte[] next = new byte[nextCap];
            System.arraycopy(buf, 0, next, 0, bufLen);
            buf = next;
        }
        System.arraycopy(data, off, buf, bufLen, len);
        bufLen += len;
    }

    private void discardBuf(int count) {
        if (count <= 0) {
            return;
        }
        int rem = bufLen - count;
        if (rem > 0) {
            System.arraycopy(buf, count, buf, 0, rem);
        }
        bufLen = rem;
        bufBase += count;
    }

    private void fail(String why) {
        unsupported = why;
        stage = Stage.DONE;
        preRollProbe = PreRollProbe.RESOLVED;
    }

    private void process(boolean eof) {
        if (stage == Stage.ID3) {
            if (id3Size < 0) {
                if (bufLen < 10) {
                    if (eof) {
                        id3Size = 0;
                        audioStart = 0;
                        stage = Stage.SYNC_FIRST;
                    } else {
                        return;
                    }
                } else {
                    ByteBuffer head = ByteBuffer.wrap(buf, 0, 10);
                    id3Size = Mp3Stream.id3v2Size(head);
                    if (id3Size > MAX_TAG) {
                        fail("ID3 tag too large");
                        return;
                    }
                    if (id3Size == 0) {
                        audioStart = 0;
                        stage = Stage.SYNC_FIRST;
                    }
                }
            }
            if (stage == Stage.ID3) {
                if (bufLen < id3Size) {
                    if (eof) {
                        fail("ID3 tag larger than file");
                    }
                    return;
                }
                ByteBuffer tagBuf = ByteBuffer.wrap(buf, 0, id3Size);
                timeDependentId3 = Id3.timeDependentFrame(tagBuf);
                audioStart = id3Size;
                discardBuf(id3Size);
                stage = Stage.SYNC_FIRST;
            }
        }

        if (stage == Stage.SYNC_FIRST) {
            long searched = bufBase - audioStart;
            int searchLimit = (int) Math.min(bufLen - 4, FIRST_SYNC_SEARCH - searched);
            ByteBuffer bb = ByteBuffer.wrap(buf, 0, bufLen);
            int p = 0;
            while (p < searchLimit) {
                if (!eof && bufLen - p < CHAIN_LOOKAHEAD) {
                    break;
                }
                if ((buf[p] & 0xFF) == 0xFF) {
                    int h = headerAt(bb, p, bufLen);
                    int c = Mp3Stream.check(h);
                    if (c == 2 && Mp3Stream.chainOfAny(bb, p)) {
                        fail(Mp3Stream.layerBits(h) != 1 ? "not Layer III" : "free-format bitrate");
                        return;
                    }
                    if (c == 0 && chainAt(bb, p, bufLen)) {
                        discardBuf(p);
                        audioEnd = (int) bufBase;
                        stage = Stage.FRAMES;
                        break;
                    }
                }
                p++;
            }
            if (stage == Stage.SYNC_FIRST) {
                discardBuf(p);
                if (eof || (bufBase - audioStart) >= FIRST_SYNC_SEARCH) {
                    fail("no MPEG audio frames");
                }
                return;
            }
        }

        if (stage == Stage.FRAMES) {
            parseFrames(eof);
        }
    }

    private void parseFrames(boolean eof) {
        ByteBuffer bb = ByteBuffer.wrap(buf, 0, bufLen);
        int pos = 0;
        while (pos + 4 <= bufLen) {
            int h = headerAt(bb, pos, bufLen);
            int c = Mp3Stream.check(h);
            if (c == 2) {
                fail("mixed layers or free-format frames");
                return;
            }
            if (c == 0) {
                int len = Mp3Stream.frameLength(h);
                if (pos + len > bufLen) {
                    break; // truncated or straddling chunk boundary
                }
                long absPos = bufBase + pos;
                if (absPos + len > Integer.MAX_VALUE) {
                    fail("file too large");
                    return;
                }
                boolean isInfo = false;
                if (index.count() == 0) {
                    firstFrameHeader = h;
                    if (XingTag.isInfoFrame(bb, pos, h, len)) {
                        isInfo = true;
                        xingFrames = XingTag.frameCount(bb, pos, h, len);
                        if (xingFrames > 0) {
                            estimatedTotalSeconds = xingFrames
                                    * (Mp3Stream.samplesOf(h) / (double) Mp3Stream.sampleRateOf(h));
                        }
                    } else if (XingTag.isVbriFrame(bb, pos, len)) {
                        fail("VBRI header");
                        return;
                    }
                }
                int s = pos + Mp3Stream.sideInfoOffset(h);
                int mdb = 0;
                if (s + 2 <= bufLen) {
                    int v = ((buf[s] & 0xFF) << 8) | (buf[s + 1] & 0xFF);
                    mdb = Mp3Stream.isMpeg1(h) ? v >>> 7 : v >>> 8;
                }
                int dataBytes = 0;
                if (s + Mp3Stream.sideInfoLength(h) <= bufLen) {
                    dataBytes = (Mp3Stream.mainDataBits(bb, s, h) + 7) / 8;
                }
                boolean hasFill = Mp3Stream.hasFiller(bb, pos + 4, pos + len);
                index.append((int) absPos, len, h, mdb, dataBytes, hasFill, isInfo);
                if (!isInfo && mdb == 0 && firstResetSeconds < 0) {
                    int idx = index.count() - 1;
                    if (idx > index.firstAudioIndex()) {
                        double sec = index.startSecondsAt(idx);
                        if (sec >= rules.minResetSegmentSeconds) {
                            firstResetSeconds = sec;
                        }
                    }
                }
                pos += len;
                audioEnd = (int) (bufBase + pos);
            } else {
                // Resync over junk (mid-stream tag or padding)
                int next = findResync(bb, pos + 1, bufLen, eof);
                if (next >= 0) {
                    junkBytes += (next - pos);
                    pos = next;
                } else {
                    if (eof) {
                        pos = bufLen;
                    } else {
                        // Discard scanned junk except CHAIN_LOOKAHEAD tail
                        int keepFrom = Math.max(pos, bufLen - CHAIN_LOOKAHEAD);
                        junkBytes += (keepFrom - pos);
                        pos = keepFrom;
                    }
                    break;
                }
            }
        }
        discardBuf(pos);
        updateEstimatedDuration();
    }

    private void updateEstimatedDuration() {
        if (xingFrames > 0 && firstFrameHeader != 0) {
            return;
        }
        if (contentLengthBytes > audioStart) {
            double avgBps = index.averageBitrateBps();
            if (avgBps > 0) {
                estimatedTotalSeconds = ((contentLengthBytes - audioStart) * 8.0) / avgBps;
            }
        }
    }

    private static int headerAt(ByteBuffer b, int pos, int limit) {
        if (pos < 0 || pos + 4 > limit) {
            return 0;
        }
        return b.getInt(pos);
    }

    private static boolean chainAt(ByteBuffer b, int pos, int limit) {
        int p = pos;
        for (int k = 0; k < 3; k++) {
            int h = headerAt(b, p, limit);
            if (Mp3Stream.check(h) != 0) {
                return false;
            }
            p += Mp3Stream.frameLength(h);
            if (k < 2 && p + 4 > limit) {
                return false;
            }
        }
        return true;
    }

    private static int findResync(ByteBuffer b, int from, int limit, boolean eof) {
        int scanEnd = eof ? limit - 4 : limit - CHAIN_LOOKAHEAD;
        for (int p = from; p <= scanEnd; p++) {
            if ((b.get(p) & 0xFF) == 0xFF && chainAt(b, p, limit)) {
                return p;
            }
        }
        return -1;
    }

    private boolean shouldEvaluateIncremental() {
        if (!incremental || unsupported != null || (!allowTimeDependentId3 && timeDependentId3 != null)) {
            return false;
        }
        double step = preRollProbe == PreRollProbe.LIKELY_PREROLL
                ? EVAL_STEP_PREROLL_SECONDS : EVAL_STEP_STEADY_SECONDS;
        return index.durationSeconds() - lastEvalSeconds >= step;
    }

    private void updatePreRollProbe() {
        if (preRollProbe == PreRollProbe.RESOLVED) {
            return;
        }
        if (unsupported != null) {
            preRollProbe = PreRollProbe.RESOLVED;
            return;
        }
        int first = index.firstAudioIndex();
        int n = index.count();
        if (n - first < 38) { // ~1.0 s at 44.1 kHz
            return;
        }
        // If an active span near the start is already confirmed (allowing for short network stings
        // such as Omny/iHeart's 4.36 s opener), pre-roll is resolved!
        if (!editMap.activeSpans.isEmpty() && editMap.activeSpans.get(0).startUs <= 15_000_000L) {
            preRollProbe = PreRollProbe.RESOLVED;
            return;
        }
        // Check first ~1 s for reservoir-free pre-roll (Rule 1 Omny)
        int checkCount = Math.min(n - first, 40);
        int zeros = 0;
        for (int i = first; i < first + checkCount; i++) {
            if (index.mainDataBeginAt(i) == 0) {
                zeros++;
            }
        }
        boolean reservoirFreeLead = zeros >= 0.90 * checkCount;
        boolean longerThanFeed = rules.expectedSeconds > 0
                && estimatedTotalSeconds > rules.expectedSeconds + 15.0;
        if (reservoirFreeLead || longerThanFeed) {
            // If frames 0..38 are reservoir-active and a reservoir-free (mdb == 0) run starts
            // after >= 2 s (e.g. Omny/iHeart's 4.36 s opening sting), release Stage 2 immediately
            // so the sting plays right away while the background fetcher resolves the pre-roll.
            if (!reservoirFreeLead && hasReservoirFreeRunAfterOpeningSting(first, n)) {
                preRollProbe = PreRollProbe.LIKELY_CLEAN;
                return;
            }
            // If we have parsed past maxSpanSeconds (300 s) with zero mdb == 0 resets after frame 0,
            // or Rule 3 already confirmed segment 0 matches the dominant programme segment (e.g.
            // post-roll-only Megaphone episodes), no pre-roll exists — resolve immediately!
            if (!reservoirFreeLead && (leadingSegmentConfirmedProgramme
                    || (index.durationSeconds() > rules.maxSpanSeconds
                        && (firstResetSeconds < 0 || firstResetSeconds > rules.maxSpanSeconds)))) {
                preRollProbe = PreRollProbe.RESOLVED;
                return;
            }
            preRollProbe = PreRollProbe.LIKELY_PREROLL;
            // Rule 3 needs pre-roll (up to maxSpanSeconds) + provisional programmePieceSeconds before
            // confirming a leading cut; don't mark RESOLVED prematurely while fast bytes are arriving.
            double provisionalPiece = Math.min(rules.programmePieceSeconds, PROVISIONAL_PROGRAMME_PIECE_SECONDS);
            double noPreRollCeiling = rules.maxSpanSeconds + provisionalPiece + 30.0;
            if (index.durationSeconds() > noPreRollCeiling) {
                preRollProbe = PreRollProbe.RESOLVED;
            }
        } else {
            preRollProbe = PreRollProbe.LIKELY_CLEAN;
        }
    }

    /**
     * True when a reservoir-free ({@code mdb == 0}) run of at least {@link InsertedAudio.Rules#minReservoirFreeRunSeconds}
     * starts between {@value #MIN_OPENING_STING_SECONDS} s and {@value #MAX_OPENING_STING_SECONDS} s
     * (after a reservoir-active opening sting). Bounded O(1) scan of the first ~17 s of frames.
     */
    private boolean hasReservoirFreeRunAfterOpeningSting(int first, int n) {
        if (index.durationSeconds() < MIN_OPENING_STING_SECONDS + rules.minReservoirFreeRunSeconds) {
            return false;
        }
        int i = first;
        while (i < n) {
            double startSec = index.startSecondsAt(i);
            if (startSec > MAX_OPENING_STING_SECONDS) {
                break;
            }
            if (index.mainDataBeginAt(i) != 0) {
                i++;
                continue;
            }
            int a = i;
            int flags = flagsAt(a);
            int zeros = 0;
            int b = a;
            int k = a;
            while (k < n && flagsAt(k) == flags) {
                if (index.mainDataBeginAt(k) == 0) {
                    zeros++;
                    b = k + 1;
                } else if (k - b >= 2) {
                    break;
                }
                if (startSec >= MIN_OPENING_STING_SECONDS
                        && index.startSecondsAt(b) - startSec >= rules.minReservoirFreeRunSeconds
                        && zeros >= 0.90 * (b - a)) {
                    return true;
                }
                k++;
            }
            i = Math.max(b, a + 1);
        }
        return false;
    }

    // --- Incremental rules (1: reservoir-free, 2: header fingerprint, 3: reset-bounded pre-roll) ---

    private void evaluateIncremental() {
        double parsedSec = index.durationSeconds();
        double effectiveTotal = Math.max(parsedSec, estimatedTotalSeconds);
        int first = index.firstAudioIndex();
        int n = index.count();
        if (n - first < 50 || effectiveTotal <= 0) {
            return;
        }

        List<EditMap.Span> detected = tryIncrementalReservoirFree(first, n, effectiveTotal);
        String winningRule = InsertedAudio.RESERVOIR;
        if (detected == null) {
            detected = tryIncrementalFingerprint(first, n, parsedSec, effectiveTotal);
            winningRule = InsertedAudio.FINGERPRINT;
        }
        if (detected == null) {
            detected = tryIncrementalResetPreRoll(first, n, effectiveTotal);
            winningRule = InsertedAudio.RESETS;
        }

        if (detected != null && !detected.isEmpty()) {
            editMap = editMap.withDetectedSpans(detected, false);
            plan = new InsertedAudio.Plan(
                    toAudioSpans(detected), null, effectiveTotal, toAudioSpans(detected), winningRule);
        } else if (!editMap.allSpans.isEmpty()) {
            // Retract provisional spans if a guardrail tripped on new data
            editMap = editMap.withDetectedSpans(Collections.emptyList(), false);
            plan = new InsertedAudio.Plan(Collections.emptyList(), "retracted provisional spans",
                    effectiveTotal, Collections.emptyList(), null);
        }
    }

    private List<EditMap.Span> tryIncrementalReservoirFree(int first, int n, double effectiveTotal) {
        // Require ~1 s trailing margin after any run so boundaries are closed and finalized.
        int closedLimit = n - 40;
        if (closedLimit <= first) {
            return null;
        }
        List<int[]> runs = new ArrayList<>();
        int openFrom = closedLimit;
        int i = first;
        while (i < n) {
            if (index.mainDataBeginAt(i) != 0) {
                i++;
                continue;
            }
            int a = i;
            int flags = flagsAt(a);
            int zeros = 0;
            int b = a;
            int k = a;
            while (k < n && flagsAt(k) == flags) {
                if (index.mainDataBeginAt(k) == 0) {
                    zeros++;
                    b = k + 1;
                } else if (k - b >= 2) {
                    break;
                }
                k++;
            }
            // Only consider closed runs (at least 40 frames of post-run audio available)
            if (b <= closedLimit) {
                int inRun = b - a;
                double runSec = index.startSecondsAt(b) - index.startSecondsAt(a);
                if (inRun > 0 && zeros >= rules.reservoirFreeShare * inRun
                        && runSec >= rules.minReservoirFreeRunSeconds) {
                    if (b < n && b - 1 > a && flagsAt(b) == flags
                            && index.spareBytesAt(b - 1) == index.mainDataBeginAt(b)) {
                        b--;
                    }
                    runs.add(new int[] {a, b});
                }
            } else if (index.startSecondsAt(b) - index.startSecondsAt(a) <= rules.maxCleanSpanSeconds) {
                openFrom = Math.min(openFrom, a);
            }
            i = Math.max(b, a + 1);
        }
        if (runs.isEmpty()) {
            return null;
        }
        // Merge contiguous runs
        List<int[]> merged = new ArrayList<>();
        int inRuns = 0;
        for (int[] r : runs) {
            inRuns += r[1] - r[0];
            if (!merged.isEmpty() && merged.get(merged.size() - 1)[1] == r[0]) {
                merged.get(merged.size() - 1)[1] = r[1];
            } else {
                merged.add(new int[] {r[0], r[1]});
            }
        }
        // Check outside resets across closed prefix [first, closedLimit)
        int outsideZeros = 0;
        for (int k = first + 1; k < openFrom; k++) {
            if (index.mainDataBeginAt(k) == 0) {
                outsideZeros++;
            }
        }
        for (int[] r : runs) {
            for (int k = r[0]; k < r[1] && k < closedLimit; k++) {
                if (index.mainDataBeginAt(k) == 0) {
                    outsideZeros--;
                }
            }
        }
        int progFrames = (openFrom - first) - inRuns;
        // Require at least ~15 s of programme frames to confirm programme uses the bit reservoir
        if (progFrames < 500) {
            return null;
        }
        double allowedZeros = Math.max(2.0, rules.maxProgrammeResetShare * progFrames);
        if (outsideZeros > allowedZeros) {
            return null;
        }
        return validateProvisionalSpans(merged, rules.maxCleanSpanSeconds, effectiveTotal, InsertedAudio.RESERVOIR);
    }

    private List<EditMap.Span> tryIncrementalFingerprint(int first, int n, double parsedSec, double effectiveTotal) {
        if (parsedSec < 60.0) {
            return null;
        }
        int closedLimit = n - 12;
        if (closedLimit <= first) {
            return null;
        }
        Map<Integer, Double> byFlags = new HashMap<>();
        for (int i = first; i < n; i++) {
            double dur = index.startSecondsAt(i + 1) - index.startSecondsAt(i);
            byFlags.merge(flagsAt(i), dur, Double::sum);
        }
        int progFlags = argmax(byFlags);
        double progFlagSec = byFlags.getOrDefault(progFlags, 0.0);
        // Require the dominant fingerprint to hold >50% of the parsed prefix (and >=60 s);
        // validateProvisionalSpans enforces minProgrammeShare against effectiveTotal.
        if (progFlagSec < 60.0 || progFlagSec <= 0.50 * parsedSec) {
            return null;
        }

        Map<Integer, Double> bitrates = new HashMap<>();
        int changes = 0;
        int last = -1;
        for (int i = first; i < n; i++) {
            if (flagsAt(i) == progFlags) {
                int bi = Mp3Stream.bitrateIndex(index.headerAt(i));
                double dur = index.startSecondsAt(i + 1) - index.startSecondsAt(i);
                bitrates.merge(bi, dur, Double::sum);
                if (last >= 0 && bi != last) {
                    changes++;
                }
                last = bi;
            }
        }
        int cbrBitrate = changes <= rules.maxCbrBitrateChanges ? argmax(bitrates) : -1;

        List<int[]> spans = new ArrayList<>();
        int i = first;
        while (i < closedLimit) {
            if (isProgFingerprint(i, progFlags, cbrBitrate)) {
                i++;
                continue;
            }
            int j = i;
            while (j < n && !isProgFingerprint(j, progFlags, cbrBitrate)) {
                j++;
            }
            if (j <= closedLimit) {
                if (i != first && index.mainDataBeginAt(i) != 0) {
                    return null;
                }
                if (i == first && index.mainDataBeginAt(j) != 0) {
                    return null;
                }
                spans.add(new int[] {i, j});
            }
            i = j;
        }
        if (spans.isEmpty()) {
            return null;
        }
        return validateProvisionalSpans(spans, rules.maxCleanSpanSeconds, effectiveTotal, InsertedAudio.FINGERPRINT);
    }

    private List<EditMap.Span> tryIncrementalResetPreRoll(int first, int n, double effectiveTotal) {
        if (rules.expectedSeconds <= 0 || rules.expectedSeconds < 0.5 * effectiveTotal) {
            return null;
        }
        List<Integer> bounds = new ArrayList<>();
        bounds.add(first);
        int zeros = 0;
        for (int i = first + 1; i < n; i++) {
            if (index.mainDataBeginAt(i) == 0) {
                zeros++;
                if (index.startSecondsAt(i) - index.startSecondsAt(bounds.get(bounds.size() - 1))
                        < rules.minResetSegmentSeconds) {
                    continue;
                }
                bounds.add(i);
            }
        }
        bounds.add(n);
        int segments = bounds.size() - 1;
        if (segments < 2) {
            return null;
        }
        if (zeros > Math.max(2.0, rules.maxProgrammeResetShare * (n - first))
                || segments - 1 > effectiveTotal / rules.secondsPerReset) {
            return null;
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
                f += index.fillerAt(i) ? 1 : 0;
                m += index.mainDataBeginAt(i);
            }
            fill[k] = 100.0 * f / (b - a);
            reservoir[k] = (double) m / (b - a);
            if (segLen(bounds, k) > segLen(bounds, dominant)) {
                dominant = k;
            }
        }
        double dominantLen = segLen(bounds, dominant);
        double provisionalPiece = Math.min(rules.programmePieceSeconds, PROVISIONAL_PROGRAMME_PIECE_SECONDS);
        if (dominantLen < provisionalPiece) {
            return null;
        }
        // Below full programmePieceSeconds (300 s), LAME filler % has high short-window variance
        // (e.g. speech vs music intro), whereas mean bit-reservoir (mdb) converges quickly.
        // Avoid false provisional cuts on matching-mdb programme intros during the 120–300 s window;
        // once dominantLen >= 300 s (and on finish()), the exact filler + mdb rule applies.
        boolean fullProgrammeWindow = dominantLen >= rules.programmePieceSeconds;
        int firstP = -1;
        for (int k = 0; k < segments; k++) {
            boolean mdbMatch = Math.abs(reservoir[k] - reservoir[dominant])
                    <= rules.reservoirTolerance * reservoir[dominant];
            boolean fillMatch = !fullProgrammeWindow
                    || fill[dominant] < rules.minProgrammeFiller
                    || Math.abs(fill[k] - fill[dominant])
                        <= Math.max(rules.fillerTolerance, 0.25 * fill[dominant]);
            boolean prog = segLen(bounds, k) >= rules.programmePieceSeconds || (fillMatch && mdbMatch);
            if (prog) {
                firstP = k;
                break;
            }
        }
        if (firstP <= 0) {
            // Segment 0 starts at 0:00 and matches the dominant programme segment on mdb, flags,
            // and loose filler tolerance: confirm no pre-roll so Stage 2 releases immediately.
            if (firstP == 0 && dominant > 0
                    && flagsAt(bounds.get(0)) == flagsAt(bounds.get(dominant))
                    && (fill[dominant] < rules.minProgrammeFiller
                        || Math.abs(fill[0] - fill[dominant])
                            <= Math.max(10.0, 0.50 * fill[dominant]))) {
                leadingSegmentConfirmedProgramme = true;
            }
            return null;
        }
        while (firstP > 0 && segLen(bounds, firstP - 1) < rules.minSpanSeconds) {
            firstP--;
        }
        if (firstP <= 0) {
            return null;
        }
        List<int[]> preRoll = Collections.singletonList(new int[] {first, bounds.get(firstP)});
        return validateProvisionalSpans(preRoll, rules.maxSpanSeconds, effectiveTotal, InsertedAudio.RESETS);
    }

    private List<EditMap.Span> validateProvisionalSpans(List<int[]> frameSpans, double maxSpanSec,
                                                        double effectiveTotal, String rule) {
        double cutSec = 0;
        List<EditMap.Span> out = new ArrayList<>(frameSpans.size());
        for (int[] r : frameSpans) {
            double sSec = index.startSecondsAt(r[0]);
            double eSec = index.startSecondsAt(r[1]);
            double dur = eSec - sSec;
            if (dur < rules.minSpanSeconds || dur > maxSpanSec) {
                return null;
            }
            cutSec += dur;
            long sUs = index.startUsAt(r[0]);
            long eUs = index.startUsAt(r[1]);
            if (eUs > sUs) {
                out.add(new EditMap.Span(sUs, eUs, rule, true));
            }
        }
        if (effectiveTotal - cutSec < rules.minProgrammeShare * effectiveTotal) {
            return null;
        }
        if (rules.expectedSeconds > 0
                && effectiveTotal - cutSec < rules.expectedSeconds - rules.expectedToleranceSeconds) {
            return null;
        }
        return out;
    }

    private int flagsAt(int i) {
        return index.headerAt(i) & InsertedAudio.FLAG_MASK;
    }

    private boolean isProgFingerprint(int i, int progFlags, int cbrBitrate) {
        return flagsAt(i) == progFlags
                && (cbrBitrate < 0 || Mp3Stream.bitrateIndex(index.headerAt(i)) == cbrBitrate);
    }

    private double segLen(List<Integer> bounds, int k) {
        return index.startSecondsAt(bounds.get(k + 1)) - index.startSecondsAt(bounds.get(k));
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

    private static List<EditMap.Span> toEditSpans(InsertedAudio.Plan plan, boolean provisional) {
        if (plan == null || plan.cut.isEmpty()) {
            return Collections.emptyList();
        }
        List<EditMap.Span> spans = new ArrayList<>(plan.cut.size());
        for (InsertedAudio.Span s : plan.cut) {
            long startUs = Math.round(s.startSeconds * 1_000_000.0);
            long endUs = Math.round((s.startSeconds + s.seconds) * 1_000_000.0);
            if (endUs > startUs) {
                spans.add(new EditMap.Span(startUs, endUs, plan.rule, provisional));
            }
        }
        return spans;
    }

    private static List<InsertedAudio.Span> toAudioSpans(List<EditMap.Span> spans) {
        List<InsertedAudio.Span> out = new ArrayList<>(spans.size());
        for (EditMap.Span s : spans) {
            out.add(new InsertedAudio.Span(0, 0, s.startUs / 1e6, s.durationUs() / 1e6));
        }
        return out;
    }
}
