package de.danoeh.antennapod.playback.service.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.junit.Test;

public class CrossfadeAudioProcessorTest {

    @Test
    public void pcm16PassThroughFadeOutAndFadeInAfterFlush() throws Exception {
        CrossfadeAudioProcessor proc = new CrossfadeAudioProcessor();
        AudioProcessor.AudioFormat fmt = new AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_16BIT);
        assertEquals(fmt, proc.configure(fmt));
        assertTrue(proc.isActive());
        proc.flush();

        // 1. Pass-through keeps constant amplitude 20000 untouched
        short[] inSamples = new short[200];
        for (int i = 0; i < inSamples.length; i++) {
            inSamples[i] = 20000;
        }
        ByteBuffer out = feedShorts(proc, inSamples);
        for (int i = 0; i < inSamples.length; i++) {
            assertEquals(20000, out.getShort());
        }

        // 2. Fade-out over 15 ms (~661 stereo frames at 44.1 kHz = 1322 shorts), then muted
        proc.startFadeOut();
        short[] fadeOutIn = new short[2000];
        for (int i = 0; i < fadeOutIn.length; i++) {
            fadeOutIn[i] = 20000;
        }
        ByteBuffer fadeOut = feedShorts(proc, fadeOutIn);
        short firstSample = fadeOut.getShort(0);
        short midSample = fadeOut.getShort(660 * 2); // ~mid fade
        short tailSample = fadeOut.getShort((fadeOutIn.length - 2) * 2);
        assertTrue("fade-out starts near full amplitude: " + firstSample, firstSample >= 19500);
        assertTrue("fade-out attenuates smoothly at midpoint: " + midSample, midSample > 5000 && midSample < 15000);
        assertEquals("fade-out holds silence after 15 ms", 0, tailSample);

        // 3. Arm fade-in + flush -> smooth cosine ramp 0 -> 20000 over 15 ms
        proc.armFadeIn();
        proc.flush();
        ByteBuffer fadeIn = feedShorts(proc, fadeOutIn);
        short fiFirst = fadeIn.getShort(0);
        short fiMid = fadeIn.getShort(660 * 2);
        short fiTail = fadeIn.getShort((fadeOutIn.length - 2) * 2);
        assertEquals("fade-in starts at 0", 0, fiFirst);
        assertTrue("fade-in rises smoothly at midpoint: " + fiMid, fiMid > 5000 && fiMid < 15000);
        assertEquals("fade-in returns to full amplitude", 20000, fiTail);
    }

    @Test
    public void pcmFloatFadeAndUnsupportedEncodingPassthrough() throws Exception {
        CrossfadeAudioProcessor proc = new CrossfadeAudioProcessor();
        AudioProcessor.AudioFormat unsupported = new AudioProcessor.AudioFormat(48000, 1, C.ENCODING_PCM_8BIT);
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, proc.configure(unsupported));
        assertFalse(proc.isActive());

        AudioProcessor.AudioFormat flt = new AudioProcessor.AudioFormat(48000, 1, C.ENCODING_PCM_FLOAT);
        assertEquals(flt, proc.configure(flt));
        proc.flush();
        proc.armFadeIn();
        proc.flush();

        int frames = 1000; // > 720 frames (15 ms at 48 kHz)
        ByteBuffer in = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder());
        for (int i = 0; i < frames; i++) {
            in.putFloat(1.0f);
        }
        in.flip();
        proc.queueInput(in);
        ByteBuffer out = proc.getOutput();
        assertEquals(0.0f, out.getFloat(0), 1e-4f);
        assertTrue(out.getFloat(360 * 4) > 0.3f && out.getFloat(360 * 4) < 0.7f);
        assertEquals(1.0f, out.getFloat((frames - 1) * 4), 1e-4f);
    }

    private static ByteBuffer feedShorts(CrossfadeAudioProcessor proc, short[] samples) {
        ByteBuffer in = ByteBuffer.allocateDirect(samples.length * 2).order(ByteOrder.nativeOrder());
        for (short s : samples) {
            in.putShort(s);
        }
        in.flip();
        proc.queueInput(in);
        return proc.getOutput();
    }
}
