package dev.mandel.antennapod.adcut;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import dev.mandel.antennapod.adcut.AdRemoverTest.Builder;
import dev.mandel.antennapod.adcut.AdRemoverTest.Enc;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class StreamingMp3AnalyzerTest {
    private static final Enc PROG = new Enc().seed(1);
    private static final Enc AD_FP = new Enc().original(0).seed(2);
    private static final Enc AD_RES = new Enc().seed(3);

    private static void feedInChunks(StreamingMp3Analyzer a, byte[] data, int chunkSize) {
        for (int p = 0; p < data.length; p += chunkSize) {
            a.append(data, p, Math.min(chunkSize, data.length - p));
        }
    }

    @Test
    public void smallIrregularChunksMatchBatchParseFrameForFrame() {
        byte[] data = new Builder().id3("TIT2", "TLEN")
                .info(PROG, AdRemoverTest.framesFor(200), true)
                .run(PROG, AdRemoverTest.framesFor(80), 129)
                .bytes(new byte[512])
                .run(PROG, AdRemoverTest.framesFor(120), 129, 129)
                .build();
        Mp3Stream batch = Mp3Stream.parse(ByteBuffer.wrap(data));

        StreamingMp3Analyzer analyzer = new StreamingMp3Analyzer(new InsertedAudio.Rules(), data.length, true);
        feedInChunks(analyzer, data, 137);
        analyzer.finish();
        Mp3Stream streamed = analyzer.toMp3Stream();

        assertNull(streamed.unsupported);
        assertEquals(batch.audioStart, streamed.audioStart);
        assertEquals(batch.audioEnd, streamed.audioEnd);
        assertEquals(batch.count, streamed.count);
        assertEquals(batch.infoFrame, streamed.infoFrame);
        assertEquals(batch.junkBytes, streamed.junkBytes);
        for (int i = 0; i < batch.count; i++) {
            assertEquals(batch.offset(i), streamed.offset(i));
            assertEquals(batch.length(i), streamed.length(i));
            assertEquals(batch.header(i), streamed.header(i));
            assertEquals(batch.mainDataBegin(i), streamed.mainDataBegin(i));
        }
    }

    @Test
    public void rule1ReservoirFreeDetectsPreAndMidRollBeforeEof() {
        // 30s reservoir-free pre-roll + 300s programme + 45s mid-roll + 300s programme
        byte[] pre = new Builder().id3("TIT2")
                .run(AD_RES, AdRemoverTest.framesFor(30), 0, 0).build();
        byte[] p1 = new Builder().run(PROG, AdRemoverTest.framesFor(300), 129, 129).build();
        byte[] mid = new Builder().run(AD_RES, AdRemoverTest.framesFor(45), 0, 0).build();
        byte[] p2 = new Builder().run(PROG, AdRemoverTest.framesFor(300), 129, 129).build();
        long totalLen = (long) pre.length + p1.length + mid.length + p2.length;

        List<EditMap> updates = new ArrayList<>();
        StreamingMp3Analyzer a = new StreamingMp3Analyzer(
                new InsertedAudio.Rules(), totalLen, true, (m, p) -> updates.add(m));

        // Feed pre-roll: should flag LIKELY_PREROLL immediately
        feedInChunks(a, pre, 4096);
        assertEquals(StreamingMp3Analyzer.PreRollProbe.LIKELY_PREROLL, a.preRollProbe());
        assertTrue(a.editMap().isEmpty());

        // Feed first 30s of p1: pre-roll should now be detected WITHOUT waiting for EOF!
        int p1Part = p1.length / 10;
        feedInChunks(a, slice(p1, 0, p1Part), 4096);
        assertEquals(1, a.editMap().activeSpans.size());
        assertTrue(a.editMap().activeSpans.get(0).provisional);
        assertEquals(0L, a.editMap().activeSpans.get(0).startUs);
        assertEquals(30.0, a.editMap().activeSpans.get(0).endUs / 1e6, 0.5);
        assertEquals(StreamingMp3Analyzer.PreRollProbe.RESOLVED, a.preRollProbe());

        // Feed rest of p1 + mid + first 30s of p2: mid-roll should ALSO be detected before EOF!
        feedInChunks(a, slice(p1, p1Part, p1.length), 4096);
        feedInChunks(a, mid, 4096);
        feedInChunks(a, slice(p2, 0, p2.length / 10), 4096);
        assertEquals(2, a.editMap().activeSpans.size());
        assertEquals(330.0, a.editMap().activeSpans.get(1).startUs / 1e6, 0.5);
        assertEquals(375.0, a.editMap().activeSpans.get(1).endUs / 1e6, 0.5);

        // Finish with rest of p2
        feedInChunks(a, slice(p2, p2.length / 10, p2.length), 4096);
        InsertedAudio.Plan finalPlan = a.finish();
        assertEquals(2, finalPlan.cut.size());
        assertTrue(a.editMap().isFinal);
        assertEquals(2, a.editMap().activeSpans.size());
        assertFalse(a.editMap().activeSpans.get(0).provisional);
        assertFalse(updates.isEmpty());
    }

    @Test
    public void rule1KeepsEarlierSpansWhileTheNextAdIsStillArriving() {
        byte[] pre = new Builder().id3("TIT2")
                .run(AD_RES, AdRemoverTest.framesFor(30), 0, 0).build();
        byte[] p1 = new Builder().run(PROG, AdRemoverTest.framesFor(300), 129, 129).build();
        byte[] mid = new Builder().run(AD_RES, AdRemoverTest.framesFor(60), 0, 0).build();
        byte[] p2 = new Builder().run(PROG, AdRemoverTest.framesFor(300), 129, 129).build();
        long totalLen = (long) pre.length + p1.length + mid.length + p2.length;

        List<EditMap> updates = new ArrayList<>();
        StreamingMp3Analyzer a = new StreamingMp3Analyzer(
                new InsertedAudio.Rules(), totalLen, true, (m, p) -> updates.add(m));
        feedInChunks(a, pre, 4096);
        feedInChunks(a, p1, 4096);
        assertEquals(1, a.editMap().activeSpans.size());
        for (int part = 1; part <= 4; part++) {
            feedInChunks(a, slice(mid, mid.length * (part - 1) / 4, mid.length * part / 4), 4096);
            assertEquals("pre-roll retracted with " + part + "/4 of the mid-roll fetched",
                    1, a.editMap().activeSpans.size());
        }
        feedInChunks(a, slice(p2, 0, p2.length / 10), 4096);
        assertEquals(2, a.editMap().activeSpans.size());
        for (EditMap m : updates) {
            assertFalse("no update may drop the pre-roll", m.activeSpans.isEmpty());
        }
    }

    @Test
    public void rule2FingerprintDetectsBeforeEof() {
        byte[] pre = new Builder().id3("TIT2").run(AD_FP, AdRemoverTest.framesFor(30), 0, 300).build();
        byte[] p1 = new Builder().run(PROG, AdRemoverTest.framesFor(300), 0, 129).build();
        byte[] mid = new Builder().run(AD_FP, AdRemoverTest.framesFor(40), 0, 300).build();
        byte[] p2 = new Builder().run(PROG, AdRemoverTest.framesFor(300), 129, 129).build();
        long totalLen = (long) pre.length + p1.length + mid.length + p2.length;

        InsertedAudio.Rules rules = new InsertedAudio.Rules();
        rules.expectedSeconds = 600;
        StreamingMp3Analyzer a = new StreamingMp3Analyzer(rules, totalLen, true);

        feedInChunks(a, pre, 8192);
        // Longer than feed duration -> LIKELY_PREROLL
        assertEquals(StreamingMp3Analyzer.PreRollProbe.LIKELY_PREROLL, a.preRollProbe());

        feedInChunks(a, p1, 8192);
        // After 300s of programme, pre-roll must already be detected before mid/p2 arrive
        assertEquals(1, a.editMap().activeSpans.size());
        assertEquals(30.0, a.editMap().activeSpans.get(0).endUs / 1e6, 0.5);

        feedInChunks(a, mid, 8192);
        feedInChunks(a, slice(p2, 0, p2.length / 5), 8192);
        assertEquals(2, a.editMap().activeSpans.size());

        feedInChunks(a, slice(p2, p2.length / 5, p2.length), 8192);
        InsertedAudio.Plan fin = a.finish();
        assertEquals(2, fin.cut.size());
        assertEquals(InsertedAudio.FINGERPRINT, fin.rule);
    }

    @Test
    public void rule3ResetBoundedDetectsPreRollEarlyAndPostRollAtEof() {
        // Same flags & reservoir, rare mdb=0 resets: 60s pre-roll (mdb=400) + 600s programme (mdb=129) + 45s post-roll (mdb=400)
        byte[] pre = new Builder().run(PROG, AdRemoverTest.framesFor(60), 0, 400).build();
        byte[] prog = new Builder().run(PROG, AdRemoverTest.framesFor(600), 0, 129).build();
        byte[] post = new Builder().run(PROG, AdRemoverTest.framesFor(45), 0, 400).build();
        long totalLen = (long) pre.length + prog.length + post.length;

        InsertedAudio.Rules rules = new InsertedAudio.Rules();
        rules.expectedSeconds = 600;
        StreamingMp3Analyzer a = new StreamingMp3Analyzer(rules, totalLen, true);

        feedInChunks(a, pre, 8192);
        // Feed 320s of programme (> 300s programmePieceSeconds) — pre-roll must be detected before EOF!
        int halfProg = (int) (prog.length * 0.55);
        feedInChunks(a, slice(prog, 0, halfProg), 8192);
        assertEquals(1, a.editMap().activeSpans.size());
        assertEquals(60.0, a.editMap().activeSpans.get(0).endUs / 1e6, 0.5);
        assertEquals(InsertedAudio.RESETS, a.editMap().activeSpans.get(0).rule);

        // Finish remaining programme + post-roll
        feedInChunks(a, slice(prog, halfProg, prog.length), 8192);
        feedInChunks(a, post, 8192);
        InsertedAudio.Plan fin = a.finish();
        assertEquals(2, fin.cut.size());
        assertEquals(2, a.editMap().activeSpans.size());
    }

    @Test
    public void provisionalSpansRetractWhenGuardrailTripsLater() {
        // Start with a 60s reservoir-free pre-roll + 120s programme -> provisionally cut (< 25% of 400s).
        // Then 100s more reservoir-free audio arrives, pushing total cut to 160/400 = 40% > 25% -> RETRACT!
        byte[] pre = new Builder().run(AD_RES, AdRemoverTest.framesFor(60), 0, 0).build();
        byte[] p1 = new Builder().run(PROG, AdRemoverTest.framesFor(120), 129, 129).build();
        byte[] bigMid = new Builder().run(AD_RES, AdRemoverTest.framesFor(100), 0, 0).build();
        byte[] p2 = new Builder().run(PROG, AdRemoverTest.framesFor(120), 129, 129).build();
        long totalLen = (long) pre.length + p1.length + bigMid.length + p2.length;

        StreamingMp3Analyzer a = new StreamingMp3Analyzer(new InsertedAudio.Rules(), totalLen, true);
        feedInChunks(a, pre, 8192);
        feedInChunks(a, p1, 8192);
        // Provisionally cut the 60s pre-roll (60 / 400 = 15% <= 25%)
        assertEquals(1, a.editMap().activeSpans.size());

        // Now feed the 100s mid-roll + p2 -> 160 / 400 = 40% > 25% -> retracted!
        feedInChunks(a, bigMid, 8192);
        feedInChunks(a, p2, 8192);
        assertTrue("provisional spans should retract when >25% guardrail trips", a.editMap().isEmpty());
        InsertedAudio.Plan fin = a.finish();
        assertTrue(fin.cut.isEmpty());
        assertNotNull(fin.refused);
    }

    @Test
    public void chapAllowedInNonDestructiveModeAndRefusedInDestructiveMode() {
        byte[] data = new Builder().id3("TIT2", "CHAP")
                .run(AD_RES, AdRemoverTest.framesFor(30), 0, 0)
                .run(PROG, AdRemoverTest.framesFor(300), 129, 129)
                .build();

        InsertedAudio.Plan destructive = AdRemover.analyze(ByteBuffer.wrap(data), new InsertedAudio.Rules(), false);
        assertTrue(destructive.cut.isEmpty());
        assertTrue(destructive.refused != null && destructive.refused.contains("CHAP"));

        InsertedAudio.Plan nonDestructive = AdRemover.analyze(ByteBuffer.wrap(data), new InsertedAudio.Rules(), true);
        assertEquals(1, nonDestructive.cut.size());
    }

    @Test
    public void cleanStreamReportsLikelyCleanImmediately() {
        byte[] data = new Builder().id3("TIT2")
                .run(PROG, AdRemoverTest.framesFor(300), 0, 129).build();
        InsertedAudio.Rules rules = new InsertedAudio.Rules();
        rules.expectedSeconds = 300;
        StreamingMp3Analyzer a = new StreamingMp3Analyzer(rules, data.length, true);
        // Feed only first ~3s (~50 KiB)
        feedInChunks(a, slice(data, 0, 50_000), 4096);
        assertEquals(StreamingMp3Analyzer.PreRollProbe.LIKELY_CLEAN, a.preRollProbe());
        assertEquals(300.0, a.estimatedTotalSeconds(), 5.0);
    }

    @Test
    public void vbrFrameIndexProvidesExactSeekMapping() {
        Enc vbr = new Enc().vbr().seed(9);
        int frames = AdRemoverTest.framesFor(120);
        byte[] data = new Builder().id3("TIT2")
                .info(vbr, frames, false)
                .run(vbr, frames, 0, 129).build();
        StreamingMp3Analyzer a = new StreamingMp3Analyzer(new InsertedAudio.Rules(), data.length, true);
        feedInChunks(a, data, 4096);
        a.finish();

        Mp3FrameIndex idx = a.frameIndex();
        assertEquals(120.0, a.estimatedTotalSeconds(), 0.2);
        long midTimeUs = 60_000_000L;
        long off = idx.findByteOffsetForTimeUs(midTimeUs);
        assertTrue(off > 0);
        long backUs = idx.findTimeUsForByteOffset(off);
        assertEquals(midTimeUs, backUs, 30_000L);
        assertEquals(-1L, idx.findByteOffsetForTimeUs(200_000_000L));
    }

    @Test
    public void omnyStingBeforePreRollResolvesProbeImmediatelyWhenCutDetected() {
        // 4.5s reservoir-using sting + 90s reservoir-free pre-roll + 300s programme (Omny/iHeart pattern)
        Enc sting = new Enc().original(0).seed(5);
        byte[] s0 = new Builder().id3("TIT2").run(sting, AdRemoverTest.framesFor(4.5), 129, 129).build();
        byte[] pre = new Builder().run(AD_RES, AdRemoverTest.framesFor(90), 0, 0).build();
        byte[] prog = new Builder().run(PROG, AdRemoverTest.framesFor(300), 129, 129).build();
        long totalLen = (long) s0.length + pre.length + prog.length;

        InsertedAudio.Rules rules = new InsertedAudio.Rules();
        rules.expectedSeconds = 305;
        StreamingMp3Analyzer a = new StreamingMp3Analyzer(rules, totalLen, true);
        feedInChunks(a, s0, 4096);
        assertEquals(StreamingMp3Analyzer.PreRollProbe.LIKELY_PREROLL, a.preRollProbe());
        feedInChunks(a, pre, 4096);
        feedInChunks(a, slice(prog, 0, prog.length / 8), 4096); // ~37s programme -> ~131s parsed total
        assertEquals(1, a.editMap().activeSpans.size());
        assertEquals(4.5, a.editMap().activeSpans.get(0).startUs / 1e6, 0.5);
        assertEquals("probe must resolve immediately once sting+pre-roll is detected",
                StreamingMp3Analyzer.PreRollProbe.RESOLVED, a.preRollProbe());
    }

    @Test
    public void rule2LongPreRollDetectsOnceProgrammeExceedsHalfParsedPrefix() {
        // 150s pre-roll + 1800s programme: should detect once ~160s of programme arrives (~310s), not 600s
        byte[] pre = new Builder().id3("TIT2").run(AD_FP, AdRemoverTest.framesFor(150), 0, 300).build();
        byte[] prog = new Builder().run(PROG, AdRemoverTest.framesFor(1800), 0, 129).build();
        long totalLen = (long) pre.length + prog.length;

        InsertedAudio.Rules rules = new InsertedAudio.Rules();
        rules.expectedSeconds = 1800;
        StreamingMp3Analyzer a = new StreamingMp3Analyzer(rules, totalLen, true);
        feedInChunks(a, pre, 8192);
        // Feed 175s of programme (~325s parsed total, < 600s)
        feedInChunks(a, slice(prog, 0, (int) ((long) prog.length * 175 / 1800)), 8192);
        assertEquals(1, a.editMap().activeSpans.size());
        assertEquals(150.0, a.editMap().activeSpans.get(0).endUs / 1e6, 1.0);
        assertEquals(StreamingMp3Analyzer.PreRollProbe.RESOLVED, a.preRollProbe());
    }

    @Test
    public void rule3LongPreRollDoesNotMarkProbeResolvedBeforeProgrammeSegmentCompletes() {
        // 120s pre-roll + 600s programme: Rule 3 needs 120 + 300 = 420s parsed
        byte[] pre = new Builder().run(PROG, AdRemoverTest.framesFor(120), 0, 400).build();
        byte[] prog = new Builder().run(PROG, AdRemoverTest.framesFor(600), 0, 129).build();
        long totalLen = (long) pre.length + prog.length;

        InsertedAudio.Rules rules = new InsertedAudio.Rules();
        rules.expectedSeconds = 600;
        StreamingMp3Analyzer a = new StreamingMp3Analyzer(rules, totalLen, true);
        feedInChunks(a, pre, 8192);
        // At 360s parsed (120s pre-roll + 240s prog), probe must still be LIKELY_PREROLL
        int cut1 = (int) ((long) prog.length * 240 / 600);
        int cut2 = (int) ((long) prog.length * 315 / 600);
        feedInChunks(a, slice(prog, 0, cut1), 8192);
        assertEquals(StreamingMp3Analyzer.PreRollProbe.LIKELY_PREROLL, a.preRollProbe());
        // After 315s prog (~435s parsed), Rule 3 detects the 120s pre-roll and resolves probe
        feedInChunks(a, slice(prog, cut1, cut2), 8192);
        assertEquals(1, a.editMap().activeSpans.size());
        assertEquals(120.0, a.editMap().activeSpans.get(0).endUs / 1e6, 1.0);
        assertEquals(StreamingMp3Analyzer.PreRollProbe.RESOLVED, a.preRollProbe());
    }

    private static byte[] slice(byte[] src, int from, int to) {
        byte[] out = new byte[to - from];
        System.arraycopy(src, from, out, 0, out.length);
        return out;
    }
}
