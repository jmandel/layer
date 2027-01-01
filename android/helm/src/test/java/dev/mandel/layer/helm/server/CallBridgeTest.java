package dev.mandel.layer.helm.server;

import dev.mandel.layer.helm.server.CallBridge.StreamingResampler;
import dev.mandel.layer.helm.server.CallBridge.UplinkRing;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

public class CallBridgeTest {
    @Test public void hangupBeforeOpenSkipsRegistrationAndDial() {
        CallBridge bridge = new CallBridge(null, () -> {
            throw new AssertionError("Cancelled session was registered");
        });
        bridge.hangup("cancelled");
        assertNull(bridge.open("cancelled", "+12125550100"));
        assertTrue(bridge.state("cancelled").contains("Unknown call"));
    }

    @Test public void detachBeforeAttachSkipsRegistration() {
        CallBridge bridge = new CallBridge(null, () -> {
            throw new AssertionError("Cancelled attach was registered");
        });
        bridge.detach("cancelled");
        assertNull(bridge.attach("cancelled", false));
        assertTrue(bridge.state("cancelled").contains("Unknown call"));
    }

    @Test public void parseTelecomCallsHandlesAospFormatsAndIgnoresDuplicatesAndHistory() {
        String aosp = "CallsManager:\n" +
                "  mCalls:\n" +
                "    [TC@8, ACTIVE, com.android.phone/TelephonyConnectionService, tel:************, 0, childs(0), has_parent(false), [sup_hld mut sep_cnf dis_cnf], [HD]]\n" +
                "  mCallAudioManager:\n" +
                "    All calls:\n" +
                "      [TC@8, ACTIVE, com.android.phone/TelephonyConnectionService, tel:************]\n" +
                "    Foreground call:\n" +
                "      [TC@8, ACTIVE, com.android.phone/TelephonyConnectionService, tel:************]\n" +
                "Historical Calls:\n" +
                "  CallTC@7 [TC@7, DISCONNECTED]\n";
        java.util.List<CallBridge.TelecomCall> parsed = CallBridge.parseTelecomCalls(aosp);
        assertEquals(1, parsed.size());
        assertEquals("TC@8", parsed.get(0).id);
        assertEquals("ACTIVE", parsed.get(0).state);
        assertFalse(parsed.get(0).conference);
        assertFalse(parsed.get(0).selfManaged);
        assertTrue(parsed.get(0).isLive());

        String multiAndFlags = "CallsManager:\n" +
                "  mCalls:\n" +
                "    [TC@9, ACTIVE, com.android.phone/Telephony, tel:************, 0, childs(2), has_parent(false), [], []]\n" +
                "    [TC@10, RINGING, com.whatsapp/Voip, tel:************, 0, childs(0), has_parent(false), [], [self_mgd]]\n" +
                "    [TC@11, DISCONNECTED, com.android.phone/Telephony, tel:************, 0, childs(0), has_parent(false), [], []]\n" +
                "  mCallAudioManager:\n";
        java.util.List<CallBridge.TelecomCall> flags = CallBridge.parseTelecomCalls(multiAndFlags);
        assertEquals(3, flags.size());
        assertTrue(flags.get(0).conference);
        assertFalse(flags.get(0).selfManaged);
        assertTrue(flags.get(1).selfManaged);
        assertFalse(flags.get(2).isLive());

        String keyValue = "Call TC@12 state=DIALING\n" +
                "Call TC@13\n" +
                "  state=ACTIVE\n" +
                "Event Log:\n" +
                "Call TC@14 state=ACTIVE\n";
        java.util.List<CallBridge.TelecomCall> kv = CallBridge.parseTelecomCalls(keyValue);
        assertEquals(2, kv.size());
        assertEquals("TC@12", kv.get(0).id);
        assertEquals("DIALING", kv.get(0).state);
        assertEquals("TC@13", kv.get(1).id);
        assertEquals("ACTIVE", kv.get(1).state);
    }

    @Test public void stateReportsEveryCounter() throws Exception {
        org.json.JSONObject state = new org.json.JSONObject(new CallBridge(null, () -> null).state("none"));
        for (String key : new String[]{
                "requestedRxRate", "requestedTxRate", "rxRate", "txRate", "rxChannelCount", "txChannelCount",
                "requestedTxBufferFrames", "setBufferResult", "txBufferFrames", "txBufferCapacityFrames",
                "rxBufferFrames", "trackInstances", "trackUnderruns", "rxFrames", "txFrames", "txPushedFrames",
                "txZeroFrames", "txRearms", "txPrebufferFrames", "txIdleFrames", "txUnderruns", "txOverflows",
                "ringOccupancy", "rxEvictions", "rxEvictedBytes", "rxDroppedFrames", "flushes", "txEpoch",
                "flushedRingFrames", "micMute", "audioMode", "commDevice"}) assertTrue(key, state.has(key));
        assertEquals("Ended", state.getString("state"));
        assertTrue(state.isNull("commDevice"));
    }

    private static short[] tone(int rate, int hz) {
        short[] samples = new short[rate / 5];
        for (int i = 0; i < samples.length; i++)
            samples[i] = (short) Math.round(12000 * Math.sin(2 * Math.PI * hz * i / rate));
        return samples;
    }

    @Test public void identityBorrowsPcm() {
        short[] pcm = {Short.MIN_VALUE, -1, 0, 1, Short.MAX_VALUE};
        assertSame(pcm, new StreamingResampler(16000, 16000).convert(pcm, pcm.length));
    }

    @Test public void streamingMatchesSingleShotAndPreservesSpeechBand() {
        for (int rate : new int[]{8000, 48000}) {
            checkTone(rate, 16000);
            checkTone(16000, rate);
        }
    }

    private static void checkTone(int from, int to) {
        short[] input = tone(from, 440);
        short[] expected = new StreamingResampler(from, to).convert(input, input.length);
        StreamingResampler stream = new StreamingResampler(from, to);
        short[] actual = new short[to / 5];
        int step = from / 50;
        for (int i = 0; i < input.length; i += step) {
            short[] chunk = stream.convert(Arrays.copyOfRange(input, i, i + step), step);
            assertEquals(to / 50, chunk.length);
            System.arraycopy(chunk, 0, actual, i / step * chunk.length, chunk.length);
        }
        assertArrayEquals(expected, actual);
        // Correlate an integer number of periods, ignoring startup and FIR delay.
        double sin = 0, cos = 0;
        for (int i = to / 10; i < actual.length; i++) {
            double x = 2 * Math.PI * 440 * i / to;
            sin += actual[i] * Math.sin(x);
            cos += actual[i] * Math.cos(x);
        }
        assertEquals(12000, Math.hypot(sin, cos) * 20 / to, 120);
    }

    @Test public void rejectsAliasAboveNyquist() {
        short[] input = tone(48000, 12000);
        short[] out = new StreamingResampler(48000, 16000).convert(input, input.length);
        for (int i = 32; i < out.length; i++) assertTrue(Math.abs(out[i]) < 120);
    }

    private final UplinkRing ring = new UplinkRing();
    private final short[] frame = new short[320];

    private void push(int sample) {
        byte[] bytes = new byte[640];
        for (int i = 0; i < bytes.length; i += 2) {
            bytes[i] = (byte) sample;
            bytes[i + 1] = (byte) (sample >> 8);
        }
        ring.push(bytes);
    }

    private void expect(int sample) {
        ring.pull(frame);
        for (short value : frame) assertEquals(sample, value);
    }

    @Test public void prebuffersEachSpurtAndAbsorbsBurstJitter() {
        for (int spurt = 0; spurt < 2; spurt++) {
            push(0); expect(0);
            for (int i = 1; i < UplinkRing.PREBUFFER_FRAMES; i++) {
                push(i); expect(0);
            }
            push(UplinkRing.PREBUFFER_FRAMES); expect(1);
            for (int i = 2; i <= 20; i += 2) {
                expect(i);
                push(i + UplinkRing.PREBUFFER_FRAMES - 1);
                push(i + UplinkRing.PREBUFFER_FRAMES);
                expect(i + 1);
            }
            push(0);
            for (int i = 22; i <= 20 + UplinkRing.PREBUFFER_FRAMES; i++) expect(i);
            expect(0);
        }
        assertEquals(0, ring.underruns);
        assertEquals(0, ring.overflows);
    }

    @Test public void rearmsRevealALateProducerThatUnderrunsMiss() {
        for (int i = 1; i < UplinkRing.PREBUFFER_FRAMES; i++) {
            push(i); expect(0);
        }
        push(UplinkRing.PREBUFFER_FRAMES); expect(1);
        push(0); expect(2);
        // Trailing frames never arrive. The queued silence ends playback before the ring can starve.
        for (int i = 3; i <= UplinkRing.PREBUFFER_FRAMES; i++) expect(i);
        expect(0);
        for (int i = 1; i < UplinkRing.PREBUFFER_FRAMES; i++) {
            push(10 + i); expect(0);
        }
        push(10 + UplinkRing.PREBUFFER_FRAMES); expect(11);
        assertEquals(0, ring.underruns);
        assertEquals(1, ring.rearms);
        assertEquals(UplinkRing.PREBUFFER_FRAMES * 2 + 1, ring.pushed);
        assertEquals(1, ring.zeros);
        assertEquals((UplinkRing.PREBUFFER_FRAMES - 1) * 2, ring.prebuffering);
        assertEquals(0, ring.idle);
        assertEquals(UplinkRing.PREBUFFER_FRAMES - 1, ring.size / 320);
    }

    private void expectFade() {
        ring.pull(frame);
        assertEquals(1590, frame[0]);
        for (int i = 1; i < 160; i++) assertTrue(frame[i] < frame[i - 1]);
        for (int i = 159; i < frame.length; i++) assertEquals(0, frame[i]);
    }

    @Test public void flushDiscardsQueueAndFadesBeforeFreshAudio() {
        push(1600);
        for (int i = 1; i < UplinkRing.PREBUFFER_FRAMES; i++) push(-i);
        expect(1600);
        ring.flush();
        for (int i = 0; i < UplinkRing.PREBUFFER_FRAMES; i++) push(7 + i);
        expectFade();
        expect(7);
        assertEquals(0, ring.underruns);
    }

    @Test public void countsDroppedFramesAndOneUnderrunPerGap() {
        int total = UplinkRing.CAPACITY_FRAMES + 2;
        for (int i = 1; i <= total; i++) push(i == total ? 1600 : i);
        assertEquals(2, ring.overflows);
        for (int i = 3; i < total; i++) expect(i);
        expect(1600);
        expectFade();
        expect(0);
        push(4); expect(0);
        assertEquals(1, ring.underruns);
    }
}
