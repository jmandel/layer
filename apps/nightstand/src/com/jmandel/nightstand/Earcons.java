package com.jmandel.nightstand;

import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import java.util.List;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;

/**
 * Short, quiet tones for the configured headphones only. A track starts out muted and holding nothing
 * but silence. The tone isn't handed to it until Android reports that it's routed to the headphones.
 */
final class Earcons {
    enum Cue {
        PAUSE(70, 330, 247), OPEN(70, 262, 392), CLOSE(70, 392, 262),
        /** The far right end of the Shelf. */
        END(160, 131),
        /** The volume won't go any further. */
        LIMIT(60, 98);

        final int noteMs;
        final int[] hz;

        Cue(int noteMs, int... hz) {
            this.noteMs = noteMs;
            this.hz = hz;
        }
    }

    static final int RATE = 44_100;
    /** Peak level, about -18 dB, under the media volume and its cap. */
    static final double LEVEL = 0.12;
    private static final long ROUTE_WAIT_MS = 500;

    private final Handler handler;
    private final Supplier<AudioDeviceInfo> headphones;
    private final ToDoubleFunction<AudioDeviceInfo> gain;
    private final Runnable check = this::check;
    private AudioTrack track;
    private AudioDeviceInfo target;
    private short[] waiting;       // the tone, until the route is known
    private long stopAt;

    Earcons(Handler handler, Supplier<AudioDeviceInfo> headphones, ToDoubleFunction<AudioDeviceInfo> gain) {
        this.handler = handler;
        this.headphones = headphones;
        this.gain = gain;
    }

    /** Each note swells in over 8 ms and dies away to nothing, so there are no clicks. */
    static short[] samples(Cue cue) {
        int note = RATE * cue.noteMs / 1000, attack = RATE * 8 / 1000;
        short[] out = new short[note * cue.hz.length];
        for (int i = 0; i < out.length; i++) {
            int n = i % note;
            double left = 1 - (double) n / note;
            double envelope = Math.min(1, (double) n / attack) * left * left;
            out[i] = (short) (Short.MAX_VALUE * LEVEL * envelope
                    * Math.sin(2 * Math.PI * cue.hz[i / note] * n / RATE));
        }
        return out;
    }

    void play(Cue cue) {
        stop();
        target = headphones.get();
        if (target == null) return;
        try {
            short[] tone = samples(cue);
            int lead = Math.max(RATE / 20, AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT) / 2);
            // Room for the silence before, the tone, and the same silence after to push it all out.
            track = new AudioTrack.Builder().setAudioAttributes(SpokenMatches.AUDIO)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(2 * (2 * lead + tone.length)).build();
            track.setVolume(0);
            if (!track.setPreferredDevice(target)) {
                stop();
                return;
            }
            track.setStartThresholdInFrames(lead);
            track.write(new short[lead], 0, lead, AudioTrack.WRITE_NON_BLOCKING);
            waiting = new short[tone.length + lead];
            System.arraycopy(tone, 0, waiting, 0, tone.length);
            stopAt = SystemClock.uptimeMillis() + ROUTE_WAIT_MS;
            track.play();
            check();
        } catch (RuntimeException e) {
            Log.w(Podcasts.TAG, "cannot play cue", e);
            stop();
        }
    }

    private void check() {
        if (track == null) return;
        AudioDeviceInfo now = headphones.get();
        List<AudioDeviceInfo> routes = SpokenMatches.routes(track);
        boolean unknown = routes.isEmpty() && waiting != null;   // still silent while Android sets up the track
        boolean right = routes.size() == 1 && routes.get(0).getId() == target.getId();
        if (now == null || now.getId() != target.getId() || !(right || unknown)
                || SystemClock.uptimeMillis() >= stopAt) {
            stop();
            return;
        }
        if (right && waiting != null) {
            track.setVolume((float) gain.applyAsDouble(target));
            track.write(waiting, 0, waiting.length, AudioTrack.WRITE_NON_BLOCKING);
            // Bluetooth plays late; stopping early would cut the tone off.
            stopAt = SystemClock.uptimeMillis() + 1000L * waiting.length / RATE + 500;
            waiting = null;
        }
        handler.postDelayed(check, waiting != null ? 10 : 50);
    }

    void stop() {
        handler.removeCallbacks(check);
        if (track != null) track.release();
        track = null;
        waiting = null;
        target = null;
    }
}
