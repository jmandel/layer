package com.jmandel.nightstand;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Window;
import android.util.Log;
import android.media.browse.MediaBrowser.MediaItem;

import com.google.mlkit.vision.digitalink.recognition.Ink;

import java.io.File;
import java.util.concurrent.CompletableFuture;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Nightstand screensaver for sleepless nights.
 *
 * While it's showing, turning on the chosen headphones starts the newest
 * unfinished episode of the chosen podcast (with enough left) through them at
 * a very low volume. Tap to pause or resume, double-tap to skip ahead,
 * triple-tap to go back, or hold then slide right/left for live volume control.
 * A new episode only ever starts in the headphones, and headphone
 * playback pauses as soon as they stop being the output. Something already
 * playing on the speaker keeps going and the gestures control it too.
 * Options live in Settings / SettingsActivity.
 */
final class NightSession implements ClockGestures.Actions {
    private final Context context;
    private final Runnable exit;

    static final String TAG = Podcasts.TAG;
    static final float PX_PER_STEP = 60f;
    static final long TAP_WINDOW_MS = 350;
    static final long SPEAKER_UNDO_MS = 60_000;

    private final Settings settings;
    private final AudioManager audio;
    private final Podcasts podcasts;
    private MediaController controller;
    private final NightView view;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean devicesSeen;            // first device callback is just the current list
    private final ClockGestures gestures;
    private Handwriting handwriting;
    private SpokenMatches voice;
    private MediaItem selected, heardOnTouch;
    private int matchRequest, playRequest;
    private int playbackGeneration;         // counts playback requests other than spelling's pause
    private CompletableFuture<List<Handwriting.Reading>> query;
    private long lastLetterAt, lastShownAt;
    private boolean writingInProgress, choosingOnTouch;
    private final Runnable matchLetters = this::matchLetters;
    private final Runnable autoStart = this::startListening;
    private boolean onHeadphones;           // playback belongs in the headphones; pause if they go
    private MediaController pausedController;
    private String pausedEpisode;
    private long pausedOnSpeakerAt;         // when we paused speaker playback (0 = we didn't)
    private final SpellingPause spellingPause = new SpellingPause(new SpellingPause.Player() {
        @Override public Object controller() { return controller; }
        @Override public String episode() { return controller == null ? null : episodeKey(); }
        @Override public int generation() { return playbackGeneration; }
        @Override public boolean playing() { return canPause(); }
        @Override public boolean paused() {
            PlaybackState s = controller == null ? null : controller.getPlaybackState();
            return s != null && s.getState() == PlaybackState.STATE_PAUSED;
        }
        @Override public boolean mayResume() { return headphonesAreOutput() || speakerUndoAllowed(); }
        @Override public void play() { resume(headphonesAreOutput()); }
    });

    private final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            boolean initial = !devicesSeen;
            devicesSeen = true;
            if (initial) return;
            for (AudioDeviceInfo d : added) {
                if (isHeadphones(d)) {
                    Log.i(TAG, "headphones connected: " + d.getProductName());
                    if (isPlaying()) {
                        // Already playing (e.g. on the speaker): carry on, now in the headphones.
                        onHeadphones = true;
                        if (selected == null || currentIsPodcast()) return;
                    }
                    if (!settings.autoStart()) return;
                    // Let the route settle before starting.
                    handler.removeCallbacks(autoStart);
                    handler.postDelayed(autoStart, 1500);
                    return;
                }
            }
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            for (AudioDeviceInfo d : removed) {
                if (isHeadphones(d)) {
                    Log.i(TAG, "headphones disconnected");
                    cancelRequests();
                    pause();
                }
            }
        }
    };

    // Belt and braces: while playing, re-check the route every couple of seconds.
    private final Runnable guard = new Runnable() {
        @Override
        public void run() {
            if (isPlaying() && onHeadphones && !headphonesAreOutput()) {
                Log.w(TAG, "headphones playback lost its route; pausing");
                pause();
            }
            if (isPlaying()) trackProgress();
            handler.postDelayed(this, 2000);
        }
    };

    NightSession(Context context, NightView view, Window window, Runnable exit) {
        this.exit = exit;
        this.context = context;
        this.view = view;
        settings = new Settings(context);
        audio = context.getSystemService(AudioManager.class);
        window.setVolumeControlStream(AudioManager.STREAM_MUSIC);
        podcasts = new Podcasts(context);
        gestures = new ClockGestures(handler, android.view.ViewConfiguration.get(context).getScaledTouchSlop(),
                context.getResources().getDisplayMetrics().density, this);
        view.setOnTouchListener((v, event) -> handwriting != null && gestures.touch(event, v.getWidth()));
        view.apply(settings);
        NightDream.holdBacklight(window, settings);
    }

    void start() {
        devicesSeen = false;
        onHeadphones = false;
        pausedOnSpeakerAt = 0;
        pausedController = null;
        selected = null;
        handwriting = new Handwriting(context);
        voice = new SpokenMatches(context, handler, this::headphoneRoute, this::speechGain, title -> {
            lastShownAt = SystemClock.uptimeMillis();
            view.setOfferedTitle(title);
        });
        context.registerReceiver(noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                Context.RECEIVER_EXPORTED);
        audio.registerAudioDeviceCallback(deviceCallback, handler);
        podcasts.connect().thenAccept(this::attachController);
        handler.post(guard);
        refresh();
    }

    private final MediaController.Callback playbackChanges = new MediaController.Callback() {
        @Override public void onPlaybackStateChanged(PlaybackState state) { spellingPause.changed(); trackProgress(); refresh(); }
        @Override public void onMetadataChanged(MediaMetadata metadata) { trackProgress(); refresh(); }
    };

    private void attachController(MediaController c) {
        if (controller == c) return;
        if (controller != null) controller.unregisterCallback(playbackChanges);
        controller = c;
        onHeadphones = isPlaying() && headphonesAreOutput();
        controller.registerCallback(playbackChanges, handler);
        refresh();
    }

    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent intent) { cancelRequests(); }
    };

    private void cancelRequests() {
        newPlayRequest();
        pausedOnSpeakerAt = 0;
        clearWriting();
        heardOnTouch = null;
        gestures.reset();
        handler.removeCallbacks(autoStart);
        if (voice != null) voice.stop();
    }

    void close() {
        cancelRequests();
        handwriting.close();
        handwriting = null;
        voice.close();
        voice = null;
        handler.removeCallbacksAndMessages(null);
        context.unregisterReceiver(noisy);
        audio.unregisterAudioDeviceCallback(deviceCallback);
        if (controller != null) controller.unregisterCallback(playbackChanges);
        podcasts.disconnect();
        controller = null;
        view.setOnTouchListener(null);
    }

    // --- Audio routing ---------------------------------------------------

    private static boolean isBluetooth(AudioDeviceInfo d) {
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
            case AudioDeviceInfo.TYPE_BLE_SPEAKER:
            case AudioDeviceInfo.TYPE_BLE_BROADCAST:
                return true;
            default:
                return false;
        }
    }

    private boolean isHeadphones(AudioDeviceInfo d) {
        return isBluetooth(d) && String.valueOf(d.getProductName()).contains(settings.headphones());
    }

    /** True only when the chosen headphones are connected for media and no other Bluetooth output is. */
    private AudioDeviceInfo headphoneRoute() {
        for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (isBluetooth(d) && !isHeadphones(d)) return null;
        }
        List<AudioDeviceInfo> route = audio.getAudioDevicesForAttributes(SpokenMatches.AUDIO);
        if (route.size() != 1) return null;
        AudioDeviceInfo device = route.get(0);
        if (fakeHeadphones()) return device;
        return isHeadphones(device) ? device : null;
    }

    /**
     * DEBUG-ONLY test hook for emulators, which have no Bluetooth headphones:
     * in a debuggable build with files/fake-headphones present
     * (adb shell run-as com.jmandel.nightstand touch files/fake-headphones),
     * the single media output counts as the chosen headphones.
     */
    private boolean fakeHeadphones() {
        return (context.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0
                && new File(context.getFilesDir(), "fake-headphones").exists();
    }

    private boolean headphonesAreOutput() { return headphoneRoute() != null; }

    private boolean speakerIsOutput() {
        List<AudioDeviceInfo> route = audio.getAudioDevicesForAttributes(SpokenMatches.AUDIO);
        if (route.size() != 1) return false;
        int type = route.get(0).getType();
        return type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE;
    }

    // --- Playback --------------------------------------------------------

    private boolean isPlaying() {
        PlaybackState s = controller == null ? null : controller.getPlaybackState();
        return s != null && s.getState() == PlaybackState.STATE_PLAYING;
    }

    private boolean currentIsPodcast() {
        MediaMetadata m = controller == null ? null : controller.getMetadata();
        if (m == null) return false;
        String podcast = selected == null ? settings.podcast() : selected.getDescription().getTitle().toString();
        return podcast.equals(m.getString(MediaMetadata.METADATA_KEY_ALBUM))
                || podcast.equals(m.getString(MediaMetadata.METADATA_KEY_ARTIST))
                || String.valueOf(m.getDescription().getSubtitle()).contains(podcast);
    }

    /**
     * Pauses whatever's playing. Resuming or starting needs the headphones,
     * except that something we paused on the speaker may resume there within a
     * minute, as a quick undo. After that a stray tap must not fill the room.
     */
    private void togglePlay(boolean allowNewEpisode) {
        // A tap can arrive while the screensaver is still binding to an already-playing AntennaPod.
        handler.removeCallbacks(autoStart);
        int request = newPlayRequest();
        podcasts.connect().thenAccept(c -> {
            if (request != playRequest) return;
            attachController(c);
            if (pauseForUser()) return;
            boolean sameEpisode = c == pausedController && Objects.equals(pausedEpisode, episodeKey());
            boolean headphones = headphonesAreOutput();
            if (headphones && (sameEpisode || (allowNewEpisode && currentIsPodcast()))) {
                resume(true);
            } else if (headphones && allowNewEpisode) {
                startListening();
            } else if (sameEpisode && speakerUndoAllowed()) {
                resume(false);
            } else {
                refuse();
            }
        });
    }

    /** For anything asked of playback except the pause a spelling stroke makes. */
    private int newPlayRequest() {
        playbackGeneration++;
        return ++playRequest;
    }

    private boolean speakerUndoAllowed() {
        return pausedOnSpeakerAt != 0
                && SystemClock.elapsedRealtime() - pausedOnSpeakerAt <= SPEAKER_UNDO_MS && speakerIsOutput();
    }

    private void resume(boolean headphones) {
        if (headphones) clampVolume();
        pausedController = null;
        pausedOnSpeakerAt = 0;
        onHeadphones = headphones;
        controller.getTransportControls().play();
    }

    private String episodeKey() {
        MediaMetadata m = controller.getMetadata();
        if (m == null) return null;
        var description = m.getDescription();
        if (description.getMediaId() != null) return description.getMediaId();
        return description.getTitle() == null ? null : description.getTitle() + "\n" + description.getSubtitle();
    }

    private boolean canPause() {
        PlaybackState state = controller == null ? null : controller.getPlaybackState();
        return state != null && (state.getState() == PlaybackState.STATE_PLAYING
                || state.getState() == PlaybackState.STATE_BUFFERING
                || state.getState() == PlaybackState.STATE_CONNECTING);
    }

    private void pause() {
        if (canPause()) controller.getTransportControls().pause();
    }

    private boolean pauseForUser() {
        if (!canPause()) return false;
        pausedController = controller;
        pausedEpisode = episodeKey();
        pausedOnSpeakerAt = speakerIsOutput() ? SystemClock.elapsedRealtime() : 0;
        controller.getTransportControls().pause();
        return true;
    }

    private void skip(long deltaMs) {
        PlaybackState s = controller == null ? null : controller.getPlaybackState();
        if (s == null || s.getState() != PlaybackState.STATE_PLAYING) return;
        controller.getTransportControls().seekTo(Math.max(0, position(s) + deltaMs));
    }

    // --- Touch -----------------------------------------------------------
    @Override public boolean touched() {
        if (query != null && query.isDone() && !voice.active()
                && SystemClock.uptimeMillis() - lastShownAt > NightView.READING_SHOWN_MS) clearWriting();
        choosingOnTouch = voice.active() || query != null;
        heardOnTouch = voice.offered();
        return choosingOnTouch;
    }

    @Override public void taps(int count) {
        boolean dismissPrompt = voice.active();
        voice.stop();
        clearWriting();
        if (heardOnTouch != null) choose(heardOnTouch);
        else if (count == 1 && !dismissPrompt) togglePlay(!choosingOnTouch);
        else if (count > 1 && !choosingOnTouch) {
            skip(skipDeltaMs(count, settings.skipSeconds(), settings.skipBackSeconds()));
        }
        heardOnTouch = null;
    }

    /** Seek delta in milliseconds for multi-tap counts: 2 skips forward, 3+ skips back. */
    static long skipDeltaMs(int tapCount, int forwardSeconds, int backSeconds) {
        if (tapCount == 2) return forwardSeconds * 1000L;
        if (tapCount >= 3) return -backSeconds * 1000L;
        return 0L;
    }

    @Override public void cancelTouch() {
        heardOnTouch = null;
        if (writingInProgress && query != null && query.isDone()) scheduleMatches();
        writingInProgress = false;
    }

    private void clearWriting() {
        matchRequest++;
        handler.removeCallbacks(matchLetters);
        query = null;
        view.showReading(null);
        view.showTitle(null);
        writingInProgress = false;
    }

    @Override public void exit() { exit.run(); }

    @Override public boolean spellingActive() {
        return query != null || voice.active() || writingInProgress || spellingPause.active();
    }

    @Override public void cancelHint(boolean shown) { view.showCancelHint(shown); }

    /** The clock and the audio coming back say it all: no vibration, no message. */
    @Override public void cancelSpelling() {
        gestures.reset();
        voice.stop();
        clearWriting();
        heardOnTouch = null;
        choosingOnTouch = false;
        // A player that's still connecting must not be paused by the stroke any more.
        playRequest++;
        if (spellingPause.undo()) handler.removeCallbacks(autoStart);
    }

    @Override public void writingStarted() {
        writingInProgress = true;
        matchRequest++;
        handler.removeCallbacks(matchLetters);
        voice.stop();
        view.showTitle(null);
        handler.removeCallbacks(autoStart);
        int request = ++playRequest;
        podcasts.connect().thenAccept(c -> {
            if (request != playRequest) return;
            attachController(c);
            // A later stroke finds it paused already, and the first one's pause still counts.
            if (pauseForUser()) spellingPause.made();
        });
    }

    @Override public void handwriting(Ink ink) {
        var part = new CompletableFuture<List<Handwriting.Reading>>();
        // Compose in touch order even when a recognition finishes after a later edit.
        updateQuery(query == null ? part : query.thenCombine(part, PodcastMatch::append), true);
        handwriting.read(ink, true, part::complete);
    }

    @Override public void backspace() {
        heardOnTouch = null;
        writingInProgress = false;
        if (query != null) updateQuery(query.thenApply(PodcastMatch::backspace), false);
        else view.showReading(null);
    }

    private void updateQuery(CompletableFuture<List<Handwriting.Reading>> next, boolean writing) {
        writingInProgress = false;
        lastLetterAt = SystemClock.uptimeMillis();
        query = next;
        next.thenAccept(sequences -> {
            if (query != next) return;
            if (sequences.isEmpty()) {
                clearWriting();
                if (writing) {
                    view.showReading("Couldn’t read that");
                    voice.message("Could not read that letter.");
                }
                return;
            }
            lastShownAt = SystemClock.uptimeMillis();
            view.showReading(sequences.get(0).text,
                    Handwriting.hasCloseAlternative(sequences) ? sequences.get(1).text : null);
            if (!writingInProgress) scheduleMatches();
        });
    }

    private void scheduleMatches() {
        handler.removeCallbacks(matchLetters);
        handler.postAtTime(matchLetters, lastLetterAt + 650);
    }

    private void matchLetters() {
        int request = ++matchRequest;
        List<Handwriting.Reading> readings = query.getNow(List.of());
        podcasts.connect().thenCompose(c -> podcasts.children("subscriptions"))
                .thenApplyAsync(feeds -> PodcastMatch.find(readings, feeds))
                .whenComplete((matches, error) -> handler.post(() -> {
                    if (request != matchRequest) return;
                    if (error != null) {
                        voice.message(podcasts.playerName() + " is unavailable.");
                    } else if (matches.isEmpty()) {
                        voice.message("No match. Try again.");
                    } else {
                        Log.i(TAG, "handwriting matched " + matches.size() + " subscriptions");
                        if (!headphonesAreOutput()) {
                            lastShownAt = SystemClock.uptimeMillis();
                            view.showTitle(matches.get(0).getDescription().getTitle().toString());
                        }
                        voice.offer(matches);
                    }
                }));
    }

    private void choose(MediaItem feed) {
        trackProgress();
        selected = feed;
        view.showTitle(feed.getDescription().getTitle().toString());
        Log.i(TAG, "selected for this session: " + feed.getDescription().getTitle());
        pausedController = null;
        pausedOnSpeakerAt = 0;
        newPlayRequest();
        handler.removeCallbacks(autoStart);
        if (headphonesAreOutput()) startListening();
    }

    /** Plays the newest eligible episode from the session selection or the configured default. */
    private void startListening() {
        if (!headphonesAreOutput()) { refuse(); return; }
        int request = newPlayRequest();
        podcasts.connect().thenAccept(c -> {
            if (request != playRequest) return;
            attachController(c);
            if (selected != null) {
                loadEpisodes(selected, request);
                return;
            }
            podcasts.children("subscriptions").thenAccept(feeds -> {
                if (request != playRequest) return;
                for (MediaItem f : feeds) {
                    if (settings.podcast().equals(String.valueOf(f.getDescription().getTitle()))) {
                        loadEpisodes(f, request);
                        return;
                    }
                }
                Log.w(TAG, "no subscription named " + settings.podcast());
            });
        });
    }

    /** Pages through the feed's episodes, newest first, until one is worth playing. */
    private void loadEpisodes(MediaItem feed, int request) {
        loadEpisodes(feed.getMediaId(), 0, request);
    }

    private void loadEpisodes(String id, int page, int request) {
        podcasts.children(id, page).thenAccept(episodes -> {
            if (request != playRequest) return;
            for (MediaItem it : episodes) {
                if (it.isPlayable() && worthPlaying(it.getMediaId(), Podcasts.episode(it))) {
                    play(it);
                    return;
                }
            }
            if (episodes.size() >= Podcasts.PAGE_SIZE) {
                Log.i(TAG, "nothing worth playing on page " + page + " of " + id + "; trying the next");
                loadEpisodes(id, page + 1, request);
                return;
            }
            Log.w(TAG, "no unfinished episode with enough left");
            if (selected != null) voice.message("No unfinished episode with enough time left.");
        }).exceptionally(error -> {
            if (request == playRequest && selected != null) voice.message("Could not load episodes.");
            return null;
        });
    }

    /** Unfinished, with at least the configured minutes to go from the furthest known position. */
    private boolean worthPlaying(String id, Podcasts.Episode e) {
        boolean useLegacyHistory = !podcasts.isPods();
        boolean historyFinished = false;
        long historyDur = 0;
        long historyPos = 0;
        if (useLegacyHistory) {
            SharedPreferences h = history();
            historyFinished = h.getStringSet("finished", new HashSet<>()).contains(id);
            historyDur = h.getLong("dur:" + id, 0);
            historyPos = h.getLong("pos:" + id, 0);
        }
        return worthPlayingEpisode(e, useLegacyHistory, historyFinished, historyDur, historyPos,
                settings.minMinutesLeft());
    }

    static boolean worthPlayingEpisode(
            Podcasts.Episode e,
            boolean useLegacyHistory,
            boolean historyFinished,
            long historyDur,
            long historyPos,
            int minMinutesLeft) {
        if (useLegacyHistory && historyFinished) return false;
        if (e != null && e.played) return false;
        long duration = useLegacyHistory
                ? Math.max(e == null ? 0 : e.duration, historyDur)
                : (e == null ? 0 : e.duration);
        long position = useLegacyHistory
                ? Math.max(e == null ? 0 : e.position, historyPos)
                : (e == null ? 0 : e.position);
        return duration <= 0 || duration - position >= minMinutesLeft * 60_000L;
    }

    private void play(MediaItem it) {
        if (!headphonesAreOutput()) { refuse(); return; }  // route may have changed while browsing
        Log.i(TAG, "playing " + it.getMediaId() + " " + it.getDescription().getTitle());
        onHeadphones = true;
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.min(settings.startVolume(), maxVolume()), 0);
        controller.getTransportControls().playFromMediaId(it.getMediaId(), null);
    }

    /**
     * Records the current podcast episode's position, and marks it finished
     * once it gets within 90 s of the end. Runs on every playback change and
     * from the 2 s guard, because AntennaPod sends nothing useful when an
     * episode simply runs out: the session just stops or goes away.
     * Bypassed when bound to Pods, which tracks programme-time progress and
     * marks finished episodes authoritatively itself.
     */
    private void trackProgress() {
        if (podcasts.isPods()) return;
        MediaMetadata m = controller == null ? null : controller.getMetadata();
        PlaybackState s = controller == null ? null : controller.getPlaybackState();
        String id = m == null ? null : m.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        if (id == null || s == null || !currentIsPodcast()) return;
        long pos = position(s);
        long dur = m.getLong(MediaMetadata.METADATA_KEY_DURATION);
        if (dur <= 0) dur = history().getLong("dur:" + id, 0);
        if (pos <= 0 && s.getState() != PlaybackState.STATE_PLAYING) return;  // reset after the end
        SharedPreferences.Editor e = history().edit().putLong("pos:" + id, pos).putLong("dur:" + id, dur);
        Set<String> finished = history().getStringSet("finished", new HashSet<>());
        if (dur > 0 && pos >= dur - 90_000 && !finished.contains(id)) {
            finished = new HashSet<>(finished);
            finished.add(id);
            e.putStringSet("finished", finished);
            Log.i(TAG, "finished " + id);
        }
        e.apply();
    }

    /** The current position, extrapolated from the last update while playing. */
    private static long position(PlaybackState s) {
        if (s.getState() != PlaybackState.STATE_PLAYING) return s.getPosition();
        long elapsed = SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime();
        return s.getPosition() + (long) (elapsed * s.getPlaybackSpeed());
    }

    private SharedPreferences history() {
        return context.getSharedPreferences("history", Context.MODE_PRIVATE);
    }

    // --- Volume ----------------------------------------------------------

    private int maxVolume() {
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        return Math.max(1, Math.round(max * settings.maxVolumePct() / 100f));
    }

    private double speechGain(AudioDeviceInfo device) {
        int stream = AudioManager.STREAM_MUSIC;
        int step = audio.getStreamVolume(stream);
        if (step == 0) return 0;
        int cap = maxVolume();
        // The media stream applies its own volume. Only attenuate above the ceiling.
        if (step <= cap) return 1;
        float delta = audio.getStreamVolumeDb(stream, cap, device.getType())
                - audio.getStreamVolumeDb(stream, step, device.getType());
        return Float.isFinite(delta) ? Math.min(1, Math.pow(10, delta / 20)) : 0;
    }

    private void clampVolume() {
        int v = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        if (v > maxVolume()) audio.setStreamVolume(AudioManager.STREAM_MUSIC, maxVolume(), 0);
        if (v == 0) audio.setStreamVolume(AudioManager.STREAM_MUSIC, 1, 0);
    }

    /** Down always works; up never passes the cap (and does nothing if already above it). */
    @Override public void volume(int steps) {
        int v = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        int cap = maxVolume();
        int next = steps > 0 ? Math.min(v + steps, Math.max(v, cap))
                : Math.max(v + steps, Math.min(v, 1));
        Log.i(TAG, "volume " + v + " -> " + next);
        if (next != v) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0);
        }
        view.showVolume(next, cap);
    }

    // --- Feedback --------------------------------------------------------

    private void refresh() {
        String line = null;
        MediaMetadata m = controller == null ? null : controller.getMetadata();
        if (m != null && m.getDescription().getTitle() != null) {
            String show = m.getString(MediaMetadata.METADATA_KEY_ALBUM);
            if (show == null || show.isBlank()) show = m.getString(MediaMetadata.METADATA_KEY_ARTIST);
            String episode = m.getDescription().getTitle().toString();
            line = (show == null || show.isBlank() || show.equals(episode) ? "" : show + "\n")
                    + (isPlaying() ? "" : "paused · ") + episode;
        }
        view.setStatus(line);
    }

    /** Refused, e.g. the headphones aren't connected. No vibration, ever: it should stay silent. */
    private void refuse() {
        Log.i(TAG, "refused");
    }
}
