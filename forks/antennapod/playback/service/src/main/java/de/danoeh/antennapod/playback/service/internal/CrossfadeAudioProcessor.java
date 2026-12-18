package de.danoeh.antennapod.playback.service.internal;

import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight PCM de-click processor for ad-splice jumps.
 * <p>
 * Applies a 15 ms raised-cosine fade-out immediately before an ad-skip jump, holds silence across
 * the brief seek boundary so zero ad samples leak, and applies a 15 ms raised-cosine fade-in on
 * the first decoded samples after {@link #onFlush}. Supports both {@link C#ENCODING_PCM_16BIT} and
 * {@link C#ENCODING_PCM_FLOAT} across arbitrary sample rates and channel counts.
 * <p>
 * External control methods ({@link #startFadeOut}, {@link #armFadeIn}, {@link #cancelFade}) publish
 * an atomic command slot that is drained exclusively on the audio thread in {@link #queueInput} and
 * {@link #onFlush}, eliminating cross-thread data races on {@code state} and {@code frameIndex}.
 */
@OptIn(markerClass = UnstableApi.class)
public final class CrossfadeAudioProcessor extends BaseAudioProcessor {
    public static final long FADE_DURATION_MS = 15L;
    private static final long MAX_MUTE_HOLD_MS = 250L;

    private static final int CMD_NONE = 0;
    private static final int CMD_FADE_OUT = 1;
    private static final int CMD_ARM_FADE_IN = 2;
    private static final int CMD_CANCEL = 3;

    private static final int STATE_PASS = 0;
    private static final int STATE_FADE_OUT = 1;
    private static final int STATE_HOLD_MUTE = 2;
    private static final int STATE_FADE_IN = 3;

    private final AtomicInteger pendingCommand = new AtomicInteger(CMD_NONE);

    // Audio-thread-only state
    private int state = STATE_PASS;
    private boolean pendingFadeIn;
    private int fadeFrames = 1;
    private int maxMuteFrames = 1;
    private int frameIndex;

    /** Starts a 15 ms cosine fade-out on the upcoming audio samples. Safe from any thread. */
    public void startFadeOut() {
        pendingCommand.set(CMD_FADE_OUT);
    }

    /**
     * Arms a 15 ms cosine fade-in after the next flush/seek and holds silence until flush arrives
     * so no ad audio leaks between the playback-thread trigger and the main-thread seek.
     */
    public void armFadeIn() {
        pendingCommand.set(CMD_ARM_FADE_IN);
    }

    /** Immediately clears any fade/mute state back to pass-through. Safe from any thread. */
    public void cancelFade() {
        pendingCommand.set(CMD_CANCEL);
    }

    private void drainCommand() {
        int cmd = pendingCommand.getAndSet(CMD_NONE);
        if (cmd == CMD_FADE_OUT) {
            frameIndex = 0;
            state = STATE_FADE_OUT;
        } else if (cmd == CMD_ARM_FADE_IN) {
            pendingFadeIn = true;
            frameIndex = 0;
            state = STATE_HOLD_MUTE;
        } else if (cmd == CMD_CANCEL) {
            pendingFadeIn = false;
            frameIndex = 0;
            state = STATE_PASS;
        }
    }

    @NonNull
    @Override
    protected AudioFormat onConfigure(@NonNull AudioFormat inputAudioFormat)
            throws UnhandledAudioFormatException {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT
                && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            return AudioFormat.NOT_SET;
        }
        fadeFrames = Math.max(1, (int) ((inputAudioFormat.sampleRate * FADE_DURATION_MS) / 1000L));
        maxMuteFrames = Math.max(fadeFrames,
                (int) ((inputAudioFormat.sampleRate * MAX_MUTE_HOLD_MS) / 1000L));
        return inputAudioFormat;
    }

    @Override
    public void queueInput(@NonNull ByteBuffer inputBuffer) {
        drainCommand();
        int remaining = inputBuffer.remaining();
        if (remaining == 0) {
            return;
        }
        ByteBuffer out = replaceOutputBuffer(remaining);
        if (state == STATE_PASS) {
            out.put(inputBuffer);
            out.flip();
            return;
        }

        int channels = inputAudioFormat.channelCount;
        int encoding = inputAudioFormat.encoding;
        int bytesPerSample = encoding == C.ENCODING_PCM_FLOAT ? 4 : 2;
        int frameBytes = bytesPerSample * channels;
        int frameCount = remaining / frameBytes;

        for (int f = 0; f < frameCount; f++) {
            float gain = nextFrameGain();
            if (encoding == C.ENCODING_PCM_16BIT) {
                for (int c = 0; c < channels; c++) {
                    short s = inputBuffer.getShort();
                    int scaled = Math.round(s * gain);
                    if (scaled > Short.MAX_VALUE) {
                        scaled = Short.MAX_VALUE;
                    } else if (scaled < Short.MIN_VALUE) {
                        scaled = Short.MIN_VALUE;
                    }
                    out.putShort((short) scaled);
                }
            } else {
                for (int c = 0; c < channels; c++) {
                    out.putFloat(inputBuffer.getFloat() * gain);
                }
            }
        }
        while (inputBuffer.hasRemaining()) {
            out.put(inputBuffer.get());
        }
        out.flip();
    }

    private float nextFrameGain() {
        if (state == STATE_PASS) {
            return 1.0f;
        }
        if (state == STATE_FADE_OUT) {
            double t = Math.min(1.0, (double) frameIndex / fadeFrames);
            float gain = (float) (0.5 * (1.0 + Math.cos(Math.PI * t)));
            frameIndex++;
            if (frameIndex >= fadeFrames) {
                frameIndex = 0;
                state = STATE_HOLD_MUTE;
            }
            return gain;
        }
        if (state == STATE_HOLD_MUTE) {
            frameIndex++;
            if (frameIndex >= maxMuteFrames) {
                // Safety valve: never stay muted indefinitely if a seek was cancelled
                pendingFadeIn = false;
                frameIndex = 0;
                state = STATE_FADE_IN;
            }
            return 0.0f;
        }
        // STATE_FADE_IN
        double t = Math.min(1.0, (double) frameIndex / fadeFrames);
        float gain = (float) (0.5 * (1.0 - Math.cos(Math.PI * t)));
        frameIndex++;
        if (frameIndex >= fadeFrames) {
            frameIndex = 0;
            state = STATE_PASS;
        }
        return gain;
    }

    @Override
    protected void onFlush(@NonNull StreamMetadata streamMetadata) {
        onFlush();
    }

    @Override
    protected void onFlush() {
        drainCommand();
        frameIndex = 0;
        if (pendingFadeIn || state == STATE_FADE_OUT || state == STATE_HOLD_MUTE) {
            pendingFadeIn = false;
            state = STATE_FADE_IN;
        } else {
            state = STATE_PASS;
        }
    }

    @Override
    protected void onReset() {
        pendingCommand.set(CMD_NONE);
        pendingFadeIn = false;
        frameIndex = 0;
        state = STATE_PASS;
    }
}
