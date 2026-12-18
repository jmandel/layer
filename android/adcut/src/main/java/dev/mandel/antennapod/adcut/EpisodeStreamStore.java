package dev.mandel.antennapod.adcut;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single-fetch, sparse 64 KiB block store for streamed podcast episodes.
 * <p>
 * Guarantees that playback, incremental MP3 analysis ({@link StreamingMp3Analyzer}), and chapter
 * parsing all read from one canonical byte stream per episode URL:
 * <ul>
 *   <li>Headers ({@code ETag}, {@code Last-Modified}, {@code Accept-Ranges}, {@code Content-Length},
 *       final redirect URL) are captured on the first GET — never a separate {@code HEAD} that can
 *       mint a different DAI stitch.</li>
 *   <li>Fast HTTP Range seeks use {@code If-Range} plus 64 KiB overlap byte verification; any
 *       mismatch, {@code 200} fallback, or length change immediately degrades that host to
 *       {@link RangeMode#SEQUENTIAL_ONLY} so two DAI stitches are never mixed.</li>
 *   <li>Demand-driven lookahead ({@code max(5 min, 90 s * speed)} on metered networks, full-speed
 *       on unmetered) avoids wasting cellular data while keeping analysis ahead of the playhead.</li>
 *   <li>Adaptive 0–3 s pre-roll probe: starts immediately (0 ms hold) when frame 0 is clean
 *       programme, holds up to 3 s only when frame 0 looks like a pre-roll candidate.</li>
 * </ul>
 */
public final class EpisodeStreamStore {
    public static final int BLOCK_SIZE = 65536;
    public static final int OVERLAP = 65536;
    public static final long DEFAULT_MAX_PROBE_MS = 3_000L;
    public static final long DEFAULT_MAX_STAGE1_MS = 8_000L;
    static final long RANGE_JUMP_THRESHOLD = 512L * 1024L;
    static final int MAX_RETRIES = 3;
    static final int MAX_FEED_FILES = 2000;
    private static final double MIN_METERED_LOOKAHEAD_SEC = 300.0;
    private static final double SPEED_LOOKAHEAD_SEC = 90.0;
    private static final long MIN_LOOKAHEAD_BYTES = 2L * 1024L * 1024L;

    public enum RangeMode {
        UNKNOWN,
        RANGE_ENABLED,
        SEQUENTIAL_ONLY
    }

    public enum ProbeOutcome {
        /** Not an MP3 this handles (or initial fetch failed): fall back to standard network source. */
        PASS,
        /** Canonical stream ready to play through Media3 with live EditMap updates. */
        STREAM
    }

    /** Metadata returned by opening an HTTP GET stream (no separate HEAD). */
    public static final class OpenResponse {
        public final int statusCode;
        public final long contentLength;
        public final long totalLength;
        public final String etag;
        public final String lastModified;
        public final boolean acceptsRanges;
        public final String finalUrl;

        public OpenResponse(int statusCode, long contentLength, long totalLength,
                            String etag, String lastModified, boolean acceptsRanges, String finalUrl) {
            this.statusCode = statusCode;
            this.contentLength = contentLength;
            this.totalLength = totalLength;
            this.etag = etag;
            this.lastModified = lastModified;
            this.acceptsRanges = acceptsRanges;
            this.finalUrl = finalUrl;
        }
    }

    /** Network transport for one GET request (optionally with Range and If-Range). */
    public interface Source extends Closeable {
        /**
         * Opens a GET request starting at {@code position} (when {@code position > 0}, sends
         * {@code Range: bytes=position-} and, if non-null, {@code If-Range: ifRange}).
         */
        OpenResponse open(long position, String ifRange) throws IOException;

        /** Reads up to {@code len} bytes, returning {@code -1} at EOF. */
        int read(byte[] b, int off, int len) throws IOException;
    }

    public interface SourceFactory {
        Source create(String url);
    }

    public interface Log {
        void log(String line);
    }

    public interface Listener {
        void onEditMapUpdated(EpisodeStream stream, EditMap editMap, boolean settled);
    }

    /** Thrown when a read requests bytes beyond what was fetched after a terminal fetch failure. */
    public static final class Unavailable extends IOException {
        Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final File dir;
    private final int keep;
    private final Log log;
    private final Listener listener;
    private final Map<String, EpisodeStream> streams = new HashMap<>();
    private final ConcurrentHashMap<String, Boolean> sequentialOnlyHosts = new ConcurrentHashMap<>();

    public EpisodeStreamStore(File dir, int keep, Log log, Listener listener) {
        this.dir = dir;
        this.keep = Math.max(1, keep);
        this.log = log != null ? log : line -> { };
        this.listener = listener;
    }

    public synchronized EpisodeStream open(String url, String name, SourceFactory sources,
                                           double feedSeconds, boolean metered) {
        String key = key(url);
        EpisodeStream existing = streams.get(key);
        if (existing != null && existing.usable()) {
            existing.setMetered(metered);
            existing.touch();
            return existing;
        }
        for (EpisodeStream other : streams.values()) {
            other.cancel();
        }
        streams.values().removeIf(other -> !other.usable());
        EpisodeStream s = new EpisodeStream(this, dir, key, url, name, sources, feedSeconds, metered, log, listener);
        streams.put(key, s);
        s.start();
        return s;
    }

    /** Returns an existing active/cached stream for {@code url}, or null (used by ChapterUtils). */
    public synchronized EpisodeStream peek(String url) {
        if (url == null) {
            return null;
        }
        EpisodeStream s = streams.get(key(url));
        return s != null && s.usable() ? s : null;
    }

    public boolean isHostSequentialOnly(String url) {
        String host = hostOf(url);
        return host != null && Boolean.TRUE.equals(sequentialOnlyHosts.get(host));
    }

    void markHostSequentialOnly(String url, String reason) {
        String host = hostOf(url);
        if (host != null && sequentialOnlyHosts.put(host, Boolean.TRUE) == null) {
            log.log("stream: host " + host + " degraded to SEQUENTIAL_ONLY (" + reason + ")");
        }
    }

    private synchronized void evict(String current) {
        File[] all = dir.listFiles();
        if (all == null) {
            return;
        }
        List<File> bins = new ArrayList<>();
        List<File> feeds = new ArrayList<>();
        for (File x : all) {
            String n = x.getName();
            if (n.endsWith(".bin") || n.endsWith(".mp3")) {
                bins.add(x);
            } else if ((n.endsWith(".part") || n.endsWith(".tmp"))
                    && !n.startsWith(current + ".") && !streams.containsKey(stripExt(n))) {
                x.delete();
            } else if (n.endsWith(".feed")) {
                feeds.add(x);
            }
        }
        bins.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int k = keep; k < bins.size(); k++) {
            File x = bins.get(k);
            String base = stripExt(x.getName());
            if (!base.equals(current) && !streams.containsKey(base)) {
                x.delete();
                new File(dir, base + ".adcut.json").delete();
                streams.remove(base);
            }
        }
        feeds.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int k = MAX_FEED_FILES; k < feeds.size(); k++) {
            feeds.get(k).delete();
        }
    }

    private static String stripExt(String name) {
        int dot = name.indexOf('.');
        return dot >= 0 ? name.substring(0, dot) : name;
    }

    static String hostOf(String url) {
        try {
            String h = URI.create(url).getHost();
            return h != null ? h.toLowerCase(Locale.ROOT) : null;
        } catch (Exception e) {
            return null;
        }
    }

    static String key(String url) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : Arrays.copyOf(d, 8)) {
                sb.append(String.format("%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** One canonical episode stream with sparse 64 KiB block tracking and incremental analysis. */
    public static final class EpisodeStream {
        public final String url;
        public final String name;
        final String key;
        final File binFile;
        final File feedFile;
        final File sidecarFile;

        private final EpisodeStreamStore store;
        private final File dir;
        private final SourceFactory sources;
        private final double initialFeedSeconds;
        private final InsertedAudio.Rules rules = new InsertedAudio.Rules();
        private final Log log;
        private final Listener listener;
        private final Object lock = new Object();

        private final BitSet completeBlocks = new BitSet();
        private long sequentialWritten;
        private long totalLength = -1;
        private boolean complete;
        private boolean cancelled;
        private IOException failure;

        private String etag;
        private String lastModified;
        private boolean acceptsRanges;
        private String resolvedUrl;
        private RangeMode rangeMode = RangeMode.UNKNOWN;

        private volatile boolean metered;
        private volatile float playbackSpeed = 1.0f;
        private long playheadByte;
        private long pendingRangeTarget = -1;
        private boolean rangeWorkerActive;
        private boolean rangeOverlapVerified;

        private StreamingMp3Analyzer analyzer;
        private EditMap cachedEditMap;
        private long cachedDurationUs;
        private boolean indexBuilding;
        private boolean indexReady;
        private boolean notMp3;
        private String notMp3Reason;
        private boolean headersReceived;
        long retryDelayMs = 500;

        EpisodeStream(EpisodeStreamStore store, File dir, String key, String url, String name,
                      SourceFactory sources, double feedSeconds, boolean metered, Log log, Listener listener) {
            this.store = store;
            this.dir = dir;
            this.key = key;
            this.url = url;
            this.name = name;
            this.sources = sources;
            this.initialFeedSeconds = feedSeconds;
            this.metered = metered;
            this.log = log;
            this.listener = listener;
            this.binFile = new File(dir, key + ".bin");
            this.feedFile = new File(dir, key + ".feed");
            this.sidecarFile = new File(dir, key + ".adcut.json");
            this.resolvedUrl = url;
        }

        private double persistFeedSeconds(double now) {
            try {
                if (feedFile.exists()) {
                    double first = Double.parseDouble(
                            new String(Files.readAllBytes(feedFile.toPath()), StandardCharsets.US_ASCII));
                    if (first > 0 || now <= 0) {
                        return first;
                    }
                }
                Files.write(feedFile.toPath(),
                        Double.toString(Math.max(0, now)).getBytes(StandardCharsets.US_ASCII));
            } catch (IOException | NumberFormatException e) {
                log.log("stream: " + name + ": feed file: " + e);
            }
            return Math.max(0, now);
        }

        void start() {
            Thread t = new Thread(this::runSequential, "AdcutStream-" + key);
            t.setDaemon(true);
            t.start();
        }

        void touch() {
            if (binFile.exists()) {
                binFile.setLastModified(System.currentTimeMillis());
            }
        }

        public void setMetered(boolean metered) {
            synchronized (lock) {
                this.metered = metered;
                lock.notifyAll();
            }
        }

        public void setPlaybackSpeed(float speed) {
            synchronized (lock) {
                this.playbackSpeed = Math.max(0.5f, speed);
                lock.notifyAll();
            }
        }

        private volatile Source activeSource;

        public void cancel() {
            Source srcToClose = null;
            synchronized (lock) {
                if (!complete && !cancelled) {
                    cancelled = true;
                    srcToClose = activeSource;
                    lock.notifyAll();
                }
            }
            if (srcToClose != null) {
                try {
                    srcToClose.close();
                } catch (IOException ignore) {
                    // best-effort abort of stalled/abandoned stream socket
                }
            }
        }

        boolean usable() {
            synchronized (lock) {
                return notMp3 || (!cancelled && (complete ? binFile.exists() : failure == null));
            }
        }

        public RangeMode rangeMode() {
            synchronized (lock) {
                return rangeMode;
            }
        }

        public EditMap editMap() {
            synchronized (lock) {
                if (cachedEditMap != null) {
                    return cachedEditMap;
                }
                return analyzer != null ? analyzer.editMap() : EditMap.EMPTY;
            }
        }

        public Mp3FrameIndex frameIndex() {
            synchronized (lock) {
                return analyzer != null ? analyzer.frameIndex() : null;
            }
        }

        /**
         * Returns the live {@link Mp3FrameIndex}. When a warm-cached file is rebuilding its frame
         * index lazily in the background and {@code timeUs} lies beyond the prefix parsed so far,
         * waits up to {@code timeoutMs} until the index covers {@code timeUs} or finishes building.
         */
        public Mp3FrameIndex awaitFrameIndexForTimeUs(long timeUs, long timeoutMs) {
            long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
            synchronized (lock) {
                while (indexBuilding && !cancelled && failure == null && !notMp3) {
                    Mp3FrameIndex idx = analyzer != null ? analyzer.frameIndex() : null;
                    if (idx != null && (timeUs <= 0 ? idx.audioFrameCount() > 0 : idx.durationUs() >= timeUs)) {
                        return idx;
                    }
                    long rem = deadline - System.currentTimeMillis();
                    if (rem <= 0) {
                        break;
                    }
                    try {
                        lock.wait(Math.min(rem, 50));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                return analyzer != null ? analyzer.frameIndex() : null;
            }
        }

        public boolean isIndexBuilding() {
            synchronized (lock) {
                return indexBuilding;
            }
        }

        public boolean isIndexReady() {
            synchronized (lock) {
                return indexReady || (analyzer != null && analyzer.isFinished());
            }
        }

        public long estimatedTotalDurationUs() {
            synchronized (lock) {
                if (analyzer != null) {
                    long est = analyzer.estimatedTotalDurationUs();
                    if (est > 0) {
                        return est;
                    }
                }
                return cachedDurationUs;
            }
        }

        /**
         * True only once the episode's full duration is final (non-MP3 passthrough, terminal
         * failure, warm-cached sidecar, or full-file MP3 analysis complete). Prevents
         * {@code saveCurrentPosition()} from overwriting {@code FeedMedia.duration} with a stitched
         * length before mid/post-rolls are found.
         */
        public boolean isDurationSettled() {
            synchronized (lock) {
                if (notMp3 || failure != null || cachedEditMap != null) {
                    return true;
                }
                return analyzer != null && analyzer.isFinished();
            }
        }

        public void bypassSpan(EditMap.Span span) {
            StreamingMp3Analyzer a;
            EditMap updated = null;
            boolean usingCached;
            synchronized (lock) {
                usingCached = cachedEditMap != null;
                if (usingCached) {
                    EditMap next = cachedEditMap.withBypassed(span);
                    if (!next.equals(cachedEditMap)) {
                        cachedEditMap = next;
                        updated = next;
                    }
                }
                a = analyzer;
            }
            if (usingCached) {
                if (updated != null) {
                    notifyEditMap(updated, true);
                }
            } else if (a != null) {
                a.bypassSpan(span);
            }
        }

        public long totalLength() {
            synchronized (lock) {
                return totalLength;
            }
        }

        public long sequentialWritten() {
            synchronized (lock) {
                return sequentialWritten;
            }
        }

        /**
         * Adaptive 0–3 s initial probe with a hard Stage-1 deadline ({@link #DEFAULT_MAX_STAGE1_MS}):
         * - Waits up to {@code maxStage1Ms} for initial GET headers + first MP3 sync; a fetch
         *   failure, non-MP3 data, or Stage-1 deadline timeout degrades cleanly to passthrough.
         * - Returns immediately (0 ms extra hold) if the stream start is {@code LIKELY_CLEAN}.
         * - Holds up to {@code maxProbeMs} ONLY when a pre-roll candidate is detected, returning
         *   the instant the pre-roll ends (or at {@code maxProbeMs} so playback never stalls).
         */
        public ProbeOutcome awaitInitialProbe(long maxProbeMs) throws InterruptedIOException {
            return awaitInitialProbe(maxProbeMs, DEFAULT_MAX_STAGE1_MS);
        }

        public ProbeOutcome awaitInitialProbe(long maxProbeMs, long maxStage1Ms) throws InterruptedIOException {
            long now = System.currentTimeMillis();
            long deadline = now + maxProbeMs;
            long stage1Deadline = now + Math.max(0L, maxStage1Ms);
            boolean stage1TimedOut = false;
            Source srcToClose = null;
            synchronized (lock) {
                try {
                    // Stage 1: wait for MP3 confirmation, warm-cache sidecar, or non-MP3/failure (hard deadline)
                    while (!notMp3 && failure == null && !cancelled && !complete && cachedEditMap == null
                            && (analyzer == null || !analyzer.isMp3Confirmed())) {
                        if (System.currentTimeMillis() >= stage1Deadline) {
                            stage1TimedOut = true;
                            break;
                        }
                        waitUntil(stage1Deadline);
                    }
                    if (stage1TimedOut || notMp3 || failure != null || cancelled
                            || (cachedEditMap == null && (analyzer == null || !analyzer.isMp3Confirmed()))) {
                        String why = stage1TimedOut ? "initial probe timed out"
                                : notMp3Reason != null ? notMp3Reason
                                : failure != null ? "fetch failed: " + failure.getMessage()
                                : cancelled ? "cancelled" : "no MP3 frames";
                        log.log("stream: " + name + ": passthrough (" + why + ")");
                        if (!notMp3) {
                            cancelled = true;
                            srcToClose = activeSource;
                            lock.notifyAll();
                        }
                        // Close stalled source outside lock below
                    } else {
                        // Stage 2: wait for PreRollProbe to classify (~1 s of audio) and, if
                        // LIKELY_PREROLL, hold up to stage2Deadline until pre-roll resolves.
                        // Even when Stage 1 (multi-hop DAI redirect or large ID3 cover art) exceeded
                        // maxProbeMs, allow a brief post-sync window (up to min(maxProbeMs, 1500 ms))
                        // so fast body bytes can resolve a 0:00 pre-roll before audio starts.
                        long stage2Deadline = Math.max(deadline,
                                System.currentTimeMillis() + Math.min(maxProbeMs, 1_500L));
                        while (!complete && failure == null && !cancelled && !notMp3) {
                            StreamingMp3Analyzer.PreRollProbe probe = analyzer.preRollProbe();
                            if (probe == StreamingMp3Analyzer.PreRollProbe.LIKELY_CLEAN
                                    || probe == StreamingMp3Analyzer.PreRollProbe.RESOLVED) {
                                break;
                            }
                            if (System.currentTimeMillis() >= stage2Deadline) {
                                break;
                            }
                            waitUntil(stage2Deadline);
                        }
                        return ProbeOutcome.STREAM;
                    }
                } catch (InterruptedException e) {
                    throw new InterruptedIOException();
                }
            }
            if (srcToClose != null) {
                try {
                    srcToClose.close();
                } catch (IOException ignore) {
                    // best-effort abort of stalled stream socket
                }
            }
            return ProbeOutcome.PASS;
        }

        private void waitUntil(long deadlineMs) throws InterruptedException {
            long rem = deadlineMs - System.currentTimeMillis();
            if (rem > 0) {
                lock.wait(Math.min(rem, 100));
            }
        }

        /** Opens a reader over this canonical sparse backing store. */
        public Reader openReader() {
            return new Reader();
        }

        /** Opens an {@link InputStream} from byte 0 (for ChapterUtils, avoiding duplicate GETs). */
        public InputStream openChapterStream() {
            synchronized (lock) {
                if (cancelled || failure != null || notMp3) {
                    return null;
                }
            }
            Reader r = openReader();
            return new InputStream() {
                private long pos;
                private final byte[] single = new byte[1];

                @Override
                public int read() throws IOException {
                    int n = read(single, 0, 1);
                    return n < 0 ? -1 : (single[0] & 0xFF);
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int n = r.read(pos, b, off, len);
                    if (n > 0) {
                        pos += n;
                    }
                    return n;
                }

                @Override
                public void close() throws IOException {
                    r.close();
                }
            };
        }

        // --- Sequential fetcher + incremental analyzer -----------------------------------------

        private void runSequential() {
            long t0 = System.currentTimeMillis();
            try {
                dir.mkdirs();
                store.evict(key);
                rules.expectedSeconds = persistFeedSeconds(initialFeedSeconds);
                if (binFile.exists() && sidecarFile.exists() && binFile.length() > 0) {
                    // Reuse complete cached episode on disk
                    reuseCachedFile(t0);
                    return;
                }
                binFile.delete();
                sidecarFile.delete();
                fetchSequential();
                synchronized (lock) {
                    if (notMp3 || cancelled || analyzer == null) {
                        return;
                    }
                }
                InsertedAudio.Plan finalPlan = analyzer.finish();
                EditMap finalMap = analyzer.editMap();
                long finalSize;
                long finalDurUs = analyzer.estimatedTotalDurationUs();
                synchronized (lock) {
                    complete = true;
                    indexReady = true;
                    if (totalLength < 0) {
                        totalLength = sequentialWritten;
                    }
                    finalSize = totalLength;
                    lock.notifyAll();
                }
                persistSidecar(finalMap, finalSize, finalDurUs);
                log.log(String.format(Locale.US, "stream: %s: %s (%.1f MB in %.1f s)",
                        name, finalPlan, sequentialWritten / 1e6, (System.currentTimeMillis() - t0) / 1000.0));
                notifyEditMap(finalMap, true);
            } catch (IOException | RuntimeException e) {
                synchronized (lock) {
                    if (cancelled) {
                        return;
                    }
                    failure = e instanceof IOException ? (IOException) e : new IOException(e);
                    lock.notifyAll();
                }
                log.log("stream: " + name + ": fetch error: " + e);
            } finally {
                synchronized (lock) {
                    if (cancelled || notMp3) {
                        binFile.delete();
                        sidecarFile.delete();
                    }
                }
            }
        }

        private void reuseCachedFile(long t0) throws IOException {
            long size = binFile.length();
            int totalBlocks = (int) ((size + BLOCK_SIZE - 1) / BLOCK_SIZE);
            Sidecar sidecar = loadSidecar(size);
            if (sidecar != null) {
                // Fast-path (<5 ms): serve cached EditMap immediately, rebuild Mp3FrameIndex lazily.
                StreamingMp3Analyzer a = new StreamingMp3Analyzer(rules, size, true, false, null);
                synchronized (lock) {
                    analyzer = a;
                    cachedEditMap = sidecar.map;
                    cachedDurationUs = sidecar.durationUs;
                    totalLength = size;
                    sequentialWritten = size;
                    completeBlocks.set(0, totalBlocks);
                    complete = true;
                    headersReceived = true;
                    rangeMode = RangeMode.RANGE_ENABLED;
                    indexBuilding = true;
                    indexReady = false;
                    lock.notifyAll();
                }
                log.log(String.format(Locale.US, "stream: %s: warm-cache hit (%d spans, %.1f MB in %d ms)",
                        name, sidecar.map.activeSpans.size(), size / 1e6, System.currentTimeMillis() - t0));
                notifyEditMap(sidecar.map, true);
                rebuildCachedIndexInBackground(a);
                return;
            }
            // Fallback for legacy/mismatched sidecar: full synchronous parse + upgrade sidecar.
            StreamingMp3Analyzer a = new StreamingMp3Analyzer(rules, size, true, false, null);
            byte[] buf = new byte[BLOCK_SIZE];
            try (RandomAccessFile in = new RandomAccessFile(binFile, "r")) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    a.append(buf, 0, n);
                }
            }
            if (a.unsupported() != null) {
                synchronized (lock) {
                    notMp3 = true;
                    notMp3Reason = a.unsupported();
                    lock.notifyAll();
                }
                return;
            }
            a.finish();
            persistSidecar(a.editMap(), size, a.estimatedTotalDurationUs());
            synchronized (lock) {
                analyzer = a;
                totalLength = size;
                sequentialWritten = size;
                completeBlocks.set(0, totalBlocks);
                complete = true;
                indexReady = true;
                headersReceived = true;
                rangeMode = RangeMode.RANGE_ENABLED;
                lock.notifyAll();
            }
            notifyEditMap(a.editMap(), true);
        }

        private void rebuildCachedIndexInBackground(StreamingMp3Analyzer a) {
            byte[] buf = new byte[BLOCK_SIZE];
            int chunks = 0;
            try (RandomAccessFile in = new RandomAccessFile(binFile, "r")) {
                int n;
                while ((n = in.read(buf)) >= 0) {
                    synchronized (lock) {
                        if (cancelled) {
                            return;
                        }
                    }
                    a.append(buf, 0, n);
                    if (a.unsupported() != null) {
                        return;
                    }
                    chunks++;
                    if (chunks == 1 || (chunks & 3) == 0) {
                        synchronized (lock) {
                            lock.notifyAll();
                        }
                    }
                }
                a.finishIndexOnly();
                long durUs = a.estimatedTotalDurationUs();
                synchronized (lock) {
                    if (durUs > 0) {
                        cachedDurationUs = durUs;
                    }
                }
            } catch (IOException | RuntimeException e) {
                log.log("stream: " + name + ": background index rebuild failed: " + e);
            } finally {
                synchronized (lock) {
                    indexBuilding = false;
                    indexReady = true;
                    lock.notifyAll();
                }
            }
        }

        private void fetchSequential() throws IOException {
            byte[] buf = new byte[BLOCK_SIZE];
            int attempt = 0;
            try (RandomAccessFile out = new RandomAccessFile(binFile, "rw")) {
                while (true) {
                    long from;
                    String ifRange;
                    String fetchUrl;
                    synchronized (lock) {
                        from = Math.max(0, sequentialWritten - OVERLAP);
                        ifRange = from > 0 ? validator() : null;
                        fetchUrl = resolvedUrl;
                    }
                    try (Source src = sources.create(fetchUrl)) {
                        activeSource = src;
                        try {
                            checkCancelled();
                            OpenResponse resp = src.open(from, ifRange);
                            if (from == 0) {
                                onFirstOpen(resp);
                            } else {
                                verifyResumeResponse(resp, from);
                                verifyOverlap(src, out, from);
                            }
                            int n;
                            while ((n = src.read(buf, 0, buf.length)) >= 0) {
                                throttleLookaheadIfMetered();
                                checkCancelled();
                                long writePos;
                                synchronized (lock) {
                                    writePos = sequentialWritten;
                                }
                                synchronized (out) {
                                    out.seek(writePos);
                                    out.write(buf, 0, n);
                                }
                                StreamingMp3Analyzer a;
                                synchronized (lock) {
                                    long prev = sequentialWritten;
                                    sequentialWritten += n;
                                    markCompletedBlocks(prev, sequentialWritten);
                                    a = analyzer;
                                    lock.notifyAll();
                                }
                                if (a != null) {
                                    a.append(buf, 0, n);
                                    if (a.unsupported() != null) {
                                        synchronized (lock) {
                                            notMp3 = true;
                                            notMp3Reason = a.unsupported();
                                            lock.notifyAll();
                                        }
                                        return;
                                    }
                                    synchronized (lock) {
                                        // Wake awaitInitialProbe as soon as MP3 or PreRollProbe changes
                                        lock.notifyAll();
                                    }
                                }
                            }
                            synchronized (lock) {
                                if (totalLength >= 0 && sequentialWritten != totalLength) {
                                    throw new IOException("ended at " + sequentialWritten + " of " + totalLength);
                                }
                                // Mark final partial block complete
                                if (sequentialWritten > 0) {
                                    completeBlocks.set((int) ((sequentialWritten - 1) / BLOCK_SIZE));
                                }
                            }
                            break;
                        } finally {
                            if (activeSource == src) {
                                activeSource = null;
                            }
                        }
                    } catch (StitchMismatch e) {
                        store.markHostSequentialOnly(url, e.getMessage());
                        synchronized (lock) {
                            rangeMode = RangeMode.SEQUENTIAL_ONLY;
                        }
                        throw e;
                    } catch (IOException e) {
                        checkCancelled();
                        long cur;
                        synchronized (lock) {
                            cur = sequentialWritten;
                        }
                        if (cur == 0 || ++attempt > MAX_RETRIES) {
                            throw e;
                        }
                        log.log("stream: " + name + ": connection dropped at "
                                + String.format(Locale.US, "%.1f MB", cur / 1e6) + ", resuming");
                        try {
                            Thread.sleep(retryDelayMs * attempt);
                        } catch (InterruptedException ie) {
                            throw new InterruptedIOException();
                        }
                    }
                }
            }
        }

        private void onFirstOpen(OpenResponse resp) {
            synchronized (lock) {
                headersReceived = true;
                totalLength = resp.totalLength >= 0 ? resp.totalLength : resp.contentLength;
                etag = resp.etag;
                lastModified = resp.lastModified;
                acceptsRanges = resp.acceptsRanges;
                if (resp.finalUrl != null && !resp.finalUrl.isEmpty()) {
                    resolvedUrl = resp.finalUrl;
                }
                if (store.isHostSequentialOnly(url) || !acceptsRanges || totalLength <= 0) {
                    rangeMode = RangeMode.SEQUENTIAL_ONLY;
                } else {
                    rangeMode = RangeMode.RANGE_ENABLED;
                }
                analyzer = new StreamingMp3Analyzer(rules, totalLength, true, true,
                        (map, p) -> notifyEditMap(map, isDurationSettled()));
                lock.notifyAll();
            }
        }

        private void verifyResumeResponse(OpenResponse resp, long from) throws StitchMismatch {
            if (resp.statusCode != 206) {
                throw new StitchMismatch("resume returned HTTP " + resp.statusCode + " instead of 206");
            }
            long respTotal = resp.totalLength >= 0
                    ? resp.totalLength : (resp.contentLength >= 0 ? from + resp.contentLength : -1);
            synchronized (lock) {
                if (totalLength >= 0 && respTotal >= 0 && respTotal != totalLength) {
                    throw new StitchMismatch("length changed on resume: " + totalLength + " -> " + respTotal);
                }
                if (etag != null && resp.etag != null && !etag.equals(resp.etag)) {
                    throw new StitchMismatch("ETag changed on range/resume: " + etag + " -> " + resp.etag);
                }
            }
        }

        private void verifyOverlap(Source src, RandomAccessFile out, long from) throws IOException {
            int need;
            synchronized (lock) {
                need = (int) (sequentialWritten - from);
            }
            if (need <= 0) {
                return;
            }
            byte[] got = readExact(src, need);
            byte[] had = new byte[need];
            synchronized (out) {
                out.seek(from);
                out.readFully(had);
            }
            if (!Arrays.equals(got, had)) {
                throw new StitchMismatch("64 KiB overlap mismatch on resume (DAI re-stitched)");
            }
        }

        private void throttleLookaheadIfMetered() throws InterruptedIOException {
            synchronized (lock) {
                while (metered && !cancelled && analyzer != null && analyzer.isMp3Confirmed()
                        && analyzer.preRollProbe() != StreamingMp3Analyzer.PreRollProbe.LIKELY_PREROLL
                        && analyzer.preRollProbe() != StreamingMp3Analyzer.PreRollProbe.UNKNOWN) {
                    long target = playheadByte + lookaheadBytesLocked();
                    if (sequentialWritten <= target) {
                        break;
                    }
                    try {
                        lock.wait(250);
                    } catch (InterruptedException e) {
                        throw new InterruptedIOException();
                    }
                }
            }
        }

        long lookaheadBytesLocked() {
            double sec = Math.max(MIN_METERED_LOOKAHEAD_SEC, SPEED_LOOKAHEAD_SEC * playbackSpeed);
            double bps = analyzer != null ? analyzer.frameIndex().averageBitrateBps() : 0;
            double bytesPerSec = bps > 0 ? bps / 8.0 : 16_000.0;
            return Math.max(MIN_LOOKAHEAD_BYTES, Math.round(sec * bytesPerSec));
        }

        private void markCompletedBlocks(long prevEnd, long newEnd) {
            int firstBlock = (int) (prevEnd / BLOCK_SIZE);
            int lastFullBlock = (int) (newEnd / BLOCK_SIZE) - 1;
            for (int b = firstBlock; b <= lastFullBlock; b++) {
                completeBlocks.set(b);
            }
            if (totalLength >= 0 && newEnd >= totalLength && totalLength > 0) {
                completeBlocks.set((int) ((totalLength - 1) / BLOCK_SIZE));
            }
        }

        // --- On-demand sparse Range worker (for fast seeks on Range-safe hosts) ----------------

        private void maybeRequestRangeJumpLocked(long pos) {
            if (rangeMode != RangeMode.RANGE_ENABLED || totalLength <= 0 || pos >= totalLength) {
                return;
            }
            if (pos <= sequentialWritten + RANGE_JUMP_THRESHOLD) {
                return;
            }
            int block = (int) (pos / BLOCK_SIZE);
            if (completeBlocks.get(block)) {
                return;
            }
            pendingRangeTarget = (long) block * BLOCK_SIZE;
            if (!rangeWorkerActive) {
                rangeWorkerActive = true;
                Thread t = new Thread(this::runRangeWorker, "AdcutRange-" + key);
                t.setDaemon(true);
                t.start();
            }
            lock.notifyAll();
        }

        private void runRangeWorker() {
            byte[] buf = new byte[BLOCK_SIZE];
            while (true) {
                long target;
                String ifRange;
                String fetchUrl;
                synchronized (lock) {
                    if (cancelled || complete || rangeMode != RangeMode.RANGE_ENABLED
                            || pendingRangeTarget < 0) {
                        rangeWorkerActive = false;
                        lock.notifyAll();
                        return;
                    }
                    target = pendingRangeTarget;
                    pendingRangeTarget = -1;
                    ifRange = validator();
                    fetchUrl = resolvedUrl;
                }
                fetchSparseRange(fetchUrl, target, ifRange, buf);
            }
        }

        private void fetchSparseRange(String fetchUrl, long targetBlockStart, String ifRange, byte[] buf) {
            int targetBlock = (int) (targetBlockStart / BLOCK_SIZE);
            boolean verifyPrevBlock;
            boolean needsOverlapProbe;
            long fetchFrom;
            synchronized (lock) {
                if (cancelled || rangeMode != RangeMode.RANGE_ENABLED) {
                    return;
                }
                verifyPrevBlock = targetBlock > 0 && completeBlocks.get(targetBlock - 1);
                needsOverlapProbe = !verifyPrevBlock && !rangeOverlapVerified;
                fetchFrom = verifyPrevBlock ? (long) (targetBlock - 1) * BLOCK_SIZE : targetBlockStart;
            }
            // Require at least one 64 KiB overlap byte verification per stream before trusting
            // non-adjacent Range writes (even when If-Range is present, guarding against static
            // Last-Modified or reused ETag headers on DAI CDNs).
            if (needsOverlapProbe) {
                if (!verifyRangeImmutabilityWithOverlapProbe(fetchUrl, ifRange)) {
                    return;
                }
            }
            synchronized (lock) {
                if (cancelled || rangeMode != RangeMode.RANGE_ENABLED) {
                    return;
                }
            }

            try (Source src = sources.create(fetchUrl);
                 RandomAccessFile out = new RandomAccessFile(binFile, "rw")) {
                OpenResponse resp = src.open(fetchFrom, ifRange);
                verifyResumeResponse(resp, fetchFrom);
                if (verifyPrevBlock) {
                    byte[] got = readExact(src, BLOCK_SIZE);
                    byte[] had = new byte[BLOCK_SIZE];
                    out.seek(fetchFrom);
                    out.readFully(had);
                    if (!Arrays.equals(got, had)) {
                        throw new StitchMismatch("64 KiB overlap mismatch on Range seek");
                    }
                    synchronized (lock) {
                        rangeOverlapVerified = true;
                    }
                }
                long pos = targetBlockStart;
                // Fetch up to 2 MiB (32 blocks) around the seek target, or until superseded/EOF
                long stopAt = Math.min(totalLength, targetBlockStart + 32L * BLOCK_SIZE);
                while (pos < stopAt) {
                    synchronized (lock) {
                        if (cancelled || rangeMode != RangeMode.RANGE_ENABLED
                                || (pendingRangeTarget >= 0 && pendingRangeTarget != targetBlockStart)) {
                            break;
                        }
                    }
                    int block = (int) (pos / BLOCK_SIZE);
                    int blockLen = (int) Math.min(BLOCK_SIZE, totalLength - pos);
                    byte[] blockBytes = readExactOrEof(src, buf, blockLen);
                    if (blockBytes == null) {
                        break;
                    }
                    // If this block was already written by sequential fetch, verify bytes match!
                    boolean alreadyPresent;
                    synchronized (lock) {
                        alreadyPresent = completeBlocks.get(block);
                    }
                    if (alreadyPresent) {
                        byte[] had = new byte[blockLen];
                        out.seek(pos);
                        out.readFully(had);
                        for (int i = 0; i < blockLen; i++) {
                            if (had[i] != blockBytes[i]) {
                                throw new StitchMismatch("Range seek block mismatch against sequential bytes");
                            }
                        }
                    } else {
                        out.seek(pos);
                        out.write(blockBytes, 0, blockLen);
                        synchronized (lock) {
                            completeBlocks.set(block);
                            lock.notifyAll();
                        }
                    }
                    pos += blockLen;
                }
            } catch (StitchMismatch e) {
                store.markHostSequentialOnly(url, e.getMessage());
                synchronized (lock) {
                    rangeMode = RangeMode.SEQUENTIAL_ONLY;
                    lock.notifyAll();
                }
            } catch (IOException e) {
                log.log("stream: " + name + ": range jump failed (" + e.getMessage() + "), waiting on sequential");
                synchronized (lock) {
                    lock.notifyAll();
                }
            }
        }

        private boolean verifyRangeImmutabilityWithOverlapProbe(String fetchUrl, String ifRange) {
            long probeFrom;
            synchronized (lock) {
                // Require strictly > OVERLAP so probeFrom >= 1 (ensuring an actual Range: bytes=N-
                // request is sent rather than an un-ranged position-0 GET that returns 200 OK).
                if (cancelled || sequentialWritten <= OVERLAP) {
                    return false;
                }
                probeFrom = sequentialWritten - OVERLAP;
            }
            try (Source src = sources.create(fetchUrl);
                 RandomAccessFile in = new RandomAccessFile(binFile, "r")) {
                OpenResponse resp = src.open(probeFrom, ifRange);
                verifyResumeResponse(resp, probeFrom);
                byte[] got = readExact(src, OVERLAP);
                byte[] had = new byte[OVERLAP];
                in.seek(probeFrom);
                in.readFully(had);
                if (!Arrays.equals(got, had)) {
                    throw new StitchMismatch("64 KiB overlap probe mismatch (DAI re-stitched)");
                }
                synchronized (lock) {
                    rangeOverlapVerified = true;
                }
                return true;
            } catch (StitchMismatch e) {
                store.markHostSequentialOnly(url, e.getMessage());
                synchronized (lock) {
                    rangeMode = RangeMode.SEQUENTIAL_ONLY;
                    lock.notifyAll();
                }
                return false;
            } catch (IOException e) {
                return false;
            }
        }

        private String validator() {
            if (etag != null && !etag.isEmpty() && !etag.startsWith("W/")) {
                return etag;
            }
            if (lastModified != null && !lastModified.isEmpty()) {
                return lastModified;
            }
            return null;
        }

        private void checkCancelled() throws IOException {
            synchronized (lock) {
                if (cancelled) {
                    throw new InterruptedIOException("cancelled");
                }
            }
        }

        private static final class Sidecar {
            final long binBytes;
            final long durationUs;
            final EditMap map;

            Sidecar(long binBytes, long durationUs, EditMap map) {
                this.binBytes = binBytes;
                this.durationUs = durationUs;
                this.map = map;
            }
        }

        private Sidecar loadSidecar(long expectedBinBytes) {
            try {
                String json = new String(Files.readAllBytes(sidecarFile.toPath()), StandardCharsets.UTF_8).trim();
                if (!json.startsWith("{\"binBytes\":") || !json.endsWith("}")) {
                    return null;
                }
                int comma1 = json.indexOf(',', 12);
                if (comma1 < 0) {
                    return null;
                }
                long binBytes = Long.parseLong(json.substring(12, comma1).trim());
                if (binBytes != expectedBinBytes) {
                    return null;
                }
                int durKey = json.indexOf("\"durationUs\":", comma1);
                if (durKey < 0) {
                    return null;
                }
                int durValStart = durKey + 13;
                int comma2 = json.indexOf(',', durValStart);
                if (comma2 < 0) {
                    return null;
                }
                long durationUs = Long.parseLong(json.substring(durValStart, comma2).trim());
                int mapKey = json.indexOf("\"map\":", comma2);
                if (mapKey < 0) {
                    return null;
                }
                String mapJson = json.substring(mapKey + 6, json.length() - 1).trim();
                EditMap map = EditMap.fromJson(mapJson);
                if (!map.isFinal) {
                    return null;
                }
                return new Sidecar(binBytes, Math.max(0, durationUs), map);
            } catch (Exception e) {
                return null;
            }
        }

        private void persistSidecar(EditMap map, long binBytes, long durationUs) {
            if (map == null) {
                return;
            }
            String json = "{\"binBytes\":" + binBytes
                    + ",\"durationUs\":" + Math.max(0, durationUs)
                    + ",\"map\":" + map.toJson() + "}";
            File tmp = new File(sidecarFile.getParentFile(), sidecarFile.getName() + ".tmp");
            try {
                Files.write(tmp.toPath(), json.getBytes(StandardCharsets.UTF_8));
                if (!tmp.renameTo(sidecarFile)) {
                    Files.write(sidecarFile.toPath(), json.getBytes(StandardCharsets.UTF_8));
                    tmp.delete();
                }
            } catch (IOException e) {
                tmp.delete();
                log.log("stream: " + name + ": sidecar write: " + e);
            }
        }

        private void notifyEditMap(EditMap map, boolean settled) {
            if (listener != null) {
                listener.onEditMapUpdated(this, map, settled);
            }
        }

        private static byte[] readExact(Source src, int need) throws IOException {
            byte[] b = new byte[need];
            int k = 0;
            while (k < need) {
                int n = src.read(b, k, need - k);
                if (n < 0) {
                    throw new StitchMismatch("range stream ended early");
                }
                k += n;
            }
            return b;
        }

        private static byte[] readExactOrEof(Source src, byte[] scratch, int need) throws IOException {
            int k = 0;
            while (k < need) {
                int n = src.read(scratch, k, need - k);
                if (n < 0) {
                    return null;
                }
                k += n;
            }
            return scratch;
        }

        private static final class StitchMismatch extends IOException {
            StitchMismatch(String message) {
                super(message);
            }
        }

        // --- Reading from the sparse backing file ----------------------------------------------

        private long awaitAvailable(long pos) throws IOException {
            synchronized (lock) {
                playheadByte = pos;
                lock.notifyAll();
                try {
                    while (true) {
                        if (notMp3) {
                            throw new Unavailable("not an MP3 stream: " + notMp3Reason, null);
                        }
                        if (totalLength >= 0 && pos >= totalLength) {
                            return -1;
                        }
                        if (pos < sequentialWritten) {
                            return sequentialWritten - pos;
                        }
                        int block = (int) (pos / BLOCK_SIZE);
                        if (completeBlocks.get(block)) {
                            long blockEnd = Math.min(
                                    totalLength >= 0 ? totalLength : Long.MAX_VALUE,
                                    (long) (block + 1) * BLOCK_SIZE);
                            return blockEnd - pos;
                        }
                        if (complete) {
                            return -1;
                        }
                        if (failure != null || cancelled) {
                            throw new Unavailable("fetch stopped at " + sequentialWritten, failure);
                        }
                        maybeRequestRangeJumpLocked(pos);
                        lock.wait(200);
                    }
                } catch (InterruptedException e) {
                    throw new InterruptedIOException();
                }
            }
        }

        /** Player read handle over the canonical backing file. */
        public final class Reader implements Closeable {
            private RandomAccessFile in;

            public long length() {
                synchronized (lock) {
                    return totalLength;
                }
            }

            public int read(long pos, byte[] b, int off, int len) throws IOException {
                long avail = awaitAvailable(pos);
                if (avail < 0) {
                    return -1;
                }
                int n = (int) Math.min(len, avail);
                if (in == null) {
                    in = new RandomAccessFile(binFile, "r");
                }
                in.seek(pos);
                in.readFully(b, off, n);
                return n;
            }

            @Override
            public void close() throws IOException {
                if (in != null) {
                    in.close();
                    in = null;
                }
            }
        }
    }
}
