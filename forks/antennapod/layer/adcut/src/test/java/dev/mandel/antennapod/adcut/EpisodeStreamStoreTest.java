package dev.mandel.antennapod.adcut;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.mandel.antennapod.adcut.AdRemoverTest.Builder;
import dev.mandel.antennapod.adcut.AdRemoverTest.Enc;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class EpisodeStreamStoreTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final Enc PROG = new Enc().seed(1);
    private static final Enc AD_RES = new Enc().seed(2);

    /** Minimal HTTP client adapter backed by HttpURLConnection for real mock-HTTP tests. */
    private static EpisodeStreamStore.SourceFactory httpSources() {
        return url -> new EpisodeStreamStore.Source() {
            private HttpURLConnection c;
            private InputStream in;

            @Override
            public EpisodeStreamStore.OpenResponse open(long position, String ifRange) throws IOException {
                c = (HttpURLConnection) URI.create(url).toURL().openConnection();
                c.setInstanceFollowRedirects(true);
                if (position > 0) {
                    c.setRequestProperty("Range", "bytes=" + position + "-");
                    if (ifRange != null) {
                        c.setRequestProperty("If-Range", ifRange);
                    }
                }
                int code = c.getResponseCode();
                if (code >= 400) {
                    throw new IOException("HTTP " + code);
                }
                in = c.getInputStream();
                long cl = c.getContentLengthLong();
                String cr = c.getHeaderField("Content-Range");
                long total = -1;
                if (cr != null && cr.contains("/")) {
                    total = Long.parseLong(cr.substring(cr.lastIndexOf('/') + 1).trim());
                } else if (code == 200 && position == 0) {
                    total = cl;
                }
                String ar = c.getHeaderField("Accept-Ranges");
                boolean accepts = code == 206 || (ar != null && ar.contains("bytes"));
                return new EpisodeStreamStore.OpenResponse(
                        code, cl, total,
                        c.getHeaderField("ETag"), c.getHeaderField("Last-Modified"),
                        accepts, c.getURL().toString());
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                return in.read(b, off, len);
            }

            @Override
            public void close() {
                if (c != null) {
                    c.disconnect();
                }
            }
        };
    }

    @Test
    public void fastRangeSeekWithIfRangeAndOverlapPasses() throws Exception {
        byte[] data = new Builder().id3("TIT2").run(PROG, AdRemoverTest.framesFor(240), 0, 129).build();
        CountDownLatch gate = new CountDownLatch(1);
        List<String> seenIfRanges = new CopyOnWriteArrayList<>();
        AtomicInteger headCount = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/ep.mp3", ex -> {
            if ("HEAD".equals(ex.getRequestMethod())) {
                headCount.incrementAndGet();
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            String range = ex.getRequestHeaders().getFirst("Range");
            String ifRange = ex.getRequestHeaders().getFirst("If-Range");
            if (ifRange != null) {
                seenIfRanges.add(ifRange);
            }
            ex.getResponseHeaders().set("ETag", "\"v1-etag\"");
            ex.getResponseHeaders().set("Accept-Ranges", "bytes");
            if (range != null && range.startsWith("bytes=")) {
                long from = Long.parseLong(range.substring(6, range.indexOf('-')));
                long len = data.length - from;
                ex.getResponseHeaders().set("Content-Range", "bytes " + from + "-" + (data.length - 1) + "/" + data.length);
                ex.sendResponseHeaders(206, len);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(data, (int) from, (int) len);
                }
            } else {
                ex.sendResponseHeaders(200, data.length);
                try (OutputStream out = ex.getResponseBody()) {
                    int firstChunk = Math.min(256 * 1024, data.length);
                    out.write(data, 0, firstChunk);
                    out.flush();
                    gate.await(5, TimeUnit.SECONDS);
                    out.write(data, firstChunk, data.length - firstChunk);
                } catch (InterruptedException ignore) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/ep.mp3";
            EpisodeStreamStore store = new EpisodeStreamStore(tmp.newFolder(), 3, null, null);
            EpisodeStreamStore.EpisodeStream s = store.open(url, "ep", httpSources(), 240, false);

            // Clean programme starts immediately without waiting for EOF (gate still closed!)
            long t0 = System.currentTimeMillis();
            assertEquals(EpisodeStreamStore.ProbeOutcome.STREAM, s.awaitInitialProbe(3_000));
            assertTrue("clean programme should start quickly", System.currentTimeMillis() - t0 < 1_500);
            assertEquals(0, headCount.get());
            assertEquals(EpisodeStreamStore.RangeMode.RANGE_ENABLED, s.rangeMode());
            assertFalse("duration must not be settled before EOF (mid/post-rolls unknown)", s.isDurationSettled());

            // Seek far ahead (> 512 KiB beyond sequential cursor) while sequential fetch is gated!
            int seekPos = Math.min(data.length - 4096, 1_500_000);
            byte[] got = new byte[4096];
            try (EpisodeStreamStore.EpisodeStream.Reader r = s.openReader()) {
                int k = 0;
                while (k < got.length) {
                    int n = r.read(seekPos + k, got, k, got.length - k);
                    assertTrue(n > 0);
                    k += n;
                }
            }
            assertArrayEquals(Arrays.copyOfRange(data, seekPos, seekPos + got.length), got);
            assertTrue("If-Range should send captured ETag", seenIfRanges.contains("\"v1-etag\""));
        } finally {
            gate.countDown();
            server.stop(0);
        }
    }

    @Test
    public void daiMutationAutoDegradesHostToSequentialOnly() throws Exception {
        byte[] data = new Builder().id3("TIT2").run(PROG, AdRemoverTest.framesFor(240), 0, 129).build();
        byte[] mutated = data.clone();
        // Mutate bytes everywhere so any 64 KiB overlap probe catches a DAI re-stitch
        for (int i = 0; i < mutated.length; i++) {
            mutated[i] ^= 0x55;
        }
        CountDownLatch gate = new CountDownLatch(1);
        AtomicBoolean rangeRequested = new AtomicBoolean(false);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/dai.mp3", ex -> {
            String range = ex.getRequestHeaders().getFirst("Range");
            // Even a reused/static ETag on a mutating DAI CDN must be caught by 64 KiB overlap probe!
            ex.getResponseHeaders().set("ETag", "\"static-dai-etag\"");
            ex.getResponseHeaders().set("Accept-Ranges", "bytes");
            if (range != null && range.startsWith("bytes=")) {
                rangeRequested.set(true);
                long from = Long.parseLong(range.substring(6, range.indexOf('-')));
                long len = mutated.length - from;
                ex.getResponseHeaders().set("Content-Range",
                        "bytes " + from + "-" + (mutated.length - 1) + "/" + mutated.length);
                ex.sendResponseHeaders(206, len);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(mutated, (int) from, (int) len);
                } catch (IOException ignore) {
                    // Client disconnects immediately after detecting 64 KiB overlap mismatch
                } finally {
                    gate.countDown();
                }
            } else {
                ex.sendResponseHeaders(200, data.length);
                try (OutputStream out = ex.getResponseBody()) {
                    int firstChunk = Math.min(256 * 1024, data.length);
                    out.write(data, 0, firstChunk);
                    out.flush();
                    gate.await(5, TimeUnit.SECONDS);
                    out.write(data, firstChunk, data.length - firstChunk);
                } catch (InterruptedException ignore) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/dai.mp3";
            EpisodeStreamStore store = new EpisodeStreamStore(tmp.newFolder(), 3, null, null);
            EpisodeStreamStore.EpisodeStream s = store.open(url, "dai", httpSources(), 240, false);
            assertEquals(EpisodeStreamStore.ProbeOutcome.STREAM, s.awaitInitialProbe(3_000));

            int seekPos = 1_500_000;
            byte[] got = new byte[4096];
            try (EpisodeStreamStore.EpisodeStream.Reader r = s.openReader()) {
                int k = 0;
                while (k < got.length) {
                    int n = r.read(seekPos + k, got, k, got.length - k);
                    assertTrue(n > 0);
                    k += n;
                }
            }
            assertTrue("Range attempt should have run", rangeRequested.get());
            assertEquals(EpisodeStreamStore.RangeMode.SEQUENTIAL_ONLY, s.rangeMode());
            assertTrue(store.isHostSequentialOnly(url));
            // Must serve canonical sequential bytes, NEVER the mutated DAI bytes!
            assertArrayEquals(Arrays.copyOfRange(data, seekPos, seekPos + got.length), got);
        } finally {
            gate.countDown();
            server.stop(0);
        }
    }

    @Test
    public void preRollProbeResolvesBeforeEofAndChapterStreamReusesSingleFetch() throws Exception {
        byte[] data = new Builder().id3("TIT2", "CHAP")
                .run(AD_RES, AdRemoverTest.framesFor(25), 0, 0)
                .run(PROG, AdRemoverTest.framesFor(240), 129, 129)
                .build();
        AtomicInteger getCount = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/preroll.mp3", ex -> {
            getCount.incrementAndGet();
            ex.getResponseHeaders().set("ETag", "\"p1\"");
            ex.getResponseHeaders().set("Accept-Ranges", "bytes");
            ex.sendResponseHeaders(200, data.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(data);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/preroll.mp3";
            EpisodeStreamStore store = new EpisodeStreamStore(tmp.newFolder(), 3, null, null);
            EpisodeStreamStore.EpisodeStream s = store.open(url, "preroll", httpSources(), 240, false);

            assertEquals(EpisodeStreamStore.ProbeOutcome.STREAM, s.awaitInitialProbe(3_000));
            // Pre-roll must already be detected in EditMap (even with CHAP in ID3!)
            assertFalse("pre-roll should be in EditMap immediately after probe", s.editMap().isEmpty());
            assertEquals(0L, s.editMap().activeSpans.get(0).startUs);
            assertEquals(25.0, s.editMap().activeSpans.get(0).endUs / 1e6, 0.5);

            // Chapter stream reads header bytes from the SAME store with zero additional HTTP GETs
            try (InputStream chapIn = store.peek(url).openChapterStream()) {
                assertNotNull(chapIn);
                byte[] head = new byte[10];
                assertEquals(10, chapIn.read(head));
                assertEquals('I', head[0]);
                assertEquals('D', head[1]);
                assertEquals('3', head[2]);
            }
            assertEquals("single canonical GET must serve player + analyzer + chapters", 1, getCount.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void slowPreRollRespectsMaxProbeCapWithoutStalling() throws Exception {
        byte[] data = new Builder().id3("TIT2")
                .run(AD_RES, AdRemoverTest.framesFor(60), 0, 0)
                .run(PROG, AdRemoverTest.framesFor(240), 129, 129)
                .build();
        CountDownLatch gate = new CountDownLatch(1);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/slow.mp3", ex -> {
            ex.sendResponseHeaders(200, data.length);
            try (OutputStream out = ex.getResponseBody()) {
                // Send only first 80 KiB (~5s of pre-roll), then pause
                out.write(data, 0, 80_000);
                out.flush();
                gate.await(5, TimeUnit.SECONDS);
                out.write(data, 80_000, data.length - 80_000);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/slow.mp3";
            EpisodeStreamStore store = new EpisodeStreamStore(tmp.newFolder(), 3, null, null);
            EpisodeStreamStore.EpisodeStream s = store.open(url, "slow", httpSources(), 240, false);

            long t0 = System.currentTimeMillis();
            // Cap probe at 400 ms: must return STREAM promptly without stalling for full pre-roll
            assertEquals(EpisodeStreamStore.ProbeOutcome.STREAM, s.awaitInitialProbe(400));
            long elapsed = System.currentTimeMillis() - t0;
            assertTrue("probe should return near 400ms cap, took " + elapsed, elapsed >= 300 && elapsed < 1500);
            assertFalse("duration should not be marked settled while pre-roll is unresolved", s.isDurationSettled());
        } finally {
            gate.countDown();
            server.stop(0);
        }
    }

    @Test
    public void slowFirstByteStillStreamsFromStore() throws Exception {
        byte[] data = new Builder().id3("TIT2")
                .run(AD_RES, AdRemoverTest.framesFor(60), 0, 0)
                .run(PROG, AdRemoverTest.framesFor(240), 129, 129)
                .build();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/late.mp3", ex -> {
            try {
                Thread.sleep(1_200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ex.sendResponseHeaders(200, data.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(data);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/late.mp3";
            EpisodeStreamStore store = new EpisodeStreamStore(tmp.newFolder(), 3, null, null);
            EpisodeStreamStore.EpisodeStream s = store.open(url, "late", httpSources(), 240, false);

            long t0 = System.currentTimeMillis();
            assertEquals(EpisodeStreamStore.ProbeOutcome.STREAM, s.awaitInitialProbe(400));
            long elapsed = System.currentTimeMillis() - t0;
            assertTrue("probe should wait for the first frames, took " + elapsed, elapsed >= 1_000);
            assertTrue("store must stay usable", s.usable());
            long deadline = System.currentTimeMillis() + 5_000;
            while (s.editMap().isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertFalse("pre-roll must still be found after a slow start", s.editMap().isEmpty());
        } finally {
            server.stop(0);
        }
    }
}
