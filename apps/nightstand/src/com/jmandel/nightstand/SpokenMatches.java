package com.jmandel.nightstand;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioRouting;
import android.media.MediaPlayer;
import android.media.browse.MediaBrowser.MediaItem;
import android.os.Build;
import android.os.Handler;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.Consumer;
import java.util.function.ToDoubleFunction;

/**
 * Synthesizes to a private file. Only our headphone-routed player can make it audible.
 * In simulation without headphones, each prompt is only captioned, for about as long as it would take to say.
 */
final class SpokenMatches {
    static final AudioAttributes AUDIO = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();

    private final Handler handler;
    private final Supplier<AudioDeviceInfo> headphones;
    private final ToDoubleFunction<AudioDeviceInfo> gain;
    private final Consumer<String> offeredTitle, caption;
    private final BooleanSupplier captionsOnly;
    private final File cache;
    private final TextToSpeech speech;
    private boolean ready, closed, started, audible, captioning;
    private float appliedGain;
    private List<MediaItem> choices = Collections.emptyList();
    private String message;
    private int next, serial;
    private String utterance;
    private File clip;
    private MediaPlayer player;
    private AudioDeviceInfo target;
    private MediaItem speaking, offered;
    private final Runnable advance = this::sayNext;
    private final Runnable guard = this::checkRoute;

    SpokenMatches(Context ctx, Handler handler, Supplier<AudioDeviceInfo> headphones,
                  ToDoubleFunction<AudioDeviceInfo> gain, Consumer<String> offeredTitle,
                  BooleanSupplier captionsOnly, Consumer<String> caption) {
        this.handler = handler;
        this.headphones = headphones;
        this.gain = gain;
        this.offeredTitle = offeredTitle;
        this.captionsOnly = captionsOnly;
        this.caption = caption;
        cache = ctx.getCacheDir();
        speech = new TextToSpeech(ctx, status -> handler.post(() -> initialized(status)));
    }

    private void initialized(int status) {
        if (closed || status != TextToSpeech.SUCCESS) return;
        ready = true;
        speech.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) {}
            @Override public void onDone(String id) {
                handler.post(() -> { if (id.equals(utterance)) playClip(); });
            }
            @Override public void onError(String id) {
                handler.post(() -> { if (id.equals(utterance)) stop(); });
            }
        });
        sayNext();
    }

    void offer(List<MediaItem> matches) {
        stop();
        choices = matches;
        sayNext();
    }

    void message(String text) {
        stop();
        message = text;
        sayNext();
    }

    MediaItem offered() { return offered; }
    boolean active() { return target != null || captioning; }

    private void sayNext() {
        clearOffer();
        if (closed || (message == null && next >= choices.size())) {
            stop();
            return;
        }
        target = headphones.get();
        captioning = target == null && captionsOnly.getAsBoolean();
        if (target == null && !captioning) {
            Log.i(Podcasts.TAG, "speech suppressed: no exclusive headphone route");
            stop();
            return;
        }
        if (!ready && !captioning) return;
        String text = message;
        speaking = null;
        if (text == null) {
            speaking = choices.get(next++);
            text = speaking.getDescription().getTitle().toString();
        }
        message = null;
        caption.accept(text);
        if (captioning) {
            // Stops here: no speech engine, no player.
            offered = speaking;
            if (offered != null) offeredTitle.accept(text);
            handler.postDelayed(advance, 600 + 60L * text.length() + 1000);
            return;
        }
        utterance = Integer.toString(++serial);
        try {
            clip = File.createTempFile("spoken-", ".wav", cache);
            if (speech.synthesizeToFile(text, null, clip, utterance) == TextToSpeech.ERROR) stop();
        } catch (IOException e) {
            stop();
        }
    }

    private boolean stillRouted() {
        AudioDeviceInfo now = headphones.get();
        return target != null && now != null && target.getId() == now.getId();
    }

    private void playClip() {
        if (!stillRouted()) { stop(); return; }
        MediaPlayer p = new MediaPlayer();
        player = p;
        try {
            p.setAudioAttributes(AUDIO);
            p.setDataSource(clip.getPath());
            p.setOnErrorListener((unused, what, extra) -> {
                if (player == p) stop();
                return true;
            });
            p.setOnCompletionListener(unused -> {
                if (player != p) return;
                releaseClip();
                handler.postDelayed(advance, 1000);   // still tappable after the last syllable
            });
            p.addOnRoutingChangedListener(router -> {
                if (player == p && started) verifyPlayerRoute();
            }, handler);
            p.setOnPreparedListener(unused -> {
                if (player != p) return;
                p.setVolume(0, 0);
                if (!stillRouted() || !p.setPreferredDevice(target)) {
                    Log.i(Podcasts.TAG, "speech suppressed: cannot select headphones");
                    stop();
                    return;
                }
                p.start();  // muted until the active player's route is known
                started = true;
                checkRoute();
            });
            p.prepareAsync();
        } catch (IOException | RuntimeException e) {
            Log.w(Podcasts.TAG, "Cannot play headphone prompt", e);
            stop();
        }
    }

    /** Every output a player or track is really going to; empty until Android knows. */
    static List<AudioDeviceInfo> routes(AudioRouting output) {
        if (Build.VERSION.SDK_INT >= 36) return output.getRoutedDevices();
        AudioDeviceInfo route = output.getRoutedDevice();
        return route == null ? Collections.emptyList() : Collections.singletonList(route);
    }

    private void verifyPlayerRoute() {
        if (!stillRouted()) { stop(); return; }
        if (!player.isPlaying()) return;
        List<AudioDeviceInfo> routes = routes(player);
        if (routes.isEmpty() && !audible) return;  // still muted while Android sets up the track
        if (routes.size() != 1 || routes.get(0).getId() != target.getId()) {
            stop();
            return;
        }
        float volume = (float) gain.applyAsDouble(target);
        if (volume != appliedGain) {
            player.setVolume(volume, volume);
            appliedGain = volume;
        }
        if (!audible) {
            audible = true;
            offered = speaking;
            if (offered != null) offeredTitle.accept(offered.getDescription().getTitle().toString());
            Log.i(Podcasts.TAG, "prompt routed to configured headphones");
        }
    }

    private void checkRoute() {
        if (!stillRouted()) { stop(); return; }
        if (started) verifyPlayerRoute();
        handler.removeCallbacks(guard);
        if (utterance != null) handler.postDelayed(guard, 100);
    }

    private void releaseClip() {
        if (player != null) {
            player.release();
            player = null;
        }
        started = audible = false;
        appliedGain = 0;
        if (clip != null) {
            clip.delete();
            clip = null;
        }
    }

    private void clearOffer() {
        if (offered != null) offeredTitle.accept(null);
        offered = null;
    }

    void stop() {
        handler.removeCallbacks(advance);
        handler.removeCallbacks(guard);
        if (utterance != null) speech.stop();
        utterance = null;
        releaseClip();
        clearOffer();
        speaking = null;
        message = null;
        next = 0;
        choices = Collections.emptyList();
        target = null;
        captioning = false;
    }

    void close() {
        closed = true;
        stop();
        speech.shutdown();
    }
}
