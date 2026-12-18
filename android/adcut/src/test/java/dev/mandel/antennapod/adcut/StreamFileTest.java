package dev.mandel.antennapod.adcut;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import dev.mandel.antennapod.adcut.AdRemoverTest.Builder;
import dev.mandel.antennapod.adcut.AdRemoverTest.Enc;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class StreamFileTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    final Enc programme = new Enc().seed(1);
    final Enc ad = new Enc().original(0).seed(2);
    final Enc ad2 = new Enc().original(0).seed(3);

    /** Pre-roll, mid-roll and post-roll in the header-fingerprint style, with an Info frame. */
    byte[] stitched() {
        int a = AdRemoverTest.framesFor(1200);
        int b = AdRemoverTest.framesFor(900);
        return new Builder().id3("TIT2", "TLEN").info(programme, a + b, true)
                .run(ad, AdRemoverTest.framesFor(30), 400)
                .run(programme, a, 129)
                .run(ad2, AdRemoverTest.framesFor(90), 300)
                .run(new Enc().seed(4), b, 129, 129)
                .run(ad, AdRemoverTest.framesFor(30), 400).build();
    }

    /** Serves [data] in random-sized chunks; can drop the connection or change the content. */
    static final class FakeSource implements StreamFile.SourceFactory {
        final byte[] data;
        final Random random = new Random(7);
        final List<Long> opens = Collections.synchronizedList(new ArrayList<>());
        volatile long dropAt = -1;
        volatile byte[] afterDrop;
        volatile CountDownLatch gate;
        volatile long gateAt;
        volatile boolean knownLength = true;

        FakeSource(byte[] data) {
            this.data = data;
        }

        @Override
        public StreamFile.Source create() {
            byte[] current = replaced != null ? replaced : data;
            return new StreamFile.Source() {
                byte[] d = current;
                int pos;

                @Override
                public long open(long position) {
                    opens.add(position);
                    pos = (int) position;
                    return knownLength ? d.length - position : -1;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    if (gate != null && pos >= gateAt) {
                        try {
                            gate.await();
                        } catch (InterruptedException e) {
                            throw new IOException(e);
                        }
                    }
                    if (dropAt >= 0 && pos >= dropAt) {
                        dropAt = -1;
                        replaced = afterDrop;
                        throw new IOException("connection reset");
                    }
                    if (pos >= d.length) {
                        return -1;
                    }
                    int n = Math.min(len, 1 + random.nextInt(9000));
                    n = Math.min(n, d.length - pos);
                    if (dropAt >= 0) {
                        n = (int) Math.min(n, Math.max(1, dropAt - pos));
                    }
                    System.arraycopy(d, pos, b, off, n);
                    pos += n;
                    return n;
                }

                @Override
                public void close() {
                }
            };
        }

        volatile byte[] replaced;
    }

    final List<String> log = Collections.synchronizedList(new ArrayList<>());
    final List<StreamFile> verdicts = Collections.synchronizedList(new ArrayList<>());

    StreamCache cache(File dir) {
        return new StreamCache(dir, 3, line -> log.add(line), verdicts::add);
    }

    static StreamFile.Verdict await(StreamFile f) throws InterruptedException {
        for (int k = 0; k < 2000 && f.verdict() == null; k++) {
            Thread.sleep(5);
        }
        return f.verdict();
    }

    static byte[] readAll(StreamFile.Reader r) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[5000];
        long pos = 0;
        int n;
        while ((n = r.read(pos, buf, 0, buf.length)) >= 0) {
            out.write(buf, 0, n);
            pos += n;
        }
        return out.toByteArray();
    }

    /** Reads [len] bytes at [pos] the way a player does after a seek. */
    static byte[] readAt(StreamFile.Reader r, long pos, int len) throws IOException {
        byte[] b = new byte[len];
        int k = 0;
        while (k < len) {
            int n = r.read(pos + k, b, k, len - k);
            if (n < 0) {
                break;
            }
            k += n;
        }
        return Arrays.copyOf(b, k);
    }

    static void assertSameSpans(InsertedAudio.Plan expected, InsertedAudio.Plan got) {
        assertEquals(expected.toString(), got.toString());
        assertEquals(expected.cut.size(), got.cut.size());
        for (int k = 0; k < expected.cut.size(); k++) {
            assertEquals(expected.cut.get(k).startFrame, got.cut.get(k).startFrame);
            assertEquals(expected.cut.get(k).endFrame, got.cut.get(k).endFrame);
        }
    }

    @Test
    public void chunkedFetchGivesTheWholeFilePlanAndTheDownloadsBytes() throws Exception {
        byte[] f = stitched();
        FakeSource src = new FakeSource(f);
        StreamFile s = cache(tmp.newFolder()).open("https://x/e.mp3", "e", src, 0);
        assertEquals(StreamFile.Kind.CUT, s.choose(10_000));
        InsertedAudio.Plan whole = AdRemoverTest.plan(f);
        assertEquals(3, whole.cut.size());
        assertSameSpans(whole, s.verdict().plan);
        byte[] cut = AdRemoverTest.cut(f);
        try (StreamFile.Reader r = s.reader(StreamFile.Kind.CUT)) {
            assertEquals(cut.length, r.length());
            assertArrayEquals(cut, readAll(r));
            Random random = new Random(3);
            for (int k = 0; k < 200; k++) {
                int pos = random.nextInt(cut.length);
                int len = 1 + random.nextInt(20000);
                byte[] want = Arrays.copyOfRange(cut, pos, Math.min(cut.length, pos + len));
                assertArrayEquals(want, readAt(r, pos, len));
            }
        }
        assertEquals(1, verdicts.size());
        assertFalse(s.servedRawBeforeVerdict());
    }

    @Test
    public void seeksWhileFetchingDontTouchTheAnalysisAndReadWhatWasFetched() throws Exception {
        byte[] f = stitched();
        FakeSource src = new FakeSource(f);
        src.gate = new CountDownLatch(1);
        src.gateAt = 200_000;
        StreamFile s = cache(tmp.newFolder()).open("https://x/e.mp3", "e", src, 0);
        new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
                // test thread
            }
            src.gate.countDown();
        }).start();
        assertEquals(StreamFile.Kind.RAW, s.choose(100));
        assertTrue(s.servedRawBeforeVerdict());
        Random random = new Random(5);
        try (StreamFile.Reader r = s.reader(StreamFile.Kind.RAW)) {
            assertEquals(f.length, r.length());
            for (int k = 0; k < 40; k++) {
                int pos = random.nextInt(f.length);
                int len = 1 + random.nextInt(4000);
                byte[] want = Arrays.copyOfRange(f, pos, Math.min(f.length, pos + len));
                assertArrayEquals(want, readAt(r, pos, len));
            }
            assertArrayEquals(f, readAll(r));
        }
        assertNotNull(await(s));
        assertSameSpans(AdRemoverTest.plan(f), s.verdict().plan);
        assertEquals(1, src.opens.size());
        assertEquals(1, verdicts.size());
        assertTrue(verdicts.get(0).servedRawBeforeVerdict());
    }

    @Test
    public void droppedFetchResumesAfterCheckingTheOverlap() throws Exception {
        byte[] f = stitched();
        FakeSource src = new FakeSource(f);
        src.dropAt = f.length / 3;
        StreamFile s = cache(tmp.newFolder()).open("https://x/e.mp3", "e", src, 0);
        s.retryDelayMs = 1;
        assertEquals(StreamFile.Kind.CUT, s.choose(10_000));
        assertSameSpans(AdRemoverTest.plan(f), s.verdict().plan);
        assertEquals(2, src.opens.size());
        assertEquals(f.length / 3 - StreamFile.OVERLAP, (long) src.opens.get(1));
        try (StreamFile.Reader r = s.reader(StreamFile.Kind.CUT)) {
            assertArrayEquals(AdRemoverTest.cut(f), readAll(r));
        }
    }

    @Test
    public void resumeIntoDifferentContentFailsAndGivesNoVerdict() throws Exception {
        byte[] f = stitched();
        byte[] other = f.clone();
        other[f.length / 3 - 100] ^= 1;
        FakeSource src = new FakeSource(f);
        src.dropAt = f.length / 3;
        src.afterDrop = other;
        StreamFile s = cache(tmp.newFolder()).open("https://x/e.mp3", "e", src, 0);
        s.retryDelayMs = 1;
        assertEquals(StreamFile.Kind.RAW, s.choose(10_000));
        assertNull(s.verdict());
        assertFalse(s.servedRawBeforeVerdict());
        try (StreamFile.Reader r = s.reader(StreamFile.Kind.RAW)) {
            assertArrayEquals(Arrays.copyOf(f, 1000), readAt(r, 0, 1000));
            try {
                readAt(r, f.length / 2, 10);
                fail();
            } catch (StreamFile.Unavailable expected) {
                // the player reads the network from here on
            }
        }
        assertTrue(verdicts.isEmpty());
    }

    @Test
    public void notMp3IsPassedThroughAndRemembered() throws Exception {
        byte[] m4a = new byte[200_000];
        new Random(1).nextBytes(m4a);
        System.arraycopy("\0\0\0 ftypM4A ".getBytes(), 0, m4a, 0, 12);
        for (int k = 0; k < m4a.length; k++) {
            if ((m4a[k] & 0xFF) == 0xFF) {
                m4a[k] = 0;
            }
        }
        FakeSource src = new FakeSource(m4a);
        File dir = tmp.newFolder();
        StreamCache c = cache(dir);
        StreamFile s = c.open("https://x/e.m4a", "e", src, 0);
        assertEquals(StreamFile.Kind.PASS, s.choose(10_000));
        assertEquals(StreamFile.Kind.PASS, c.open("https://x/e.m4a", "e", src, 0).choose(10_000));
        assertEquals(1, src.opens.size());
        Thread.sleep(50);
        assertFalse(new File(dir, StreamCache.key("https://x/e.m4a") + ".mp3").exists());
        assertFalse(new File(dir, StreamCache.key("https://x/e.m4a") + ".part").exists());
    }

    @Test
    public void unknownLengthAndChaptersPlayAsFetched() throws Exception {
        byte[] f = new Builder().id3("CHAP").run(programme, AdRemoverTest.framesFor(1000), 129)
                .run(ad, AdRemoverTest.framesFor(30), 300)
                .run(new Enc().seed(5), AdRemoverTest.framesFor(1000), 129, 129).build();
        FakeSource src = new FakeSource(f);
        src.knownLength = false;
        StreamFile s = cache(tmp.newFolder()).open("https://x/e.mp3", "e", src, 0);
        assertEquals(StreamFile.Kind.RAW, s.choose(10_000));
        assertTrue(s.verdict().plan.refused.contains("CHAP"));
        try (StreamFile.Reader r = s.reader(StreamFile.Kind.RAW)) {
            assertArrayEquals(f, readAll(r));
        }
    }

    @Test
    public void completeFileIsReusedWithoutFetchingAndKeepsTheFirstFeedDuration() throws Exception {
        byte[] f = new Builder().run(programme, AdRemoverTest.framesFor(800), 129)
                .run(ad, AdRemoverTest.framesFor(60), 300)
                .run(new Enc().seed(5), AdRemoverTest.framesFor(800), 129, 129).build();
        File dir = tmp.newFolder();
        FakeSource src = new FakeSource(f);
        StreamFile s = cache(dir).open("https://x/e.mp3", "e", src, 1600);
        assertEquals(StreamFile.Kind.CUT, s.choose(10_000));
        assertEquals(1, src.opens.size());

        FakeSource again = new FakeSource(f);
        StreamFile s2 = cache(dir).open("https://x/e.mp3", "e", again, 1660);
        assertEquals(StreamFile.Kind.CUT, s2.choose(10_000));
        assertTrue(again.opens.isEmpty());
        assertSameSpans(s.verdict().plan, s2.verdict().plan);
        assertEquals("1600.0", new String(Files.readAllBytes(new File(dir,
                StreamCache.key("https://x/e.mp3") + ".feed").toPath())));
    }

    @Test
    public void feedDurationVetoesAsForDownloads() throws Exception {
        byte[] f = new Builder().run(programme, AdRemoverTest.framesFor(800), 129)
                .run(ad, AdRemoverTest.framesFor(60), 300)
                .run(new Enc().seed(5), AdRemoverTest.framesFor(800), 129, 129).build();
        StreamFile s = cache(tmp.newFolder()).open("https://x/e.mp3", "e", new FakeSource(f), 1660);
        assertEquals(StreamFile.Kind.RAW, s.choose(10_000));
        assertTrue(s.verdict().plan.refused, s.verdict().plan.refused.startsWith("would leave"));
    }

    @Test
    public void startingAnotherEpisodeCancelsTheUnfinishedFetch() throws Exception {
        byte[] f = stitched();
        File dir = tmp.newFolder();
        StreamCache c = cache(dir);
        FakeSource slow = new FakeSource(f);
        slow.gate = new CountDownLatch(1);
        StreamFile a = c.open("https://x/a.mp3", "a", slow, 0);
        FakeSource fast = new FakeSource(f);
        StreamFile b = c.open("https://x/b.mp3", "b", fast, 0);
        slow.gate.countDown();
        assertEquals(StreamFile.Kind.CUT, b.choose(10_000));
        assertFalse(a.usable());
        Thread.sleep(50);
        assertFalse(new File(dir, StreamCache.key("https://x/a.mp3") + ".part").exists());
        assertTrue(new File(dir, StreamCache.key("https://x/b.mp3") + ".mp3").exists());
    }

    @Test
    public void onlyTheMostRecentCompleteFilesAreKept() throws Exception {
        byte[] f = new Builder().run(programme, AdRemoverTest.framesFor(30), 129).build();
        File dir = tmp.newFolder();
        StreamCache c = cache(dir);
        AtomicInteger n = new AtomicInteger();
        for (int k = 0; k < 5; k++) {
            StreamFile s = c.open("https://x/" + k + ".mp3", "e", new FakeSource(f), 0);
            await(s);
            n.incrementAndGet();
            new File(dir, StreamCache.key("https://x/" + k + ".mp3") + ".mp3")
                    .setLastModified(1_000_000L * (k + 1));
        }
        c.open("https://x/5.mp3", "e", new FakeSource(f), 0);
        int mp3 = 0;
        for (String name : dir.list()) {
            if (name.endsWith(".mp3")) {
                mp3++;
            }
        }
        assertTrue("kept " + mp3, mp3 <= 4);
        assertTrue(new File(dir, StreamCache.key("https://x/4.mp3") + ".mp3").exists());
        assertFalse(new File(dir, StreamCache.key("https://x/0.mp3") + ".mp3").exists());
    }

    @Test
    public void programmeTimeOfAStitchedPosition() {
        InsertedAudio.Plan p = AdRemoverTest.plan(stitched());
        double pre = p.cut.get(0).seconds;
        double mid = p.cut.get(1).startSeconds;
        assertEquals(0, p.programmeSeconds(0), 1e-9);
        assertEquals(0, p.programmeSeconds(pre / 2), 1e-9);
        assertEquals(10, p.programmeSeconds(pre + 10), 1e-9);
        assertEquals(mid - pre, p.programmeSeconds(mid + 5), 1e-9);
        assertEquals(mid - pre + 1, p.programmeSeconds(mid + p.cut.get(1).seconds + 1), 1e-9);
    }

    @Test
    public void failingFirstRequestPlaysAsUsualAtOnce() throws Exception {
        StreamFile.SourceFactory failing = () -> new StreamFile.Source() {
            @Override
            public long open(long position) throws IOException {
                throw new IOException("HTTP 404");
            }

            @Override
            public int read(byte[] b, int off, int len) {
                return -1;
            }

            @Override
            public void close() {
            }
        };
        long t0 = System.currentTimeMillis();
        StreamFile s = cache(tmp.newFolder()).open("https://x/gone.mp3", "e", failing, 0);
        assertEquals(StreamFile.Kind.PASS, s.choose(10_000));
        assertTrue(System.currentTimeMillis() - t0 < 1000);
    }
}
