package com.jmandel.nightstand;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.os.Bundle;
import android.util.Log;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Connects to Pods (preferred when installed) or AntennaPod L's media browser
 * to find and play episodes.
 */
class Podcasts {
    static final String TAG = "Nightstand";
    /** Pods: first-class Layer podcast player, preferred automatically when installed. */
    static final String PODS_PKG = "dev.mandel.layer.pods";
    static final String PODS_SERVICE_CLASS = "dev.mandel.layer.pods.playback.PodsPlaybackService";
    /** AntennaPod L: fallback when Pods isn't installed on this device. */
    static final String PKG = "dev.mandel.antennapod";
    static final String ANTENNAPOD_SERVICE_CLASS = "de.danoeh.antennapod.playback.service.Media3PlaybackService";
    /** Optional debug override (null = auto-prefer Pods with fallback to AntennaPod L). */
    static ComponentName SERVICE = null;
    /** Maximum children returned per browse page. */
    static final int PAGE_SIZE = 100;
    /** Extras Pods and AntennaPod L put on each episode's browse item. */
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

    /** Player's state for a browse item, or null when it carries none. */
    static Episode episode(MediaBrowser.MediaItem it) {
        Bundle ex = it.getDescription().getExtras();
        if (ex == null || !ex.containsKey(PLAYED)) return null;
        return new Episode(ex.getBoolean(PLAYED), ex.getLong(POSITION), ex.getLong(DURATION));
    }

    static String pickPackage(boolean podsInstalled, String overridePkg) {
        if (overridePkg != null && !overridePkg.isEmpty()) return overridePkg;
        return podsInstalled ? PODS_PKG : PKG;
    }

    static String serviceClassForPackage(String pkg) {
        return PODS_PKG.equals(pkg) ? PODS_SERVICE_CLASS : ANTENNAPOD_SERVICE_CLASS;
    }

    static boolean isPodsPackage(String pkg) {
        return PODS_PKG.equals(pkg);
    }

    static ComponentName pickService(boolean podsInstalled, ComponentName override) {
        if (override != null) return override;
        String pkg = pickPackage(podsInstalled, null);
        return new ComponentName(pkg, serviceClassForPackage(pkg));
    }

    static boolean isPodsService(ComponentName service) {
        return service != null && isPodsPackage(service.getPackageName());
    }

    static boolean isPodsInstalled(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) return false;
        ComponentName podsSvc = new ComponentName(PODS_PKG, PODS_SERVICE_CLASS);
        return pm.resolveService(new Intent().setComponent(podsSvc), 0) != null;
    }

    private final Context ctx;
    private MediaBrowser browser;
    private ComponentName boundService;

    Podcasts(Context ctx) {
        this.ctx = ctx;
        this.boundService = pickService(isPodsInstalled(ctx), SERVICE);
    }

    ComponentName activeService() {
        return boundService;
    }

    /** True when bound to Pods (so Nightstand can trust authoritative episode state and skip legacy history hacks). */
    boolean isPods() {
        return isPodsService(boundService);
    }

    String playerName() {
        return isPods() ? "Pods" : "AntennaPod";
    }

    private CompletableFuture<MediaController> connection;
    private final Map<String, CompletableFuture<List<MediaBrowser.MediaItem>>> browsing = new HashMap<>();

    /** All callers share one connection, including while the player service is still starting. */
    CompletableFuture<MediaController> connect() {
        if (connection != null) return connection;
        boundService = pickService(isPodsInstalled(ctx), SERVICE);
        CompletableFuture<MediaController> pending = new CompletableFuture<>();
        connection = pending;
        Log.i(TAG, "connecting to " + boundService.flattenToShortString());
        browser = new MediaBrowser(ctx, boundService, new MediaBrowser.ConnectionCallback() {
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
