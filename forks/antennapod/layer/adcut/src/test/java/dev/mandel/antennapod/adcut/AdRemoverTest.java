package dev.mandel.antennapod.adcut;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Random;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class AdRemoverTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** One kind of encoder output: the header fields that stay fixed in a run. */
    static final class Enc {
        int version = 3; // MPEG 1
        int bitrateIndex = 9; // 128 kbps
        int sampleRateIndex = 0; // 44.1 / 22.05 / 11.025 kHz
        int mode = 1; // joint stereo
        int original = 1;
        int copyright = 0;
        boolean vbr;
        int seed;
        double fillerShare;

        Enc fillerShare(double share) {
            fillerShare = share;
            return this;
        }

        Enc version(int v) {
            version = v;
            return this;
        }

        Enc original(int o) {
            original = o;
            return this;
        }

        Enc bitrate(int b) {
            bitrateIndex = b;
            return this;
        }

        Enc mode(int m) {
            mode = m;
            return this;
        }

        Enc vbr() {
            vbr = true;
            return this;
        }

        Enc seed(int s) {
            seed = s;
            return this;
        }
    }

    static final class Builder {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final Random random = new Random(1);
        int frames;

        Builder id3(String... frameIds) {
            byte[][] payloads = new byte[frameIds.length][];
            Arrays.fill(payloads, new byte[] {0, 'x'});
            return id3(frameIds, payloads);
        }

        Builder id3(String[] frameIds, byte[][] payloads) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            for (int i = 0; i < frameIds.length; i++) {
                String id = frameIds[i];
                byte[] payload = payloads[i];
                body.writeBytes(id.getBytes());
                body.writeBytes(ByteBuffer.allocate(4).putInt(payload.length).array());
                body.writeBytes(new byte[] {0, 0});
                body.writeBytes(payload);
            }
            body.writeBytes(new byte[20]); // padding
            int size = body.size();
            out.writeBytes(new byte[] {'I', 'D', '3', 3, 0, 0,
                (byte) ((size >> 21) & 0x7F), (byte) ((size >> 14) & 0x7F), (byte) ((size >> 7) & 0x7F),
                (byte) (size & 0x7F)});
            out.writeBytes(body.toByteArray());
            return this;
        }

        static int header(Enc e, int bitrateIndex, int pad) {
            return 0xFFE00000 | (e.version << 19) | (1 << 17) | (1 << 16) | (bitrateIndex << 12)
                    | (e.sampleRateIndex << 10) | (pad << 9) | (e.mode << 6) | (e.copyright << 3)
                    | (e.original << 2);
        }

        /** Frames as one encoder run: main_data_begin 0 on the first, then mdb. */
        Builder run(Enc e, int count, int mdb) {
            return run(e, count, 0, mdb);
        }

        Builder run(Enc e, int count, int firstMdb, int mdb) {
            Random r = new Random(e.seed * 7919L + 1);
            for (int i = 0; i < count; i++) {
                int bi = e.vbr ? 5 + r.nextInt(9) : e.bitrateIndex;
                int h = header(e, bi, 0);
                int len = Mp3Stream.frameLength(h);
                byte[] f = new byte[len];
                ByteBuffer.wrap(f).putInt(h);
                for (int k = 4; k < len; k++) {
                    f[k] = (byte) r.nextInt(255);
                }
                if (e.fillerShare > 0 && ((i * 1000) / Math.max(1, count)) < (int) Math.round(e.fillerShare * 1000)) {
                    f[len - 4] = 0x55;
                    f[len - 3] = 0x55;
                    f[len - 2] = 0x55;
                    f[len - 1] = 0x55;
                }
                int m = i == 0 ? firstMdb : mdb;
                if (e.version == 3) {
                    f[4] = (byte) (m >>> 1);
                    f[5] = (byte) ((f[5] & 0x7F) | ((m & 1) << 7));
                } else {
                    f[4] = (byte) m;
                }
                out.writeBytes(f);
                frames++;
            }
            return this;
        }

        Builder info(Enc e, int frameCount, boolean lame) {
            int h = header(e, e.bitrateIndex, 0);
            byte[] f = new byte[Mp3Stream.frameLength(h)];
            ByteBuffer b = ByteBuffer.wrap(f);
            b.putInt(0, h);
            int p = XingTag.tagOffset(h);
            b.putInt(p, 0x496E666F);
            b.putInt(p + 4, 0x0F);
            b.putInt(p + 8, frameCount);
            b.putInt(p + 12, 0);
            if (lame) {
                System.arraycopy("LAME3.100".getBytes(), 0, f, p + 120, 9);
            }
            out.writeBytes(f);
            return this;
        }

        Builder bytes(byte[] b) {
            out.writeBytes(b);
            return this;
        }

        byte[] build() {
            return out.toByteArray();
        }
    }

    static final double FRAME = 1152 / 44100.0;

    static void setMdb(byte[] f, int offset, int m) {
        f[offset + 4] = (byte) (m >>> 1);
        f[offset + 5] = (byte) ((f[offset + 5] & 0x7F) | ((m & 1) << 7));
    }

    /**
     * Makes frame i (main_data_begin 0) the first frame of a fresh encode: its audio data takes no
     * room, and the next frame's data starts right where frame i's spare room starts.
     */
    static void freshStart(byte[] f, int i) {
        Mp3Stream s = Mp3Stream.parse(ByteBuffer.wrap(f));
        Arrays.fill(f, s.offset(i) + 4, s.offset(i) + 4 + 32, (byte) 0);
        s = Mp3Stream.parse(ByteBuffer.wrap(f));
        setMdb(f, s.offset(i + 1), s.spareBytes(i));
    }

    static InsertedAudio.Plan plan(byte[] data, double expectedSeconds) {
        InsertedAudio.Rules rules = new InsertedAudio.Rules();
        rules.expectedSeconds = expectedSeconds;
        return AdRemover.analyze(ByteBuffer.wrap(data), rules);
    }

    static int framesFor(double seconds) {
        return (int) Math.round(seconds / FRAME);
    }

    static InsertedAudio.Plan plan(byte[] data) {
        return AdRemover.analyze(ByteBuffer.wrap(data), new InsertedAudio.Rules());
    }

    static byte[] cut(byte[] data) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(data);
        InsertedAudio.Plan p = AdRemover.analyze(b, new InsertedAudio.Rules());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        AdRemover.write(b, Mp3Stream.parse(b), p, Channels.newChannel(out));
        return out.toByteArray();
    }

    final Enc programme = new Enc().seed(1);
    final Enc ad = new Enc().original(0).seed(2);
    final Enc ad2 = new Enc().original(0).seed(3);

    @Test
    public void programmeOnlyIsLeftAlone() {
        byte[] f = new Builder().id3("TIT2").run(programme, framesFor(600), 129).build();
        InsertedAudio.Plan p = plan(f);
        assertTrue(p.cut.isEmpty());
        assertNull(p.refused);
        assertEquals(600, p.totalSeconds, 0.1);
    }

    @Test
    public void cutsPrerollMidrollAndPostrollBackToTheProgramme() throws IOException {
        int a = framesFor(1200);
        int b = framesFor(900);
        Builder withAds = new Builder().id3("TIT2")
                .run(ad, framesFor(30), 400)
                .run(programme, a, 129)
                .run(ad2, framesFor(90), 300);
        // the programme resumes mid-encode: main_data_begin points back into the frame before the ad
        Enc rest = new Enc().seed(4);
        withAds.run(rest, b, 129, 129).run(ad, framesFor(30), 400);
        byte[] f = withAds.build();

        byte[] expected = new Builder().id3("TIT2").run(programme, a, 129).run(rest, b, 129, 129).build();
        InsertedAudio.Plan p = plan(f);
        assertNull(p.refused);
        assertEquals(3, p.cut.size());
        assertEquals(0, p.cut.get(0).startSeconds, 1e-9);
        assertEquals(30, p.cut.get(0).seconds, 0.1);
        assertEquals(30 + 1200, p.cut.get(1).startSeconds, 0.1);
        assertEquals(90, p.cut.get(1).seconds, 0.1);
        assertEquals(150, p.cutSeconds(), 0.2);
        assertArrayEquals(expected, cut(f));
    }

    @Test
    public void adjacentInsertedPiecesAreOneSpan() {
        byte[] f = new Builder().run(programme, framesFor(1000), 129)
                .run(ad, framesFor(30), 300).run(ad2, framesFor(30), 300)
                .run(new Enc().seed(5), framesFor(1000), 129, 129).build();
        InsertedAudio.Plan p = plan(f);
        assertEquals(1, p.cut.size());
        assertEquals(60, p.cut.get(0).seconds, 0.1);
    }

    @Test
    public void shortSpanRefusesEverything() {
        byte[] f = new Builder().run(programme, framesFor(1000), 129)
                .run(ad, framesFor(30), 300)
                .run(new Enc().seed(5), framesFor(500), 129, 129)
                .run(ad2, framesFor(2), 300)
                .run(new Enc().seed(6), framesFor(500), 129, 129).build();
        InsertedAudio.Plan p = plan(f);
        assertTrue(p.cut.isEmpty());
        assertTrue(p.refused, p.refused.startsWith("span length"));
    }

    @Test
    public void cleanSpanUpToTenMinutesIsCut() {
        byte[] f = new Builder().run(programme, framesFor(3000), 129)
                .run(ad, framesFor(400), 300)
                .run(new Enc().seed(5), framesFor(1000), 129, 129).build();
        InsertedAudio.Plan p = plan(f);
        assertEquals(1, p.cut.size());
        assertEquals(400, p.cut.get(0).seconds, 0.1);
    }

    @Test
    public void spanOverTenMinutesRefuses() {
        byte[] f = new Builder().run(programme, framesFor(3000), 129)
                .run(ad, framesFor(700), 300)
                .run(new Enc().seed(5), framesFor(3000), 129, 129).build();
        InsertedAudio.Plan p = plan(f);
        assertTrue(p.cut.isEmpty());
        assertTrue(p.refused, p.refused.startsWith("span length"));
    }

    final Enc sting = new Enc().mode(0).seed(20);
    final Enc freeAd = new Enc().seed(21);

    @Test
    public void reservoirFreeRunsAreCutAndStingsKept() {
        int stingFrames = framesFor(4.4);
        int pre = framesFor(30);
        int a = framesFor(700);
        int mid = framesFor(60);
        int b = framesFor(800);
        byte[] f = new Builder().id3("TIT2")
                .run(sting, stingFrames, 0, 100)
                .run(freeAd, pre, 0, 0)
                .run(programme, a, 0, 129)
                .run(new Enc().seed(22), mid, 0, 0)
                .run(new Enc().seed(4), b, 129, 129)
                .run(new Enc().seed(23), pre, 0, 0)
                .run(sting, stingFrames, 0, 100).build();
        freshStart(f, stingFrames + pre);
        InsertedAudio.Plan p = plan(f);
        assertNull(p.refused);
        assertEquals(InsertedAudio.RESERVOIR, p.rule);
        assertEquals(3, p.cut.size());
        assertEquals(stingFrames, p.cut.get(0).startFrame);
        assertEquals(stingFrames + pre, p.cut.get(0).endFrame);
        assertEquals(stingFrames + pre + a, p.cut.get(1).startFrame);
        assertEquals(stingFrames + pre + a + mid, p.cut.get(1).endFrame);
        int end = stingFrames + pre + a + mid + b;
        assertEquals(end, p.cut.get(2).startFrame);
        assertEquals(end + pre, p.cut.get(2).endFrame);
    }

    @Test
    public void reservoirFreeProgrammeCutsNothing() {
        byte[] f = new Builder().run(programme, framesFor(1000), 0, 0)
                .run(freeAd, framesFor(30), 0, 0)
                .run(new Enc().seed(5), framesFor(1000), 0, 0).build();
        assertTrue(plan(f).cut.isEmpty());
    }

    @Test
    public void reservoirFreeRunsNeedAReservoirUsingProgramme() {
        Builder b = new Builder().run(programme, framesFor(1000), 129).run(freeAd, framesFor(30), 0, 0);
        for (int i = 0; i < 150; i++) {
            b.run(new Enc().seed(30 + i), framesFor(5), 0, 129);
        }
        InsertedAudio.Plan p = plan(b.build());
        assertTrue(p.cut.isEmpty());
    }

    final Enc acastAd = new Enc().seed(40);
    final Enc acastAd2 = new Enc().seed(41);
    final Enc pad = new Enc().seed(42);

    /** Same flags everywhere; ads keep a fuller reservoir than the programme; some resets in trailing silence. */
    Builder acast(Builder b, int... programmeSeconds) {
        b.run(acastAd, framesFor(30), 300).run(acastAd2, framesFor(30), 200);
        for (int i = 0; i < programmeSeconds.length; i++) {
            if (i > 0) {
                b.run(acastAd, framesFor(30), 300);
            }
            b.run(pad, framesFor(2.3), 129).run(new Enc().seed(50 + i), framesFor(programmeSeconds[i]), 129)
                    .run(pad, framesFor(2.3), 129);
        }
        b.run(acastAd2, framesFor(40), 300);
        for (int i = 0; i < 8; i++) {
            b.run(acastAd2, 2, 300);
        }
        return b;
    }

    @Test
    public void resetBoundedPreAndPostRollAreCutButNotMidRolls() {
        int pre = framesFor(30) * 2;
        int a = framesFor(2.3) * 2 + framesFor(800);
        int b = framesFor(2.3) * 2 + framesFor(700);
        byte[] f = acast(new Builder(), 800, 700).build();
        InsertedAudio.Plan p = plan(f, 1500);
        assertNull(p.refused);
        assertEquals(InsertedAudio.RESETS, p.rule);
        assertEquals(2, p.cut.size());
        assertEquals(0, p.cut.get(0).startFrame);
        assertEquals(pre, p.cut.get(0).endFrame);
        assertEquals(pre + a + framesFor(30) + b, p.cut.get(1).startFrame);
        assertEquals(40 + 16 * FRAME, p.cut.get(1).seconds, 0.1);
    }

    @Test
    public void resetBoundedNeedsTheFeedDuration() {
        byte[] f = acast(new Builder(), 1500).build();
        InsertedAudio.Plan p = plan(f, 0);
        assertTrue(p.cut.isEmpty());
        assertTrue(p.refused, p.refused.contains("feed's duration"));
        assertTrue(plan(f, 600).cut.isEmpty());
        assertEquals(2, plan(f, 1500).cut.size());
    }

    @Test
    public void resetBoundedKeepsShortPiecesThatLookLikeTheProgramme() {
        Builder b = new Builder().run(acastAd, framesFor(30), 300)
                .run(new Enc().seed(60), framesFor(30), 129)
                .run(acastAd2, framesFor(40), 300)
                .run(pad, framesFor(2.3), 129).run(programme, framesFor(1500), 129).run(pad, framesFor(2.3), 129)
                .run(acastAd, framesFor(30), 300);
        InsertedAudio.Plan p = plan(b.build(), 1530);
        assertEquals(2, p.cut.size());
        assertEquals(framesFor(30), p.cut.get(0).endFrame);
        assertEquals(30, p.cut.get(1).seconds, 0.1);
    }

    @Test
    public void frequentResetsAreNotSplices() {
        Builder b = new Builder().run(acastAd, framesFor(30), 300).run(programme, framesFor(600), 129);
        for (int i = 0; i < 40; i++) {
            b.run(new Enc().seed(70 + i), framesFor(20), 129);
        }
        InsertedAudio.Plan p = plan(b.build(), 1400);
        assertTrue(p.cut.isEmpty());
    }

    @Test
    public void feedDurationVetoesACutThatLeavesTooLittle() {
        byte[] f = new Builder().run(programme, framesFor(1000), 129)
                .run(ad, framesFor(30), 300).run(new Enc().seed(5), framesFor(1000), 129, 129).build();
        assertEquals(1, plan(f, 2020).cut.size());
        InsertedAudio.Plan p = plan(f, 2040);
        assertTrue(p.cut.isEmpty());
        assertTrue(p.refused, p.refused.contains("the feed says 2040 s"));
    }

    static byte[] text(String s, int encoding) {
        byte[] t = s.getBytes();
        byte[] p = new byte[t.length + 1];
        p[0] = (byte) encoding;
        System.arraycopy(t, 0, p, 1, t.length);
        return p;
    }

    @Test
    public void lengthFrameIsRewritten() throws IOException {
        byte[] f = new Builder().id3(new String[] {"TIT2", "TLEN"}, new byte[][] {text("x", 0), text("2030000", 0)})
                .run(programme, framesFor(1000), 129)
                .run(ad, framesFor(30), 300).run(new Enc().seed(5), framesFor(1000), 129, 129).build();
        String tag = new String(cut(f), 0, 60, StandardCharsets.ISO_8859_1);
        long ms = Math.round(1000 * framesFor(1000) * 2 * FRAME);
        assertTrue(tag, tag.contains("TLEN"));
        assertTrue(tag, tag.contains(String.format("%07d", ms)));
    }

    @Test
    public void lengthFrameThatCannotBeRewrittenIsHidden() throws IOException {
        byte[] f = new Builder().id3(new String[] {"TLEN"}, new byte[][] {text("99", 0)})
                .run(programme, framesFor(1000), 129)
                .run(ad, framesFor(30), 300).run(new Enc().seed(5), framesFor(1000), 129, 129).build();
        String tag = new String(cut(f), 0, 30, StandardCharsets.ISO_8859_1);
        assertFalse(tag, tag.contains("TLEN"));
        assertTrue(tag, tag.contains("XLEN"));
    }

    @Test
    public void spanWithoutReservoirResetRefuses() {
        byte[] f = new Builder().run(programme, framesFor(1000), 129)
                .run(ad, framesFor(30), 50, 300)
                .run(new Enc().seed(5), framesFor(1000), 129, 129).build();
        InsertedAudio.Plan p = plan(f);
        assertTrue(p.cut.isEmpty());
        assertTrue(p.refused, p.refused.startsWith("no reservoir reset at span start"));
    }

    @Test
    public void programmeAfterPrerollMustStartFresh() {
        byte[] f = new Builder().run(ad, framesFor(30), 300)
                .run(programme, framesFor(1000), 129, 129).build();
        InsertedAudio.Plan p = plan(f);
        assertTrue(p.cut.isEmpty());
        assertNotNull(p.refused);
    }

    @Test
    public void tooMuchInsertedRefuses() {
        Builder b = new Builder().run(programme, framesFor(400), 129);
        for (int i = 0; i < 3; i++) {
            b.run(ad, framesFor(100), 300).run(new Enc().seed(10 + i), framesFor(150), 129, 129);
        }
        InsertedAudio.Plan p = plan(b.build());
        assertTrue(p.cut.isEmpty());
        assertTrue(p.refused, p.refused.startsWith("main fingerprint only"));
    }

    @Test
    public void vbrProgrammeWithSameFlagsCutsNothing() {
        Enc vbrProgramme = new Enc().vbr().seed(1);
        byte[] f = new Builder().run(vbrProgramme, framesFor(1000), 129)
                .run(new Enc().seed(2), framesFor(30), 300)
                .run(new Enc().vbr().seed(5), framesFor(1000), 129, 129).build();
        InsertedAudio.Plan p = plan(f);
        assertTrue(p.cut.isEmpty());
        assertNull(p.refused);
        assertTrue(p.candidates.isEmpty());
    }

    @Test
    public void vbrProgrammeWithFlaggedAdsIsCutAndTimedPerFrame() throws IOException {
        Enc vbrProgramme = new Enc().vbr().seed(1);
        Enc rest = new Enc().vbr().seed(5);
        byte[] f = new Builder().run(vbrProgramme, framesFor(1000), 129)
                .run(ad, framesFor(45), 300)
                .run(rest, framesFor(1000), 129, 129).build();
        InsertedAudio.Plan p = plan(f);
        assertEquals(1, p.cut.size());
        assertEquals(1000, p.cut.get(0).startSeconds, 0.1);
        assertEquals(45, p.cut.get(0).seconds, 0.1);
        byte[] expected = new Builder().run(vbrProgramme, framesFor(1000), 129)
                .run(rest, framesFor(1000), 129, 129).build();
        assertArrayEquals(expected, cut(f));
    }

    @Test
    public void cbrProgrammeWithAdAtOtherBitrateIsCut() {
        byte[] f = new Builder().run(programme, framesFor(1000), 129)
                .run(new Enc().bitrate(7).seed(2), framesFor(30), 300)
                .run(new Enc().seed(5), framesFor(1000), 129, 129).build();
        InsertedAudio.Plan p = plan(f);
        assertEquals(1, p.cut.size());
        assertEquals(30, p.cut.get(0).seconds, 0.1);
    }

    @Test
    public void mpeg2FramesCount576Samples() {
        Enc p2 = new Enc().version(2).bitrate(8).seed(1);
        Enc a2 = new Enc().version(2).bitrate(8).original(0).seed(2);
        double frame = 576 / 22050.0;
        byte[] f = new Builder().run(p2, (int) (600 / frame), 100)
                .run(a2, (int) (20 / frame), 50)
                .run(new Enc().version(2).bitrate(8).seed(5), (int) (600 / frame), 100, 100).build();
        InsertedAudio.Plan p = plan(f);
        assertEquals(1220, p.totalSeconds, 0.1);
        assertEquals(1, p.cut.size());
        assertEquals(600, p.cut.get(0).startSeconds, 0.1);
        assertEquals(20, p.cut.get(0).seconds, 0.1);
    }

    @Test
    public void notMp3IsUnsupported() {
        byte[] m4a = new byte[200000];
        new Random(3).nextBytes(m4a);
        System.arraycopy(new byte[] {0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'M', '4', 'A', ' '}, 0, m4a, 0, 12);
        InsertedAudio.Plan p = plan(m4a);
        assertTrue(p.cut.isEmpty());
        assertNotNull(p.refused);
    }

    @Test
    public void layer2IsUnsupported() {
        byte[] f = new Builder().run(programme, 100, 0).build();
        for (int i = 0; i + 4 <= f.length; i++) {
            if ((f[i] & 0xFF) == 0xFF && (f[i + 1] & 0xFE) == 0xFA) {
                f[i + 1] = (byte) ((f[i + 1] & ~0x06) | 0x04); // layer bits 10 = Layer II
            }
        }
        assertNotNull(plan(f).refused);
    }

    @Test
    public void chaptersInTheTagRefuse() {
        byte[] f = new Builder().id3("TIT2", "CHAP").run(programme, framesFor(1000), 129)
                .run(ad, framesFor(30), 300).run(new Enc().seed(5), framesFor(1000), 129, 129).build();
        InsertedAudio.Plan p = plan(f);
        assertTrue(p.cut.isEmpty());
        assertTrue(p.refused, p.refused.contains("CHAP"));
    }

    @Test
    public void infoFrameIsRewritten() throws IOException {
        int a = framesFor(1000);
        int b = framesFor(1000);
        byte[] f = new Builder().info(programme, a + b + framesFor(30), true).run(programme, a, 129)
                .run(ad, framesFor(30), 300).run(new Enc().seed(5), b, 129, 129).build();
        byte[] out = cut(f);
        Mp3Stream s = Mp3Stream.parse(ByteBuffer.wrap(out));
        assertEquals(0, s.infoFrame);
        assertEquals(1 + a + b, s.count);
        ByteBuffer o = ByteBuffer.wrap(out);
        int p = XingTag.tagOffset(s.header(0));
        assertEquals(a + b, o.getInt(p + 8));
        assertEquals(out.length, o.getInt(p + 12));
        int lame = p + 120;
        int crc = XingTag.crc16(out, 0, 190);
        assertEquals(crc, ((out[lame + 34] & 0xFF) << 8) | (out[lame + 35] & 0xFF));
        assertEquals(128, out[p + 16 + 50] & 0xFF, 2);
    }

    @Test
    public void trailingTagIsKeptAndJunkTolerated() throws IOException {
        byte[] tag = new byte[128];
        tag[0] = 'T';
        tag[1] = 'A';
        tag[2] = 'G';
        byte[] f = new Builder().run(programme, framesFor(1000), 129).bytes(new byte[] {1, 2, 3})
                .run(ad, framesFor(30), 300).run(new Enc().seed(5), framesFor(1000), 129, 129)
                .bytes(tag).build();
        byte[] out = cut(f);
        byte[] end = Arrays.copyOfRange(out, out.length - 128, out.length);
        assertArrayEquals(tag, end);
    }

    @Test
    public void processReplacesTheFileAtomically() throws IOException {
        byte[] f = new Builder().id3("TIT2").run(programme, framesFor(1000), 129)
                .run(ad, framesFor(30), 300).run(new Enc().seed(5), framesFor(1000), 129, 129).build();
        File file = tmp.newFile("e.mp3");
        Files.write(file.toPath(), f);
        AdRemover.Result r = AdRemover.process(file, new InsertedAudio.Rules());
        assertTrue(r.changed);
        assertEquals(f.length, r.sizeBefore);
        assertEquals(file.length(), r.sizeAfter);
        assertTrue(r.sizeAfter < r.sizeBefore);
        assertEquals(1, tmp.getRoot().list().length);

        AdRemover.Result again = AdRemover.process(file, new InsertedAudio.Rules());
        assertFalse(again.changed);
    }
}
