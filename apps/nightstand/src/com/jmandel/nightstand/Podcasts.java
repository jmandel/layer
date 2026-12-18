package com.jmandel.nightstand;

import android.content.ComponentName;
import android.content.Context;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.os.Bundle;
import android.util.Log;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Connects to AntennaPod's media browser to find and play episodes. */
class Podcasts {
    static final String TAG = "Nightstand";
    /** AntennaPod L: its own app id; its classes keep upstream's Java package. */
    static final String PKG = "dev.mandel.antennapod";
    static ComponentName SERVICE =
            new ComponentName(PKG, "de.danoeh.antennapod.playback.service.Media3PlaybackService");
    /** AntennaPod returns at most this many children per page. */
    static final int PAGE_SIZE = 100;
    /** Extras AntennaPod L puts on each episode's browse item. */
    private static final String PLAYED = "dev.mandel.antennapod.PLAYED",
            POSITION = "dev.mandel.antennapod.POSITION_MS", DURATION = "dev.mandel.antennapod.DURATION_MS";

    /** Played flag, saved position and duration (ms) of one episode. */
    static class Episode {
        final boolean played;
        final long position, duration;

        Episode(boolean played, long position, long duration) {
            this.played = played;
            this.position = position;
            this.duration = duration;
        }
    }

    /** AntennaPod's state for a browse item, or null when it carries none. */
    static Episode episode(MediaBrowser.MediaItem it) {
        Bundle ex = it.getDescription().getExtras();
        if (ex == null || !ex.containsKey(PLAYED)) return null;
        return new Episode(ex.getBoolean(PLAYED), ex.getLong(POSITION), ex.getLong(DURATION));
    }

    private final Context ctx;
    private MediaBrowser browser;

    Podcasts(Context ctx) {
        this.ctx = ctx;
    }

    private CompletableFuture<MediaController> connection;
    private final Map<String, CompletableFuture<List<MediaBrowser.MediaItem>>> browsing = new HashMap<>();

    /** All callers share one connection, including while AntennaPod is still starting. */
    CompletableFuture<MediaController> connect() {
        if (connection != null) return connection;
        CompletableFuture<MediaController> pending = new CompletableFuture<>();
        connection = pending;
        browser = new MediaBrowser(ctx, SERVICE, new MediaBrowser.ConnectionCallback() {
            @Override
            public void onConnected() {
                if (connection == pending) pending.complete(new MediaController(ctx, browser.getSessionToken()));
            }

            @Override
            public void onConnectionFailed() {
                if (connection == pending) disconnect();
            }

            @Override
            public void onConnectionSuspended() {
                if (connection == pending) disconnect();
            }
        }, null);
        browser.connect();
        return pending;
    }

    MediaBrowser browser() {
        return browser;
    }

    /** The first page of children. */
    CompletableFuture<List<MediaBrowser.MediaItem>> children(String id) {
        return children(id, 0);
    }

    /** One subscription per parent and page, even when the picker and auto-play ask at the same time. */
    CompletableFuture<List<MediaBrowser.MediaItem>> children(String id, int page) {
        String key = id + "#" + page;
        CompletableFuture<List<MediaBrowser.MediaItem>> pending = browsing.get(key);
        if (pending != null) return pending;
        CompletableFuture<List<MediaBrowser.MediaItem>> result = new CompletableFuture<>();
        browsing.put(key, result);
        Bundle options = new Bundle();
        options.putInt(MediaBrowser.EXTRA_PAGE, page);
        options.putInt(MediaBrowser.EXTRA_PAGE_SIZE, PAGE_SIZE);
        MediaBrowser b = browser;
        b.subscribe(id, options, new MediaBrowser.SubscriptionCallback() {
            @Override
            public void onChildrenLoaded(String parentId, List<MediaBrowser.MediaItem> items, Bundle o) {
                if (!browsing.remove(key, result)) return;
                b.unsubscribe(id, this);
                result.complete(items);
            }

            @Override
            public void onError(String parentId, Bundle o) {
                if (!browsing.remove(key, result)) return;
                b.unsubscribe(id, this);
                Log.w(TAG, "browse failed: " + key);
                result.completeExceptionally(new IllegalStateException("Cannot browse " + key));
            }
        });
        return result;
    }

    static String describe(MediaBrowser.MediaItem it) {
        Bundle ex = it.getDescription().getExtras();
        StringBuilder sb = new StringBuilder();
        sb.append(it.isBrowsable() ? "[dir] " : "[play] ")
                .append(it.getMediaId()).append(" | ")
                .append(it.getDescription().getTitle()).append(" | ")
                .append(it.getDescription().getSubtitle());
        Episode e = episode(it);
        if (e != null) {
            sb.append(" | played=").append(e.played).append(" position=").append(e.position)
                    .append(" duration=").append(e.duration);
        }
        if (ex != null) {
            for (String k : ex.keySet()) sb.append(" ").append(k).append("=").append(ex.get(k));
        }
        return sb.toString();
    }

    void disconnect() {
        if (browser != null) browser.disconnect();
        browser = null;
        CompletableFuture<MediaController> previous = connection;
        connection = null;
        Map<String, CompletableFuture<List<MediaBrowser.MediaItem>>> pending = new HashMap<>(browsing);
        browsing.clear();
        if (previous != null) previous.cancel(false);
        for (CompletableFuture<?> result : pending.values()) result.cancel(false);
    }
}
