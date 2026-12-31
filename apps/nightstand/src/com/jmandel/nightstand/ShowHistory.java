package com.jmandel.nightstand;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Which shows have been listened to lately. Each show has a score in seconds listened that halves
 * every 30 days. A show picked by hand also comes first for the rest of the night.
 *
 * Listening is measured with the steady clock, and only ageing uses the wall clock. If that is set
 * back, scores stop ageing instead of growing.
 */
final class ShowHistory {
    static final double HALF_LIFE_MS = 30 * 24 * 3600_000.0;
    /** How long a pick outranks listening. */
    static final long PICK_FIRST_MS = 12 * 3600_000L;
    /** What a pick is still worth after that. */
    static final double PICK_SECONDS = 600;
    static final int MAX_SHOWS = 40;
    /** Longest gap between ticks that counts. Anything more means the app wasn't watching. */
    static final long MAX_TICK_MS = 10_000;

    private static final class Entry {
        double seconds;       // as of `at`
        long at, pickedAt;    // wall clock; pickedAt 0 = never

        double score(long now) {
            return seconds * Math.pow(2, -Math.max(0, now - at) / HALF_LIFE_MS);
        }

        boolean justPicked(long now) { return pickedAt > 0 && now - pickedAt < PICK_FIRST_MS; }
    }

    private final Map<String, Entry> shows = new HashMap<>();
    private String playing;
    private long tickedAt;

    static ShowHistory fromJson(String json) {
        ShowHistory h = new ShowHistory();
        try {
            JSONObject all = new JSONObject(json);
            for (Iterator<String> it = all.keys(); it.hasNext(); ) {
                String show = it.next();
                JSONObject o = all.optJSONObject(show);
                if (o == null) continue;
                Entry e = new Entry();
                e.seconds = o.optDouble("seconds", 0);
                e.at = o.optLong("at");
                e.pickedAt = o.optLong("pickedAt");
                if (e.seconds >= 0 && !Double.isInfinite(e.seconds)) h.shows.put(show, e);
            }
        } catch (JSONException e) {
            // Unreadable history only costs the order of the Shelf.
        }
        return h;
    }

    String toJson() {
        JSONObject all = new JSONObject();
        try {
            for (Map.Entry<String, Entry> s : shows.entrySet()) {
                Entry e = s.getValue();
                all.put(s.getKey(), new JSONObject().put("seconds", e.seconds).put("at", e.at)
                        .put("pickedAt", e.pickedAt));
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return all.toString();
    }

    /**
     * Call often, and whenever playback changes, with the show playing now or null.
     * The time since the last call goes to the show that was playing then.
     */
    void tick(String nowPlaying, long steadyMs, long wallMs) {
        long elapsed = steadyMs - tickedAt;
        if (playing != null && elapsed > 0) add(playing, Math.min(elapsed, MAX_TICK_MS) / 1000.0, wallMs);
        playing = nowPlaying;
        tickedAt = steadyMs;
    }

    void picked(String show, long wallMs) {
        add(show, PICK_SECONDS, wallMs);
        shows.get(show).pickedAt = wallMs;
    }

    private void add(String show, double seconds, long now) {
        // The wall clock was set back since: carry on from now, without ageing.
        for (Entry e : shows.values()) {
            e.at = Math.min(e.at, now);
            e.pickedAt = Math.min(e.pickedAt, now);
        }
        Entry e = shows.computeIfAbsent(show, k -> new Entry());
        e.seconds = e.score(now) + seconds;
        e.at = now;
        while (shows.size() > MAX_SHOWS) {
            String least = null;
            for (String s : shows.keySet()) {
                if (!s.equals(show) && (least == null || shows.get(s).score(now) < shows.get(least).score(now))) least = s;
            }
            shows.remove(least);
        }
    }

    /** Tonight's picks, latest first, then everything else by score. */
    List<String> ranked(long now) {
        List<String> out = new ArrayList<>(shows.keySet());
        out.sort((a, b) -> {
            Entry x = shows.get(a), y = shows.get(b);
            long px = x.justPicked(now) ? x.pickedAt : 0, py = y.justPicked(now) ? y.pickedAt : 0;
            if (px != py) return Long.compare(py, px);
            int byScore = Double.compare(y.score(now), x.score(now));
            return byScore != 0 ? byScore : a.compareTo(b);
        });
        return out;
    }

    /** The show heard or picked most recently, or null. */
    String last() {
        String last = null;
        for (String s : shows.keySet()) if (last == null || shows.get(s).at > shows.get(last).at) last = s;
        return last;
    }
}
