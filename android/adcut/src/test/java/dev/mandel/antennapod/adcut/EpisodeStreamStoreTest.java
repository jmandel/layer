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
            assertFalse("Stage 2 post-sync window should resolve 0:00 pre-roll before playback starts",
                    s.editMap().isEmpty());
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void warmCacheSidecarReturnsImmediatelyAndRebuildsIndexLazily() throws Exception {
        byte[] data = new Builder().id3("TIT2")
                .run(AD_RES, AdRemoverTest.framesFor(30), 0, 0)
                .run(PROG, AdRemoverTest.framesFor(240), 129, 129)
                .build();
        java.io.File cacheDir = tmp.newFolder();
        String url = "https://example.com/warm-cache.mp3";
        CountDownLatch coldSettled = new CountDownLatch(1);

        EpisodeStreamStore coldStore = new EpisodeStreamStore(cacheDir, 3, null, (stream, map, settled) -> {
            if (settled) {
                coldSettled.countDown();
            }
        });
        EpisodeStreamStore.SourceFactory memSources = u -> new EpisodeStreamStore.Source() {
            private int pos;

            @Override
            public EpisodeStreamStore.OpenResponse open(long position, String ifRange) {
                pos = (int) position;
                return new EpisodeStreamStore.OpenResponse(200, data.length, data.length, "\"w1\"", null, true, u);
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= data.length) {
                    return -1;
                }
                int n = Math.min(len, data.length - pos);
                System.arraycopy(data, pos, b, off, n);
                pos += n;
                return n;
            }

            @Override
            public void close() {
            }
        };
        EpisodeStreamStore.EpisodeStream cold = coldStore.open(url, "warm", memSources, 240, false);
        assertEquals(EpisodeStreamStore.ProbeOutcome.STREAM, cold.awaitInitialProbe(3_000));
        assertTrue("cold stream should settle and write sidecar", coldSettled.await(5, TimeUnit.SECONDS));
        EditMap expectedMap = cold.editMap();
        assertEquals(1, expectedMap.activeSpans.size());
        assertTrue(expectedMap.isFinal);

        // Fresh EpisodeStreamStore on same cacheDir with failing network source (must NEVER hit network)
        AtomicInteger networkCalls = new AtomicInteger();
        EpisodeStreamStore.SourceFactory failingSources = u -> new EpisodeStreamStore.Source() {
            @Override
            public EpisodeStreamStore.OpenResponse open(long position, String ifRange) throws IOException {
                networkCalls.incrementAndGet();
                throw new IOException("must not fetch from network on warm cache");
            }

            @Override
            public int read(byte[] b, int off, int len) {
                return -1;
            }

            @Override
            public void close() {
            }
        };
        EpisodeStreamStore warmStore = new EpisodeStreamStore(cacheDir, 3, null, null);
        long t0 = System.currentTimeMillis();
        EpisodeStreamStore.EpisodeStream warm = warmStore.open(url, "warm", failingSources, 240, false);
        assertEquals(EpisodeStreamStore.ProbeOutcome.STREAM, warm.awaitInitialProbe(3_000));
        long probeMs = System.currentTimeMillis() - t0;
        assertTrue("warm-cache probe should return rapidly, took " + probeMs + " ms", probeMs < 500);
        assertEquals(0, networkCalls.get());
        assertEquals(expectedMap, warm.editMap());
        assertTrue(warm.isDurationSettled());
        assertTrue(warm.estimatedTotalDurationUs() > 260_000_000L);

        // Concurrent lazy index seeks must cleanly await readiness and return exact byte offsets
        CountDownLatch startSeek = new CountDownLatch(1);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        Thread[] seekers = new Thread[4];
        long[] targetsUs = {30_000_000L, 120_000_000L, 200_000_000L, 250_000_000L};
        for (int i = 0; i < seekers.length; i++) {
            final long targetUs = targetsUs[i];
            seekers[i] = new Thread(() -> {
                try {
                    startSeek.await(2, TimeUnit.SECONDS);
                    Mp3FrameIndex idx = warm.awaitFrameIndexForTimeUs(targetUs, 5_000);
                    assertNotNull(idx);
                    long off = idx.findByteOffsetForTimeUs(targetUs);
                    assertTrue("expected valid byte offset for " + targetUs + ", got " + off, off > 0);
                    long backUs = idx.findTimeUsForByteOffset(off);
                    assertEquals(targetUs, backUs, 50_000L);
                } catch (Throwable t) {
                    errors.add(t);
                }
            });
            seekers[i].start();
        }
        startSeek.countDown();
        for (Thread t : seekers) {
            t.join(5_000);
        }
        assertTrue("concurrent lazy index seeks had errors: " + errors, errors.isEmpty());
        // Wait for remaining tail (250s -> 270s EOF) to complete background indexing
        warm.awaitFrameIndexForTimeUs(Long.MAX_VALUE, 5_000);
        assertTrue("background index should finish cleanly", warm.isIndexReady());

        // Bypass (Undo) works on warm-cached EditMap too
        warm.bypassSpan(expectedMap.activeSpans.get(0));
        assertTrue(warm.editMap().isEmpty());
    }

    @Test
    public void warmCacheMismatchedOrLegacySidecarFallsBackAndUpgrades() throws Exception {
        byte[] data = new Builder().id3("TIT2")
                .run(AD_RES, AdRemoverTest.framesFor(25), 0, 0)
                .run(PROG, AdRemoverTest.framesFor(180), 129, 129)
                .build();
        java.io.File cacheDir = tmp.newFolder();
        String url = "https://example.com/legacy-sidecar.mp3";
        String key = EpisodeStreamStore.key(url);
        java.nio.file.Files.write(new java.io.File(cacheDir, key + ".bin").toPath(), data);
        // Write a legacy v1 sidecar without binBytes envelope
        java.nio.file.Files.write(new java.io.File(cacheDir, key + ".adcut.json").toPath(),
                EditMap.of(Collections.emptyList()).toJson().getBytes(java.nio.charset.StandardCharsets.UTF_8));

        EpisodeStreamStore store = new EpisodeStreamStore(cacheDir, 3, null, null);
        EpisodeStreamStore.EpisodeStream s = store.open(url, "legacy", u -> {
            throw new AssertionError("should reuse local .bin via fallback parse");
        }, 180, false);
        assertEquals(EpisodeStreamStore.ProbeOutcome.STREAM, s.awaitInitialProbe(3_000));
        assertEquals(1, s.editMap().activeSpans.size());
        assertTrue(s.isIndexReady());
        String upgraded = new String(
                java.nio.file.Files.readAllBytes(new java.io.File(cacheDir, key + ".adcut.json").toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue("sidecar should be upgraded with binBytes", upgraded.contains("\"binBytes\":" + data.length));
    }

    @Test
    public void nonMp3StreamDoesNotHangChapterStream() throws Exception {
        byte[] m4a = new byte[200_000];
        System.arraycopy("\0\0\0 ftypM4A ".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, m4a, 0, 12);
        EpisodeStreamStore store = new EpisodeStreamStore(tmp.newFolder(), 3, null, null);
        String url = "https://example.com/non-mp3.m4a";
        EpisodeStreamStore.EpisodeStream s = store.open(url, "m4a", u -> new EpisodeStreamStore.Source() {
            private int pos;

            @Override
            public EpisodeStreamStore.OpenResponse open(long position, String ifRange) {
                pos = (int) position;
                return new EpisodeStreamStore.OpenResponse(200, m4a.length, m4a.length, null, null, true, u);
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= m4a.length) {
                    return -1;
                }
                int n = Math.min(len, m4a.length - pos);
                System.arraycopy(m4a, pos, b, off, n);
                pos += n;
                return n;
            }

            @Override
            public void close() {
            }
        }, 0, false);
        InputStream chap = s.openChapterStream();
        assertEquals(EpisodeStreamStore.ProbeOutcome.PASS, s.awaitInitialProbe(3_000));
        if (chap != null) {
            try {
                byte[] buf = new byte[64];
                while (chap.read(buf) >= 0) {
                    // drain or expect Unavailable IOException (must never hang!)
                }
            } catch (IOException expected) {
                // expected once notMp3 triggers
            } finally {
                chap.close();
            }
        }
    }

    @Test
    public void stage1ProbeDeadlineDegradesToPassAndClosesStalledSource() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        EpisodeStreamStore store = new EpisodeStreamStore(tmp.newFolder(), 3, null, null);
        EpisodeStreamStore.EpisodeStream s = store.open("https://example.test/stalled.mp3", "stalled", u -> new EpisodeStreamStore.Source() {
            private final CountDownLatch block = new CountDownLatch(1);

            @Override
            public EpisodeStreamStore.OpenResponse open(long position, String ifRange) throws IOException {
                try {
                    block.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IOException("aborted");
            }

            @Override
            public int read(byte[] b, int off, int len) {
                return -1;
            }

            @Override
            public void close() {
                closed.countDown();
                block.countDown();
            }
        }, 120, false);

        long t0 = System.currentTimeMillis();
        assertEquals(EpisodeStreamStore.ProbeOutcome.PASS, s.awaitInitialProbe(3_000, 250));
        long elapsed = System.currentTimeMillis() - t0;
        assertTrue("Stage 1 must honor hard deadline, took " + elapsed + "ms", elapsed < 1_500);
        assertTrue("Timed-out probe must close stalled active source immediately", closed.await(2, TimeUnit.SECONDS));
    }

    @Test
    public void cancelAbortsActiveDownloadSourceImmediately() throws Exception {
        byte[] data = new Builder().id3("TIT2").run(PROG, AdRemoverTest.framesFor(60), 0, 129).build();
        CountDownLatch firstChunkSent = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        EpisodeStreamStore store = new EpisodeStreamStore(tmp.newFolder(), 3, null, null);
        EpisodeStreamStore.EpisodeStream s = store.open("https://example.test/abandon.mp3", "abandon", u -> new EpisodeStreamStore.Source() {
            private final CountDownLatch hold = new CountDownLatch(1);
            private boolean sentFirst;

            @Override
            public EpisodeStreamStore.OpenResponse open(long position, String ifRange) {
                return new EpisodeStreamStore.OpenResponse(200, data.length, data.length, null, null, true, u);
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (!sentFirst) {
                    sentFirst = true;
                    int n = Math.min(len, Math.min(65536, data.length));
                    System.arraycopy(data, 0, b, off, n);
                    firstChunkSent.countDown();
                    return n;
                }
                try {
                    hold.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IOException("cancelled");
            }

            @Override
            public void close() {
                closed.countDown();
                hold.countDown();
            }
        }, 60, false);

        assertTrue(firstChunkSent.await(3, TimeUnit.SECONDS));
        s.cancel();
        assertTrue("cancel() must close active stream source immediately", closed.await(2, TimeUnit.SECONDS));
    }
}
