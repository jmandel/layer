package dev.mandel.antennapod.adcut;

import java.io.Closeable;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Locale;

/**
 * A streamed episode, fetched once from start to end into a file that the player reads
 * from while it grows. When the file is complete it is analysed exactly like a download
 * ({@link AdRemover#analyze}); if spans are to be cut, the player is served the cut file's
 * bytes ({@link CutLayout}) instead of the stitched ones, so it plays, seeks, times and
 * saves positions on the programme's timeline, as with a cut download.
 * <p>
 * The player never reads the network for an MP3 it is served from here: every byte it
 * plays is a byte that was analysed, whatever it seeks to and whenever. A fetch that drops
 * is resumed with a range request that re-reads the last 64 KiB and must find them
 * unchanged (and the same total length); otherwise the fetch fails, no verdict comes, and
 * reads past what was fetched report {@link Unavailable}.
 */
public final class StreamFile {
    /** The network side: one request for the resource from a position to its end. */
    public interface Source extends Closeable {
        /** Opens the resource at [position]; returns the number of bytes from there to its end, -1 if unknown. */
        long open(long position) throws IOException;

        /** Up to [len] bytes, -1 at the end. */
        int read(byte[] b, int off, int len) throws IOException;
    }

    public interface SourceFactory {
        Source create();
    }

    public interface Log {
        void log(String line);
    }

    public interface Listener {
        /** Called on the fetch thread when the analysis is done. */
        void onVerdict(StreamFile file);
    }

    /** What the player is served. */
    public enum Kind {
        /** Not an MP3 this can handle (or the start couldn't be fetched): read the network as usual. */
        PASS,
        /** The file as fetched. */
        RAW,
        /** The file without the inserted spans. */
        CUT
    }

    /** The analysis of the complete file; layout is null when nothing is cut. */
    public static final class Verdict {
        public final InsertedAudio.Plan plan;
        public final CutLayout layout;

        Verdict(InsertedAudio.Plan plan, CutLayout layout) {
            this.plan = plan;
            this.layout = layout;
        }
    }

    /** A read past the fetched bytes after the fetch failed. */
    public static final class Unavailable extends IOException {
        Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }

    static final int OVERLAP = 65536;
    static final int RETRIES = 3;
    /** Bytes after the ID3 tag in which the first frame must be found ({@link Mp3Stream#parse}), plus three frames. */
    static final int PROBE_BYTES = 65536 + 3 * 1441 + 4;
    static final long MAX_TAG = 32L << 20;

    private static final int UNKNOWN = 0;
    private static final int YES = 1;
    private static final int NO = -1;

    public final String url;
    public final String name;
    final String key;
    final File part;
    final File done;
    final File feed;
    private final SourceFactory sources;
    private final InsertedAudio.Rules rules = new InsertedAudio.Rules();
    private final Log log;
    private final Listener listener;
    long retryDelayMs = 1000;

    private long written;
    private long total = -1;
    private boolean complete;
    private IOException failure;
    private int mp3 = UNKNOWN;
    private String notMp3;
    private Verdict verdict;
    private boolean cancelled;
    private boolean rawBeforeVerdict;
    private Thread thread;

    StreamFile(File dir, String key, String url, String name, SourceFactory sources, double feedSeconds,
               Log log, Listener listener) {
        this.url = url;
        this.name = name;
        this.key = key;
        this.part = new File(dir, key + ".part");
        this.done = new File(dir, key + ".mp3");
        this.feed = new File(dir, key + ".feed");
        this.sources = sources;
        this.log = log;
        this.listener = listener;
        rules.expectedSeconds = feedSeconds(feedSeconds);
    }

    /**
     * The feed's duration as first seen (non-zero) for this URL: once the episode is played cut,
     * the database holds the cut length, and once played uncut the stitched length.
     */
    private double feedSeconds(double now) {
        try {
            if (feed.exists()) {
                double first = Double.parseDouble(
                        new String(Files.readAllBytes(feed.toPath()), StandardCharsets.US_ASCII));
                if (first > 0 || now <= 0) {
                    return first;
                }
            }
            Files.write(feed.toPath(), Double.toString(Math.max(0, now)).getBytes(StandardCharsets.US_ASCII));
        } catch (IOException | NumberFormatException e) {
            log.log("stream: " + name + ": feed duration file: " + e);
        }
        return Math.max(0, now);
    }

    synchronized void start() {
        thread = new Thread(this::run, "InsertedAudio stream");
        thread.setDaemon(true);
        thread.start();
    }

    synchronized void cancel() {
        if (!complete && !cancelled) {
            cancelled = true;
            notifyAll();
            log.log("stream: " + name + ": fetch cancelled at " + mb(written));
        }
    }

    /** Whether this can still serve the URL (else a new fetch should start); a known non-MP3 stays known. */
    synchronized boolean usable() {
        return mp3 == NO || !cancelled && (complete ? done.exists() : failure == null);
    }

    synchronized boolean fetching() {
        return !complete && !cancelled && failure == null;
    }

    public synchronized Verdict verdict() {
        return verdict;
    }

    /** Whether a player was served the stitched file because the verdict wasn't ready yet. */
    public synchronized boolean servedRawBeforeVerdict() {
        return rawBeforeVerdict;
    }

    /**
     * Decides what a new player session is served: waits until the stream is known to be an
     * MP3 and, up to [holdMs] in all, for the verdict. {@link Kind#RAW} without a verdict
     * marks the file so that the listener can reload the player when the verdict comes.
     */
    public synchronized Kind choose(long holdMs) throws InterruptedIOException {
        long deadline = System.currentTimeMillis() + holdMs;
        try {
            while (mp3 == UNKNOWN && failure == null && !cancelled && System.currentTimeMillis() < deadline) {
                wait(Math.max(1, deadline - System.currentTimeMillis()));
            }
            if (mp3 != YES) {
                String why = notMp3 != null ? notMp3 : failure != null ? "fetch failed: " + failure.getMessage()
                        : cancelled ? "cancelled" : "start not fetched in time";
                log.log("stream: " + name + ": played as usual (" + why + ")");
                if (mp3 != NO) {
                    cancel();
                }
                return Kind.PASS;
            }
            while (verdict == null && failure == null && !cancelled && System.currentTimeMillis() < deadline) {
                wait(Math.max(1, deadline - System.currentTimeMillis()));
            }
        } catch (InterruptedException e) {
            throw new InterruptedIOException();
        }
        if (verdict != null && verdict.layout != null) {
            log.log("stream: " + name + ": playing cut, " + verdict.plan);
            return Kind.CUT;
        }
        if (verdict == null && failure == null && !cancelled) {
            rawBeforeVerdict = true;
            log.log(String.format(Locale.US, "stream: %s: verdict not ready after %d s (%s of %s fetched), "
                    + "playing as fetched until it is", name, holdMs / 1000, mb(written), mb(total)));
        } else {
            log.log("stream: " + name + ": playing as fetched"
                    + (verdict != null ? "" : failure != null ? " (fetch failed)" : " (cancelled)"));
        }
        return Kind.RAW;
    }

    public Reader reader(Kind kind) {
        if (kind == Kind.PASS) {
            throw new IllegalArgumentException();
        }
        synchronized (this) {
            return new Reader(kind == Kind.CUT ? verdict.layout : null);
        }
    }

    // --- fetching ----------------------------------------------------------------------------------

    private void run() {
        long t0 = System.currentTimeMillis();
        try {
            if (done.exists()) {
                synchronized (this) {
                    written = done.length();
                    total = written;
                    complete = true;
                    notifyAll();
                }
                probe();
            } else {
                fetch();
            }
            if (!isMp3()) {
                return;
            }
            long t1 = System.currentTimeMillis();
            Verdict v = analyse();
            synchronized (this) {
                verdict = v;
                notifyAll();
            }
            log.log(String.format(Locale.US, "stream: %s: %s (%s in %.1f s, analysed in %d ms)", name, v.plan,
                    mb(done.length()), (t1 - t0) / 1000.0, System.currentTimeMillis() - t1));
            if (listener != null) {
                listener.onVerdict(this);
            }
        } catch (IOException | RuntimeException e) {
            synchronized (this) {
                if (cancelled) {
                    return;
                }
                failure = e instanceof IOException ? (IOException) e : new IOException(e);
                notifyAll();
            }
            log.log("stream: " + name + ": no verdict: " + e);
        } finally {
            synchronized (this) {
                if (cancelled || mp3 == NO) {
                    part.delete();
                }
                if (mp3 == NO) {
                    done.delete();
                }
            }
        }
    }

    private synchronized boolean isMp3() {
        return mp3 == YES;
    }

    private void fetch() throws IOException {
        part.delete();
        byte[] buf = new byte[65536];
        int attempt = 0;
        try (RandomAccessFile out = new RandomAccessFile(part, "rw")) {
            while (true) {
                long from;
                synchronized (this) {
                    from = Math.max(0, written - OVERLAP);
                }
                try (Source src = sources.create()) {
                    long remaining = src.open(from);
                    long length = remaining < 0 ? -1 : from + remaining;
                    synchronized (this) {
                        if (written > 0 && total != length) {
                            throw new IOException("length changed on resume: " + total + " -> " + length);
                        }
                        total = length;
                    }
                    verifyOverlap(src, out, from);
                    int n;
                    while ((n = src.read(buf, 0, buf.length)) >= 0) {
                        checkCancelled();
                        out.seek(written);
                        out.write(buf, 0, n);
                        synchronized (this) {
                            written += n;
                            notifyAll();
                        }
                        if (mp3 == UNKNOWN && written >= probeNeeds(out)) {
                            probe();
                            if (mp3 == NO) {
                                return;
                            }
                        }
                    }
                    if (total >= 0 && written != total) {
                        throw new IOException("ended at " + written + " of " + total);
                    }
                    break;
                } catch (ResumeMismatch e) {
                    throw e;
                } catch (IOException e) {
                    checkCancelled();
                    if (written == 0 || ++attempt > RETRIES) {
                        throw e;
                    }
                    log.log("stream: " + name + ": fetch dropped at " + mb(written) + " (" + e.getMessage()
                            + "), resuming");
                    try {
                        Thread.sleep(retryDelayMs * attempt);
                    } catch (InterruptedException ie) {
                        throw new InterruptedIOException();
                    }
                }
            }
        }
        if (!part.renameTo(done)) {
            throw new IOException("rename failed: " + part);
        }
        synchronized (this) {
            total = written;
            complete = true;
            notifyAll();
        }
        if (mp3 == UNKNOWN) {
            probe();
        }
    }

    private static final class ResumeMismatch extends IOException {
        ResumeMismatch(String message) {
            super(message);
        }
    }

    /** On resume, the bytes before the resume point must come back as they were. */
    private void verifyOverlap(Source src, RandomAccessFile out, long from) throws IOException {
        int need = (int) (written - from);
        if (need <= 0) {
            return;
        }
        byte[] got = new byte[need];
        int k = 0;
        while (k < need) {
            int n = src.read(got, k, need - k);
            if (n < 0) {
                throw new ResumeMismatch("resumed stream ended early");
            }
            k += n;
        }
        byte[] had = new byte[need];
        out.seek(from);
        out.readFully(had);
        if (!Arrays.equals(got, had)) {
            throw new ResumeMismatch("resumed stream differs from what was fetched");
        }
    }

    private void checkCancelled() throws IOException {
        synchronized (this) {
            if (cancelled) {
                throw new InterruptedIOException("cancelled");
            }
        }
    }

    private long probeNeeds(RandomAccessFile out) throws IOException {
        if (written < 10) {
            return Long.MAX_VALUE;
        }
        byte[] h = new byte[10];
        out.seek(0);
        out.readFully(h);
        return Mp3Stream.id3v2Size(ByteBuffer.wrap(h)) + (long) PROBE_BYTES;
    }

    /** Decides from the start of the file whether it is an MP3 this can analyse. */
    private void probe() throws IOException {
        File f;
        long n;
        synchronized (this) {
            f = complete ? done : part;
            n = written;
        }
        String why = null;
        byte[] head = new byte[(int) Math.min(n, 10)];
        try (RandomAccessFile in = new RandomAccessFile(f, "r")) {
            in.readFully(head);
            long need = head.length < 10 ? n : Mp3Stream.id3v2Size(ByteBuffer.wrap(head)) + (long) PROBE_BYTES;
            if (need > MAX_TAG) {
                why = "ID3 tag too large";
            } else if (total > Integer.MAX_VALUE) {
                why = "file too large";
            } else {
                byte[] prefix = new byte[(int) Math.min(n, need)];
                in.seek(0);
                in.readFully(prefix);
                Mp3Stream s = Mp3Stream.parse(ByteBuffer.wrap(prefix));
                why = s.unsupported;
            }
        }
        synchronized (this) {
            mp3 = why == null ? YES : NO;
            notMp3 = why;
            notifyAll();
        }
        if (why != null) {
            log.log("stream: " + name + ": not analysed: " + why);
        }
    }

    private Verdict analyse() throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(done, "r"); FileChannel ch = raf.getChannel()) {
            MappedByteBuffer b = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
            Mp3Stream s = Mp3Stream.parse(b);
            InsertedAudio.Plan plan = AdRemover.analyze(b, s, rules);
            return new Verdict(plan, plan.cut.isEmpty() ? null : CutLayout.of(b, s, plan));
        }
    }

    static String mb(long bytes) {
        return bytes < 0 ? "?" : String.format(Locale.US, "%.1f MB", bytes / 1e6);
    }

    // --- reading -----------------------------------------------------------------------------------

    /** Waits until bytes at [pos] are fetched; returns how many, or -1 at the end. */
    private synchronized long available(long pos) throws IOException {
        try {
            while (!complete && written <= pos && failure == null && !cancelled) {
                wait();
            }
        } catch (InterruptedException e) {
            throw new InterruptedIOException();
        }
        if (written > pos) {
            return written - pos;
        }
        if (complete) {
            return -1;
        }
        throw new Unavailable("fetch stopped at " + written, failure);
    }

    private synchronized File file() {
        return complete ? done : part;
    }

    /** One player session's view: the file as fetched, or the cut layout over the complete file. */
    public final class Reader implements Closeable {
        private final CutLayout layout;
        private RandomAccessFile in;

        Reader(CutLayout layout) {
            this.layout = layout;
        }

        /** Total length of what is served, -1 if not known. */
        public long length() {
            if (layout != null) {
                return layout.length;
            }
            synchronized (StreamFile.this) {
                return total;
            }
        }

        public int read(long pos, byte[] b, int off, int len) throws IOException {
            if (layout != null) {
                return layout.read(pos, b, off, len, this::readFully);
            }
            long avail = available(pos);
            if (avail < 0) {
                return -1;
            }
            int n = (int) Math.min(len, avail);
            readFully(pos, b, off, n);
            return n;
        }

        private void readFully(long pos, byte[] b, int off, int len) throws IOException {
            if (in == null) {
                try {
                    in = new RandomAccessFile(file(), "r");
                } catch (FileNotFoundException e) {
                    in = new RandomAccessFile(file(), "r"); // renamed from .part meanwhile
                }
            }
            in.seek(pos);
            in.readFully(b, off, len);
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
