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
            push(1); expect(0);
            push(2); expect(0);
            push(3); expect(1);
            for (int i = 2; i <= 20; i += 2) {
                expect(i);
                push(i + 2);
                push(i + 3);
                expect(i + 1);
            }
            push(0);
            expect(22);
            expect(23);
            expect(0);
        }
        assertEquals(0, ring.underruns);
        assertEquals(0, ring.overflows);
    }

    @Test public void rearmsRevealALateProducerThatUnderrunsMiss() {
        push(1); expect(0);
        push(2); expect(0);
        push(3); expect(1);
        push(0); expect(2);
        // Two frames never arrive. The queued silence ends playback before the ring can starve.
        expect(3);
        expect(0);
        push(4); expect(0);
        push(5); expect(0);
        push(6); expect(4);
        assertEquals(0, ring.underruns);
        assertEquals(1, ring.rearms);
        assertEquals(7, ring.pushed);
        assertEquals(1, ring.zeros);
        assertEquals(4, ring.prebuffering);
        assertEquals(0, ring.idle);
        assertEquals(2, ring.size / 320);
    }

    private void expectFade() {
        ring.pull(frame);
        assertEquals(1590, frame[0]);
        for (int i = 1; i < 160; i++) assertTrue(frame[i] < frame[i - 1]);
        for (int i = 159; i < frame.length; i++) assertEquals(0, frame[i]);
    }

    @Test public void flushDiscardsQueueAndFadesBeforeFreshAudio() {
        push(1600); push(-1); push(-2);
        expect(1600);
        ring.flush();
        push(7); push(8); push(9);
        expectFade();
        expect(7);
        assertEquals(0, ring.underruns);
    }

    @Test public void countsDroppedFramesAndOneUnderrunPerGap() {
        for (int i = 1; i <= 12; i++) push(i == 12 ? 1600 : i);
        assertEquals(2, ring.overflows);
        for (int i = 3; i < 12; i++) expect(i);
        expect(1600);
        expectFade();
        expect(0);
        push(4); expect(0);
        assertEquals(1, ring.underruns);
    }
}
