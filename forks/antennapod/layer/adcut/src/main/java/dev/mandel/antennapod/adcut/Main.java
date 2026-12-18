package dev.mandel.antennapod.adcut;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Command line for measuring the heuristic on downloaded files:
 * {@code [--expected SECONDS] FILE...} prints the plan per file;
 * {@code [--expected SECONDS] cut IN OUT} also writes the result;
 * {@code [--expected SECONDS] stream URL DIR [USER-AGENT]} fetches the URL the way a streamed
 * episode is ({@link StreamCache}), with a reader following the fetch, and writes what the
 * player would be served to DIR/served.mp3.
 */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) throws Exception {
        InsertedAudio.Rules rules = new InsertedAudio.Rules();
        int a = 0;
        if (args.length > 1 && args[0].equals("--expected")) {
            rules.expectedSeconds = Double.parseDouble(args[1]);
            a = 2;
        }
        if (args.length == a + 3 && args[a].equals("cut")) {
            try (RandomAccessFile raf = new RandomAccessFile(args[a + 1], "r"); FileChannel ch = raf.getChannel();
                 FileOutputStream out = new FileOutputStream(args[a + 2])) {
                MappedByteBuffer b = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
                InsertedAudio.Plan plan = AdRemover.analyze(b, rules);
                System.out.println(plan);
                if (!plan.cut.isEmpty()) {
                    AdRemover.write(b, Mp3Stream.parse(b), plan, out.getChannel());
                }
            }
            return;
        }
        if (args.length >= a + 3 && args[a].equals("stream")) {
            stream(args[a + 1], new File(args[a + 2]), args.length > a + 3 ? args[a + 3] : null,
                    rules.expectedSeconds);
            return;
        }
        for (int k = a; k < args.length; k++) {
            System.out.println(args[k] + ": " + AdRemover.analyze(new File(args[k]), rules));
        }
    }

    private static void stream(String url, File dir, String userAgent, double expected) throws Exception {
        long t0 = System.currentTimeMillis();
        StreamCache cache = new StreamCache(dir, 3,
                line -> System.out.printf("%6.1f s  %s%n", (System.currentTimeMillis() - t0) / 1000.0, line), null);
        StreamFile f = cache.open(url, "harness", () -> new HttpSource(url, userAgent), expected);
        StreamFile.Kind kind = f.choose(10_000);
        System.out.println("served: " + kind);
        if (kind == StreamFile.Kind.PASS) {
            return;
        }
        long pos = 0;
        byte[] buf = new byte[1 << 16];
        try (StreamFile.Reader raw = f.reader(StreamFile.Kind.RAW)) {
            int n;
            while ((n = raw.read(pos, buf, 0, buf.length)) >= 0) {
                pos += n;
            }
        }
        while (f.verdict() == null && f.usable()) {
            Thread.sleep(50);
        }
        if (f.verdict() == null) {
            return;
        }
        StreamFile.Kind now = f.verdict().layout != null ? StreamFile.Kind.CUT : StreamFile.Kind.RAW;
        try (StreamFile.Reader r = f.reader(now); FileOutputStream out = new FileOutputStream(new File(dir, "served.mp3"))) {
            pos = 0;
            int n;
            while ((n = r.read(pos, buf, 0, buf.length)) >= 0) {
                out.write(buf, 0, n);
                pos += n;
            }
        }
        System.out.println("fetched " + f.done.getName() + ", served " + now + " (" + pos + " bytes) to served.mp3");
    }

    /** Plain HttpURLConnection with a range request, for measuring on a desktop. */
    private static final class HttpSource implements StreamFile.Source {
        private final String url;
        private final String userAgent;
        private java.net.HttpURLConnection c;
        private java.io.InputStream in;

        HttpSource(String url, String userAgent) {
            this.url = url;
            this.userAgent = userAgent;
        }

        @Override
        public long open(long position) throws java.io.IOException {
            c = (java.net.HttpURLConnection) java.net.URI.create(url).toURL().openConnection();
            c.setInstanceFollowRedirects(true);
            if (userAgent != null) {
                c.setRequestProperty("User-Agent", userAgent);
            }
            if (position > 0) {
                c.setRequestProperty("Range", "bytes=" + position + "-");
            }
            int code = c.getResponseCode();
            if (code >= 400 || (position > 0 && code != 206)) {
                throw new java.io.IOException("HTTP " + code);
            }
            in = c.getInputStream();
            return c.getContentLengthLong();
        }

        @Override
        public int read(byte[] b, int off, int len) throws java.io.IOException {
            return in.read(b, off, len);
        }

        @Override
        public void close() {
            if (c != null) {
                c.disconnect();
            }
        }
    }
}
