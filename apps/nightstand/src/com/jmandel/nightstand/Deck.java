package com.jmandel.nightstand;

import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.SystemClock;

import java.util.Objects;
import java.util.function.LongSupplier;

/** What Nightstand asks of a podcast player: the real one, or a pretend one that can't make a sound. */
interface Deck {
    /** Whether there's an episode in it. */
    boolean loaded();
    boolean playing();
    /** Playing, or about to. */
    boolean active();
    boolean paused();
    String episode();
    /** A media ID that {@link #play(String, String, String, long)} can resume directly, or null. */
    String playableId();
    String title();
    /** The show's name as the player gives it, or null. */
    String show();
    boolean isFrom(String show);
    long position();
    long duration();
    void play();
    void pause();
    void seekTo(long ms);
    void fastForward();
    void rewind();
    void play(String id, String show, String title, long position);

    /** The connected player, through its media session. */
    final class Real implements Deck {
        final MediaController controller;

        Real(MediaController controller) { this.controller = controller; }

        private int state() {
            PlaybackState s = controller.getPlaybackState();
            return s == null ? PlaybackState.STATE_NONE : s.getState();
        }

        private String metadata(String key) {
            MediaMetadata m = controller.getMetadata();
            return m == null ? null : m.getString(key);
        }

        @Override public boolean loaded() { return controller.getMetadata() != null; }
        @Override public boolean playing() { return state() == PlaybackState.STATE_PLAYING; }
        @Override public boolean active() {
            int s = state();
            return s == PlaybackState.STATE_PLAYING || s == PlaybackState.STATE_BUFFERING
                    || s == PlaybackState.STATE_CONNECTING;
        }
        @Override public boolean paused() { return state() == PlaybackState.STATE_PAUSED; }

        @Override public String episode() {
            MediaMetadata m = controller.getMetadata();
            if (m == null) return null;
            var description = m.getDescription();
            if (description.getMediaId() != null) return description.getMediaId();
            return description.getTitle() == null ? null : description.getTitle() + "\n" + description.getSubtitle();
        }

        @Override public String playableId() {
            MediaMetadata m = controller.getMetadata();
            return m == null ? null : m.getDescription().getMediaId();
        }

        @Override public String title() {
            MediaMetadata m = controller.getMetadata();
            CharSequence title = m == null ? null : m.getDescription().getTitle();
            return title == null ? null : title.toString();
        }

        @Override public String show() {
            String show = metadata(MediaMetadata.METADATA_KEY_ALBUM);
            if (show == null || show.isBlank()) show = metadata(MediaMetadata.METADATA_KEY_ARTIST);
            return show == null || show.isBlank() ? null : show;
        }

        @Override public boolean isFrom(String show) {
            MediaMetadata m = controller.getMetadata();
            return m != null && (show.equals(m.getString(MediaMetadata.METADATA_KEY_ALBUM))
                    || show.equals(m.getString(MediaMetadata.METADATA_KEY_ARTIST))
                    || String.valueOf(m.getDescription().getSubtitle()).contains(show));
        }

        /** Extrapolated from the last update while playing, guarded against unknown/stale timestamps. */
        @Override public long position() {
            return extrapolatedPosition(controller.getPlaybackState(), SystemClock.elapsedRealtime());
        }

        static long extrapolatedPosition(PlaybackState s, long nowElapsedMs) {
            if (s == null) return 0;
            long base = s.getPosition();
            if (base < 0) return 0;
            if (s.getState() != PlaybackState.STATE_PLAYING) return base;
            long updated = s.getLastPositionUpdateTime();
            float speed = s.getPlaybackSpeed();
            if (updated <= 0 || !Float.isFinite(speed) || speed <= 0f) return base;
            long elapsed = Math.max(0L, nowElapsedMs - updated);
            return base + (long) (elapsed * speed);
        }

        @Override public long duration() {
            MediaMetadata m = controller.getMetadata();
            return m == null ? 0L : Math.max(0L, m.getLong(MediaMetadata.METADATA_KEY_DURATION));
        }

        @Override public void play() { controller.getTransportControls().play(); }
        @Override public void pause() { controller.getTransportControls().pause(); }
        @Override public void seekTo(long ms) { controller.getTransportControls().seekTo(ms); }
        @Override public void fastForward() { controller.getTransportControls().fastForward(); }
        @Override public void rewind() { controller.getTransportControls().rewind(); }
        @Override public void play(String id, String show, String title, long position) {
            controller.getTransportControls().playFromMediaId(id, null);
        }
    }

    /** For simulation: remembers what it was told and has no way to reach a player or a speaker. */
    final class Simulated implements Deck {
        private final LongSupplier clock;
        private final Runnable changed;
        private String episode, show, title;
        private boolean playing;
        private long position, since;

        Simulated(LongSupplier clock, Runnable changed) {
            this.clock = clock;
            this.changed = changed;
        }

        void load(String id, String show, String title, long position, boolean playing) {
            episode = id;
            this.show = show;
            this.title = title;
            this.position = position;
            this.playing = playing;
            since = clock.getAsLong();
            changed.run();
        }

        private void set(boolean play) {
            load(episode, show, title, position(), play && loaded());
        }

        @Override public boolean loaded() { return episode != null; }
        @Override public boolean playing() { return playing; }
        @Override public boolean active() { return playing; }
        @Override public boolean paused() { return loaded() && !playing; }
        @Override public String episode() { return episode; }
        @Override public String playableId() { return episode; }
        @Override public String title() { return title; }
        @Override public String show() { return show; }
        @Override public boolean isFrom(String name) { return Objects.equals(show, name); }
        @Override public long position() { return playing ? position + clock.getAsLong() - since : position; }
        @Override public long duration() { return 0L; }
        @Override public void play() { set(true); }
        @Override public void pause() { set(false); }
        @Override public void seekTo(long ms) { load(episode, show, title, ms, playing); }
        @Override public void fastForward() { seekTo(position() + 30_000L); }
        @Override public void rewind() { seekTo(Math.max(0L, position() - 10_000L)); }
        @Override public void play(String id, String show, String title, long position) {
            load(id, show, title, position, true);
        }
    }
}
