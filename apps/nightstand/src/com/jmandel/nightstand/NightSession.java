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
import android.view.MotionEvent;
import android.view.Window;
import android.util.Log;
import android.media.browse.MediaBrowser.MediaItem;

import com.google.mlkit.vision.digitalink.recognition.Ink;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Nightstand screensaver for sleepless nights.
 *
 * While it's showing, turning on the chosen headphones starts the newest
 * unfinished episode of the auto-start show (with enough left) through them at
 * a very low volume. It's always in one of three places. On the bare clock, taps
 * pause and skip, and dragging up or down sets the volume ({@link CompassGestures}).
 * Holding still opens the Shelf ({@link ShelfState}), where flicks step through
 * things to play. One flick to its left is Spell, for writing a title
 * ({@link ClockGestures}). Only there does a stroke mean a letter.
 *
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
    private static final long SHELF_IDLE_MS = 8_000, SPELL_IDLE_MS = 30_000;
    private static final long SAVE_SHOWS_MS = 30_000;

    private enum Mode { CLOCK, SHELF, SPELL }

    private final Settings settings;
    private final AudioManager audio;
    private final Podcasts podcasts;
    private Deck.Real real;                 // null until the player connects
    private final NightView view;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean devicesSeen;            // first device callback is just the current list

    private Mode mode = Mode.CLOCK;
    private ShelfState shelf;               // while mode is SHELF
    private boolean spellTouch;             // this touch began while spelling
    private final CompassGestures compass;
    private final ClockGestures gestures;
    private final Runnable idle = this::idle;

    private Handwriting handwriting;
    private SpokenMatches voice;
    private Earcons earcons;
    private final Map<String, MediaItem> feeds = new LinkedHashMap<>();   // subscriptions by title
    private MediaItem selected, heardOnTouch;
    private boolean selectedWaits;          // chosen without headphones; starts when they connect
    private String selectedAfter;           // and then with the episode after this one, if set
    private InterruptedEpisode pendingResume; // exact episode waiting for headphones
    private int matchRequest, playRequest;
    private int playbackGeneration;         // counts playback requests other than the pause for choosing
    private CompletableFuture<List<Handwriting.Reading>> query;
    private long lastLetterAt, lastShownAt;
    private boolean writingInProgress, choosingOnTouch;
    private final Runnable matchLetters = this::matchLetters;
    private final Runnable autoStart = this::startOnConnect;
    private boolean onHeadphones;           // playback belongs in the headphones; pause if they go
    private boolean volumeChosen;           // set by hand since the headphones connected
    private boolean volumeAtLimit;
    private Deck pausedDeck;
    private String pausedEpisode;
    private long pausedOnSpeakerAt;         // when we paused speaker playback (0 = we didn't)

    private boolean simulation;             // only PreviewActivity turns this on
    private int simulatedVolume;
    private final Deck.Simulated simulated = new Deck.Simulated(SystemClock::elapsedRealtime, this::playerChanged);
    private ShowHistory realShows = new ShowHistory(), simulatedShows = new ShowHistory();
    private InterruptedEpisode realInterrupted, simulatedInterrupted;
    private boolean showsUnsaved;
    private long showsSavedAt;

    /** The pause made by opening the Shelf or by spelling. */
    private final SpellingPause spellingPause = new SpellingPause(new SpellingPause.Player() {
        @Override public Object controller() { return deck(); }
        @Override public String episode() { return deck() == null ? null : deck().episode(); }
        @Override public int generation() { return playbackGeneration; }
        @Override public boolean playing() { return deck() != null && deck().active(); }
        @Override public boolean paused() { return deck() != null && deck().paused(); }
        @Override public boolean mayResume() { return canListen() || speakerUndoAllowed(); }
        @Override public void play() { resume(canListen()); }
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
                    if (real != null && real.playing()) {
                        // Already playing (e.g. on the speaker): carry on, now in the headphones.
                        onHeadphones = true;
                        if (!selectedWaits || matchesWanted(real)) return;
                    }
                    headphonesConnected();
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
                    pauseReal();
                }
            }
        }
    };

    // Belt and braces: while playing, re-check the route every couple of seconds.
    private final Runnable guard = new Runnable() {
        @Override
        public void run() {
            if (real != null && real.playing()) {
                if (onHeadphones && !headphonesAreOutput()) {
                    Log.w(TAG, "headphones playback lost its route; pausing");
                    pauseReal();
                }
                trackProgress();
            }
            trackListening();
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
        float density = context.getResources().getDisplayMetrics().density;
        gestures = new ClockGestures(handler, android.view.ViewConfiguration.get(context).getScaledTouchSlop(),
                density, this);
        compass = new CompassGestures(density, new CompassGestures.Timer() {
            @Override public void start(Runnable what, long delayMs) { handler.postDelayed(what, delayMs); }
            @Override public void stop(Runnable what) { handler.removeCallbacks(what); }
        }, compassActions);
        view.setOnTouchListener((v, event) -> handwriting != null && touch(event, v.getWidth()));
        view.apply(settings);
        NightDream.holdBacklight(window, settings);
    }

    void start() {
        devicesSeen = false;
        onHeadphones = false;
        pausedOnSpeakerAt = 0;
        pausedDeck = null;
        selected = null;
        pendingResume = null;
        simulatedVolume = Math.min(settings.startVolume(), maxVolume());
        String saved = history().getString("shows", "{}");
        realShows = ShowHistory.fromJson(saved);
        simulatedShows = ShowHistory.fromJson(saved);
        realInterrupted = InterruptedEpisode.fromJson(history().getString("interrupted", null));
        simulatedInterrupted = realInterrupted;
        handwriting = new Handwriting(context);
        voice = new SpokenMatches(context, handler, this::headphoneRoute, this::speechGain, title -> {
            lastShownAt = SystemClock.uptimeMillis();
            view.setOfferedTitle(title);
        }, () -> simulation, this::caption);
        earcons = new Earcons(handler, this::headphoneRoute, this::speechGain);
        context.registerReceiver(noisy, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                Context.RECEIVER_EXPORTED);
        audio.registerAudioDeviceCallback(deviceCallback, handler);
        podcasts.connect().thenAccept(this::attachController);
        loadFeeds();
        handler.post(guard);
        refresh();
    }

    private final MediaController.Callback playbackChanges = new MediaController.Callback() {
        @Override public void onPlaybackStateChanged(PlaybackState state) { realChanged(); }
        @Override public void onMetadataChanged(MediaMetadata metadata) { realChanged(); }
        @Override public void onSessionDestroyed() {
            Log.i(TAG, "media session destroyed; clearing cached controller");
            if (real != null) {
                real.controller.unregisterCallback(this);
                real = null;
            }
            podcasts.disconnect();
            playerChanged();
        }
    };

    private void realChanged() {
        trackProgress();
        trackListening();
        if (real != null && real.playing() && realInterrupted != null
                && (realInterrupted.matches(real.playableId()) || realInterrupted.matches(real.episode()))) {
            realInterrupted = null;
            saveInterrupted();
        }
        seedSimulation();
        playerChanged();
    }

    private void playerChanged() {
        spellingPause.changed();
        refresh();
    }

    private void attachController(MediaController c) {
        if (real != null && real.controller == c) return;
        if (real != null) real.controller.unregisterCallback(playbackChanges);
        real = new Deck.Real(c);
        onHeadphones = real.playing() && headphonesAreOutput();
        c.registerCallback(playbackChanges, handler);
        seedSimulation();
        refresh();
    }

    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent intent) { cancelRequests(); }
    };

    private void cancelRequests() {
        newPlayRequest();
        pausedOnSpeakerAt = 0;
        handler.removeCallbacks(autoStart);
        if (voice != null) voice.stop();
        if (earcons != null) earcons.stop();
        toClock();
    }

    void close() {
        cancelRequests();
        trackListening();
        saveShows();
        handwriting.close();
        handwriting = null;
        voice.close();
        voice = null;
        earcons = null;
        handler.removeCallbacksAndMessages(null);
        context.unregisterReceiver(noisy);
        audio.unregisterAudioDeviceCallback(deviceCallback);
        if (real != null) real.controller.unregisterCallback(playbackChanges);
        podcasts.disconnect();
        real = null;
        view.setCaption(null);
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

    // --- Simulation ------------------------------------------------------

    /**
     * Acts as if the headphones were connected whenever they aren't. Then {@link #deck} is the pretend
     * player, so nothing here can start the real one, and speech is captions only. With the real
     * headphones connected it only adds the captions.
     */
    void simulate(boolean on) {
        if (simulation == on) return;
        cancelRequests();
        simulated.pause();
        simulation = on;
        seedSimulation();
        view.setCaption(null);
        caption(headphonesAreOutput() ? "Your headphones are connected" : "Headphones simulated · hold still for the Shelf");
        refresh();
    }

    /** As if the headphones had just been switched off and on again. */
    void simulateConnect() {
        if (!simulation) return;
        if (!simulating()) {
            caption("Your real headphones are connected");
            return;
        }
        cancelRequests();
        simulated.pause();
        headphonesConnected();
    }

    private boolean simulating() { return simulation && !headphonesAreOutput(); }

    /** The pretend player starts with what's in the real one. */
    private void seedSimulation() {
        if (!simulation || simulated.loaded() || real == null || real.episode() == null) return;
        simulated.load(real.episode(), showOf(real), real.title(), real.position(), real.playing());
    }

    /** The strip at the bottom of the simulation: what's said, played or changed. */
    private void caption(String text) {
        if (simulation) view.setCaption("♪ " + text);
    }

    // --- Playback --------------------------------------------------------

    /** The player that gestures control; null while the real one is still connecting. */
    private Deck deck() { return simulating() ? simulated : real; }

    /** Whether something may start: in the headphones, or without a sound in the simulation. */
    private boolean canListen() { return simulation || headphonesAreOutput(); }

    private static String title(MediaItem item) { return String.valueOf(item.getDescription().getTitle()); }

    /** The deck's show under its subscription title where there is one, or null. */
    private String showOf(Deck d) {
        if (d == null || !d.loaded()) return null;
        String show = d.show();
        if (show != null && feeds.containsKey(show)) return show;
        for (String feed : feeds.keySet()) if (d.isFrom(feed)) return feed;
        return show;
    }

    /** The show that "next episode" is about. */
    private String currentShow() {
        String show = showOf(deck());
        if (show != null) return show;
        if (selected != null) return title(selected);
        return settings.podcast().isEmpty() ? shows().last() : settings.podcast();
    }

    /** Whether the deck has an episode of the chosen show, or anything at all if none is chosen. */
    private boolean matchesWanted(Deck d) {
        if (d == null || !d.loaded()) return false;
        if (pendingResume != null) {
            return pendingResume.matches(d.playableId()) || pendingResume.matches(d.episode());
        }
        String wanted = selected == null ? settings.podcast() : title(selected);
        return wanted.isEmpty() || d.isFrom(wanted);
    }

    private void withPlayer(int request, Runnable then) {
        podcasts.connect().thenAccept(c -> {
            if (request != playRequest) return;
            attachController(c);
            then.run();
        });
    }

    private CompletableFuture<Void> loadFeeds() {
        return podcasts.connect().thenCompose(c -> podcasts.children("subscriptions")).thenAccept(items -> {
            feeds.clear();
            for (MediaItem f : items) {
                if (f.isBrowsable() && f.getDescription().getTitle() != null) feeds.putIfAbsent(title(f), f);
            }
        });
    }

    /**
     * Pauses whatever's playing. Resuming or starting needs the headphones,
     * except that something we paused on the speaker may resume there within a
     * minute, as a quick undo. After that a stray tap must not fill the room.
     */
    private void togglePlay() {
        // A tap can arrive while the screensaver is still binding to an already-playing AntennaPod.
        handler.removeCallbacks(autoStart);
        int request = newPlayRequest();
        withPlayer(request, () -> {
            if (pauseForUser()) {
                cue(Earcons.Cue.PAUSE);
                caption("Paused");
                return;
            }
            Deck d = deck();
            boolean sameEpisode = d == pausedDeck && Objects.equals(pausedEpisode, d.episode());
            if (canListen()) {
                if (sameEpisode || matchesWanted(d)) resume(true);
                else startListening();
            } else if (sameEpisode && speakerUndoAllowed()) {
                resume(false);
            } else {
                refuse();
            }
        });
    }

    /** For anything asked of playback except the pause for choosing. */
    private int newPlayRequest() {
        playbackGeneration++;
        return ++playRequest;
    }

    private boolean speakerUndoAllowed() {
        return pausedOnSpeakerAt != 0
                && SystemClock.elapsedRealtime() - pausedOnSpeakerAt <= SPEAKER_UNDO_MS && speakerIsOutput();
    }

    private void resume(boolean headphones) {
        Deck d = deck();
        if (d == null) return;
        if (headphones) clampVolume();
        pausedDeck = null;
        pausedOnSpeakerAt = 0;
        onHeadphones = headphones && d == real;
        d.play();
        caption("Playing" + (d.title() == null ? "" : " " + d.title()));
    }

    private void pauseReal() {
        if (real != null && real.active()) real.pause();
    }

    private boolean pauseForUser() {
        Deck d = deck();
        // Simulation never starts the real player, but a pause may always reach it.
        boolean realToo = d != real && real != null && real.active();
        if (realToo) pauseReal();
        if (d == null || !d.active()) return realToo;
        pausedDeck = d;
        pausedEpisode = d.episode();
        pausedOnSpeakerAt = d == real && speakerIsOutput() ? SystemClock.elapsedRealtime() : 0;
        d.pause();
        return true;
    }

    /** Quiet for the Shelf or for spelling. Undone on the way back to the clock unless something was chosen. */
    private void pauseForChoosing() {
        handler.removeCallbacks(autoStart);
        withPlayer(++playRequest, () -> {
            // A later stroke finds it paused already, and the first pause still counts.
            if (pauseForUser()) spellingPause.made();
        });
    }

    private void skip(long deltaMs) {
        Deck d = deck();
        if (d == null || !d.active()) return;
        if (d == real && podcasts.isPods() && deltaMs == 30_000L) {
            d.fastForward();
        } else if (d == real && podcasts.isPods() && deltaMs == -10_000L) {
            d.rewind();
        } else {
            long pos = d.position();
            long target = Math.max(0L, pos + deltaMs);
            long dur = d.duration();
            if (deltaMs > 0 && dur > 2_000L && pos < dur - 2_000L) {
                target = Math.min(target, dur - 1_000L);
            }
            d.seekTo(target);
        }
        caption((deltaMs > 0 ? "+" : "−") + Math.abs(deltaMs) / 1000 + "s");
    }

    // --- Clock, Shelf and Spell ------------------------------------------

    private boolean touch(MotionEvent event, int width) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            spellTouch = mode == Mode.SPELL;
            handler.removeCallbacks(idle);
        }
        if (spellTouch) gestures.touch(event, width);
        else compassTouch(event, width);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) waitForIdle();
        return true;
    }

    private void compassTouch(MotionEvent e, int width) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                compass.down(e.getX(), e.getY(), e.getEventTime(), width);
                break;
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < e.getHistorySize(); i++) {
                    compass.move(e.getHistoricalX(i), e.getHistoricalY(i), e.getHistoricalEventTime(i));
                }
                compass.move(e.getX(), e.getY(), e.getEventTime());
                break;
            case MotionEvent.ACTION_UP:
                if ((e.getFlags() & MotionEvent.FLAG_CANCELED) != 0) compass.cancel();
                else compass.up(e.getX(), e.getY(), e.getEventTime());
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_CANCEL:
                compass.cancel();
                break;
        }
    }

    private final CompassGestures.Actions compassActions = new CompassGestures.Actions() {
        @Override public void taps(int count) {
            if (mode == Mode.SHELF) {
                pick();
            } else if (count > 1) {
                skip(skipDeltaMs(count, settings.skipSeconds(), settings.skipBackSeconds()));
            } else if (voice.active()) {
                voice.stop();
            } else {
                togglePlay();
            }
        }

        @Override public void volume(int steps) { NightSession.this.volume(steps); }

        @Override public void flick(int direction) {
            if (mode != Mode.SHELF) return;   // sideways means nothing on the clock
            ShelfState.Step step = direction > 0 ? shelf.right() : shelf.left();
            if (step == ShelfState.Step.MOVED) {
                sayShelfItem();
            } else if (step == ShelfState.Step.SPELL) {
                startSpelling();
            } else {
                voice.stop();
                cue(Earcons.Cue.END);
                caption("(low tone) End of the Shelf");
            }
        }

        @Override public void held() {
            if (mode == Mode.SHELF) backToClock();
            else openShelf();
        }

        @Override public void back() { NightSession.this.back(); }
    };

    /** Back, from an edge or from Android, leaves the Shelf or Spell first and Nightstand only from the clock. */
    @Override public void back() {
        if (mode == Mode.CLOCK) exit();
        else backToClock();
    }

    @Override public void exit() { exit.run(); }

    private void openShelf() {
        mode = Mode.SHELF;
        shelf = buildShelf();
        view.setMode("‹ Spell  ·  Shelf  ·  Shows ›");
        cue(Earcons.Cue.OPEN);
        sayShelfItem();
        pauseForChoosing();
        ShelfState opened = shelf;
        loadFeeds().thenRun(() -> {
            // Only where it can't move anything already passed by.
            if (shelf == opened && (opened.item().kind == ShelfState.Kind.HOME || !opened.hasShows())) {
                shelf = buildShelf().at(opened);
            }
        });
    }

    private ShelfState buildShelf() {
        InterruptedEpisode back = activeInterrupted();
        return new ShelfState(currentShow(), back == null ? null : back.label(), settings.podcast(),
                shows().ranked(System.currentTimeMillis()), List.copyOf(feeds.keySet()));
    }

    private void sayShelfItem() {
        String text = shelf.item().spoken();
        voice.message(text);              // cuts off whatever was being said
        view.setOfferedTitle(text);
    }

    private void pick() {
        ShelfState.Item item = shelf.item();
        if (item.kind == ShelfState.Kind.HOME) {
            backToClock();
            return;
        }
        if (item.kind == ShelfState.Kind.RESUME) {
            InterruptedEpisode back = activeInterrupted();
            if (back == null) {
                backToClock();
                return;
            }
            voice.stop();
            toClock();
            resumeInterrupted(back);
            return;
        }
        voice.stop();
        toClock();
        String show = item.show == null ? currentShow() : item.show;
        MediaItem feed = show == null ? null : feeds.get(show);
        Deck d = deck();
        if (feed == null) voice.message(show == null ? "No next episode." : show + " is unavailable.");
        else if (item.kind == ShelfState.Kind.SHOW) choose(feed);
        else start(feed, show.equals(showOf(d)) ? d.episode() : null);
    }

    private void startSpelling() {
        mode = Mode.SPELL;
        shelf = null;
        view.setMode("Spell  ·  hold and lift to leave");
        voice.message("Spell");
        view.setOfferedTitle("Spell");
    }

    /** Leaves the Shelf or Spell with nothing chosen. Resumes only if opening it is what paused playback. */
    private void backToClock() {
        voice.stop();
        toClock();
        // A player that's still connecting must not be paused for choosing any more.
        playRequest++;
        if (spellingPause.undo()) {
            handler.removeCallbacks(autoStart);
        } else {
            cue(Earcons.Cue.CLOSE);
            caption("Clock");
        }
    }

    private void toClock() {
        mode = Mode.CLOCK;
        shelf = null;
        handler.removeCallbacks(idle);
        compass.cancel();
        gestures.reset();
        clearWriting();
        heardOnTouch = null;
        choosingOnTouch = false;
        view.setMode(null);
    }

    private void waitForIdle() {
        handler.removeCallbacks(idle);
        if (mode != Mode.CLOCK) handler.postDelayed(idle, mode == Mode.SHELF ? SHELF_IDLE_MS : SPELL_IDLE_MS);
    }

    private void idle() {
        // Titles still being read out are something to wait for.
        if (mode == Mode.SPELL && voice.active()) waitForIdle();
        else backToClock();
    }

    // --- Spelling --------------------------------------------------------

    @Override public boolean touched() {
        if (query != null && query.isDone() && !voice.active()
                && SystemClock.uptimeMillis() - lastShownAt > NightView.READING_SHOWN_MS) clearWriting();
        choosingOnTouch = voice.active() || query != null;
        heardOnTouch = voice.offered();
        return choosingOnTouch;
    }

    /** Takes the title just heard. Otherwise it stops a prompt about what's written, or leaves. */
    @Override public void taps(int count) {
        MediaItem heard = heardOnTouch;
        boolean dismissPrompt = voice.active() && query != null;
        voice.stop();
        if (heard != null) {
            toClock();
            choose(heard);
        } else if (dismissPrompt) {
            clearWriting();
        } else {
            backToClock();
        }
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

    @Override public boolean spellingActive() { return mode == Mode.SPELL; }

    @Override public void cancelHint(boolean shown) { view.showCancelHint(shown); }

    @Override public void cancelSpelling() { backToClock(); }

    @Override public void writingStarted() {
        writingInProgress = true;
        matchRequest++;
        handler.removeCallbacks(matchLetters);
        voice.stop();
        view.showTitle(null);
        pauseForChoosing();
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
                        if (!canListen()) {
                            lastShownAt = SystemClock.uptimeMillis();
                            view.showTitle(title(matches.get(0)));
                        }
                        voice.offer(matches);
                    }
                }));
    }

    // --- Choosing what to play -------------------------------------------

    /** A show picked from the Shelf or by spelling: picks its newest episode under the played threshold. */
    private void choose(MediaItem feed) {
        String show = title(feed);
        if (!settings.podcast().isEmpty() && settings.podcast().equals(show)) rememberBeforeBedtime(show);
        shows().picked(show, System.currentTimeMillis());
        saveShows();
        start(feed, null);
    }

    private void select(MediaItem feed) {
        trackProgress();
        selected = feed;
        pendingResume = null;
        selectedWaits = false;
        view.showTitle(title(feed));
        Log.i(TAG, "selected for this session: " + title(feed));
        newPlayRequest();
        handler.removeCallbacks(autoStart);
    }

    private void resumeInterrupted(InterruptedEpisode ep) {
        trackProgress();
        selected = ep.show == null ? null : feeds.get(ep.show);
        selectedAfter = null;
        pausedDeck = null;
        pausedOnSpeakerAt = 0;
        handler.removeCallbacks(autoStart);
        view.showTitle(ep.label());
        if (canListen()) {
            pendingResume = null;
            selectedWaits = false;
            int request = newPlayRequest();
            withPlayer(request, () -> playSaved(ep));
        } else {
            pendingResume = ep;
            selectedWaits = true;
            newPlayRequest();
        }
    }

    private void playSaved(InterruptedEpisode ep) {
        if (!canListen()) { refuse(); return; }
        Deck d = deck();
        if (d == null) return;
        Log.i(TAG, "resuming interrupted " + ep.mediaId + " " + ep.label());
        if (volumeChosen) clampVolume();
        else useStartVolume();
        onHeadphones = d == real;
        if (ep.show != null) {
            shows().picked(ep.show, System.currentTimeMillis());
            saveShows();
        }
        d.play(ep.mediaId, ep.show, ep.title, ep.position);
        setInterrupted(null);
        String detail = ep.title == null || ep.title.equals(ep.label()) ? "" : ": " + ep.title;
        caption("Back to " + ep.label() + detail);
    }

    /** Plays the show's newest unfinished episode, or the one after {@code after}, now or once there are headphones. */
    private void start(MediaItem feed, String after) {
        select(feed);
        pausedDeck = null;
        pausedOnSpeakerAt = 0;
        selectedWaits = true;
        selectedAfter = after;
        if (canListen()) startListening();
    }

    private void headphonesConnected() {
        if (!settings.autoStart()) {
            caption("BT connected · auto-play is off");
            return;
        }
        String show = pendingResume != null ? pendingResume.label()
                : selectedWaits ? title(selected)
                : settings.podcast().isEmpty() ? lastShow() : settings.podcast();
        caption("BT connected → " + (show == null ? "nothing played yet" : show));
        // Let the route settle before starting.
        handler.removeCallbacks(autoStart);
        handler.postDelayed(autoStart, 1500);
    }

    /** The auto-start show, unless something else was picked for when the headphones come on. */
    private void startOnConnect() {
        if (!canListen()) { refuse(); return; }
        voice.stop();
        toClock();
        volumeChosen = false;
        if (!selectedWaits) {
            selected = null;
            pendingResume = null;
        }
        startListening();
    }

    private String lastShow() {
        String show = showOf(deck());
        return show != null ? show : shows().last();
    }

    /** Plays the session's selection, the auto-start show, or whatever was playing last. */
    private void startListening() {
        if (!canListen()) { refuse(); return; }
        int request = newPlayRequest();
        withPlayer(request, () -> {
            if (pendingResume != null) {
                InterruptedEpisode ep = pendingResume;
                pendingResume = null;
                selectedWaits = false;
                playSaved(ep);
                return;
            }
            if (selected != null) {
                String after = selectedWaits ? selectedAfter : null;
                selectedWaits = false;
                loadEpisodes(selected, new NextEpisode<>(after), 0, request);
                return;
            }
            Deck d = deck();
            if (settings.podcast().isEmpty() && d != null && d.paused()) {
                useStartVolume();
                resume(true);
                return;
            }
            loadFeeds().thenRun(() -> {
                if (request != playRequest) return;
                String show = settings.podcast().isEmpty() ? lastShow() : settings.podcast();
                MediaItem feed = show == null ? null : feeds.get(show);
                if (feed != null) {
                    if (!settings.podcast().isEmpty()) rememberBeforeBedtime(show);
                    loadEpisodes(feed, new NextEpisode<>(null), 0, request);
                } else {
                    Log.w(TAG, "no subscription named " + show);
                    caption(show == null ? "Nothing played yet" : "No subscription named " + show);
                }
            });
        });
    }

    /** Pages through the feed's episodes, newest first, until one is worth playing. */
    private void loadEpisodes(MediaItem feed, NextEpisode<MediaItem> next, int page, int request) {
        String id = feed.getMediaId();
        podcasts.children(id, page).thenAccept(episodes -> {
            if (request != playRequest) return;
            for (MediaItem it : episodes) {
                boolean worthPlaying = it.isPlayable() && worthPlaying(it.getMediaId(), Podcasts.episode(it));
                if (next.offer(it.getMediaId(), worthPlaying, it)) {
                    play(it, title(feed));
                    return;
                }
            }
            if (episodes.size() >= Podcasts.PAGE_SIZE) {
                Log.i(TAG, "nothing worth playing on page " + page + " of " + id + "; trying the next");
                loadEpisodes(feed, next, page + 1, request);
                return;
            }
            if (next.choice() != null) {
                play(next.choice(), title(feed));
                return;
            }
            Log.w(TAG, "no episode under " + settings.maxPlayedPercent() + "% played");
            String msg = "No episode under " + settings.maxPlayedPercent() + " percent played.";
            if (selected != null) voice.message(msg);
            else caption("No episode under " + settings.maxPlayedPercent() + "% played");
        }).exceptionally(error -> {
            if (request == playRequest && selected != null) voice.message("Could not load episodes.");
            return null;
        });
    }

    /** Unfinished and below the configured played-percentage threshold (default <75%). */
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
                settings.maxPlayedPercent());
    }

    static boolean worthPlayingEpisode(
            Podcasts.Episode e,
            boolean useLegacyHistory,
            boolean historyFinished,
            long historyDur,
            long historyPos,
            int maxPlayedPercent) {
        if (useLegacyHistory && historyFinished) return false;
        if (e != null && e.played) return false;
        long duration = useLegacyHistory
                ? Math.max(e == null ? 0 : e.duration, historyDur)
                : (e == null ? 0 : e.duration);
        long position = useLegacyHistory
                ? Math.max(e == null ? 0 : e.position, historyPos)
                : (e == null ? 0 : e.position);
        if (duration <= 0) return true;
        return position * 100L < duration * maxPlayedPercent;
    }

    private void play(MediaItem it, String show) {
        if (!canListen()) { refuse(); return; }  // route may have changed while browsing
        Deck d = deck();
        if (d == null) return;
        Log.i(TAG, "playing " + it.getMediaId() + " " + title(it));
        // Quiet to begin with, but a volume set by hand tonight outlasts picking something else.
        if (volumeChosen) clampVolume();
        else useStartVolume();
        onHeadphones = d == real;
        if (d.paused() && Objects.equals(it.getMediaId(), d.playableId())) {
            d.play();
        } else {
            Podcasts.Episode e = Podcasts.episode(it);
            d.play(it.getMediaId(), show, title(it), e == null ? 0 : e.position);
        }
        caption("Playing " + show + ": " + title(it));
    }

    // --- History ---------------------------------------------------------

    /**
     * Records the current podcast episode's position, and marks it finished
     * once it gets within 90 s of the end. Runs on every playback change and
     * from the 2 s guard, because AntennaPod sends nothing useful when an
     * episode simply runs out: the session just stops or goes away.
     * Bypassed when bound to Pods, which tracks programme-time progress and
     * marks finished episodes authoritatively itself.
     */
    private void trackProgress() {
        if (podcasts.isPods() || real == null) return;
        MediaMetadata m = real.controller.getMetadata();
        PlaybackState s = real.controller.getPlaybackState();
        String id = m == null ? null : m.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        if (id == null || s == null || !matchesWanted(real)) return;
        long pos = real.position();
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

    /** What was listened to orders the Shelf. The simulation has its own copy, which is never saved. */
    private ShowHistory shows() { return simulating() ? simulatedShows : realShows; }

    private InterruptedEpisode interrupted() {
        return simulating() ? simulatedInterrupted : realInterrupted;
    }

    private InterruptedEpisode activeInterrupted() {
        InterruptedEpisode ep = interrupted();
        if (ep == null || ep.label() == null) return null;
        Deck d = deck();
        if (d != null && (ep.matches(d.playableId()) || ep.matches(d.episode()))) return null;
        return ep;
    }

    private void setInterrupted(InterruptedEpisode ep) {
        if (simulating()) {
            simulatedInterrupted = ep;
        } else {
            realInterrupted = ep;
            saveInterrupted();
        }
    }

    private void saveInterrupted() {
        SharedPreferences.Editor e = history().edit();
        if (realInterrupted == null) e.remove("interrupted");
        else e.putString("interrupted", realInterrupted.toJson());
        e.apply();
    }

    private void rememberBeforeBedtime(String incomingShow) {
        Deck d = deck();
        if (d == null || !d.loaded() || d.isFrom(incomingShow)) return;
        InterruptedEpisode existing = interrupted();
        InterruptedEpisode next = InterruptedEpisode.capture(
                d.playableId(), showOf(d), d.title(), d.position(), incomingShow, existing);
        if (!Objects.equals(next, existing)) setInterrupted(next);
    }

    private void trackListening() {
        String playing = real != null && real.playing() ? showOf(real) : null;
        long now = SystemClock.elapsedRealtime();
        realShows.tick(playing, now, System.currentTimeMillis());
        if (playing != null) showsUnsaved = true;
        if (showsUnsaved && (playing == null || now - showsSavedAt >= SAVE_SHOWS_MS)) saveShows();
    }

    private void saveShows() {
        showsUnsaved = false;
        showsSavedAt = SystemClock.elapsedRealtime();
        history().edit().putString("shows", realShows.toJson()).apply();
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

    /** The simulation leaves the phone's own volume alone. */
    private int currentVolume() {
        return simulating() ? simulatedVolume : audio.getStreamVolume(AudioManager.STREAM_MUSIC);
    }

    private void setVolume(int v) {
        if (simulating()) simulatedVolume = v;
        else audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
    }

    private void useStartVolume() { setVolume(Math.min(settings.startVolume(), maxVolume())); }

    private void clampVolume() {
        int v = currentVolume(), clamped = Math.max(1, Math.min(v, maxVolume()));
        if (clamped != v) setVolume(clamped);
    }

    /** Down always works; up never passes the cap (and does nothing if already above it). */
    @Override public void volume(int steps) {
        int v = currentVolume();
        int cap = maxVolume();
        int next = steps > 0 ? Math.min(v + steps, Math.max(v, cap))
                : Math.max(v + steps, Math.min(v, 1));
        Log.i(TAG, "volume " + v + " -> " + next);
        if (next != v) {
            setVolume(next);
            volumeChosen = true;
        }
        // One tock on reaching the end, however far the finger goes on.
        boolean limited = next != v + steps;
        if (limited && !volumeAtLimit) cue(Earcons.Cue.LIMIT);
        volumeAtLimit = limited;
        view.showVolume(next, cap);
        caption("Vol " + next + "/" + cap + (limited ? " · (tock) limit" : ""));
    }

    // --- Feedback --------------------------------------------------------

    private void cue(Earcons.Cue cue) {
        if (settings.soundCues() && earcons != null) earcons.play(cue);
    }

    private void refresh() {
        Deck d = deck();
        String line = null;
        if (d != null && d.loaded() && d.title() != null) {
            String show = d.show(), episode = d.title();
            line = (show == null || show.equals(episode) ? "" : show + "\n")
                    + (d.playing() ? "" : "paused · ") + episode;
        }
        view.setStatus(line);
    }

    /** Refused, e.g. the headphones aren't connected. No vibration, ever: it should stay silent. */
    private void refuse() {
        Log.i(TAG, "refused");
    }
}
