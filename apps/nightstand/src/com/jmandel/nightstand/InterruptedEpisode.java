package com.jmandel.nightstand;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Objects;

/**
 * The episode that was on the deck right before bedtime auto-start took over,
 * so the Shelf can offer a one-tap way back to that exact episode and position.
 */
final class InterruptedEpisode {
    final String mediaId;
    final String show;
    final String title;
    final long position;

    InterruptedEpisode(String mediaId, String show, String title, long position) {
        this.mediaId = mediaId;
        this.show = emptyToNull(show);
        this.title = emptyToNull(title);
        this.position = Math.max(0L, position);
    }

    /** Short spoken/displayed name for "Back to ...". */
    String label() {
        return show != null ? show : title;
    }

    boolean matches(String episodeId) {
        return episodeId != null && mediaId.equals(episodeId);
    }

    /**
     * Captures the currently loaded episode before switching to {@code incomingShow},
     * unless the deck is empty/unplayable or already playing {@code incomingShow}
     * (so repeated overnight reconnects to the bedtime show never clobber what was interrupted).
     */
    static InterruptedEpisode capture(
            String playableId,
            String currentShow,
            String currentTitle,
            long currentPosition,
            String incomingShow,
            InterruptedEpisode existing) {
        String id = emptyToNull(playableId);
        if (id == null) return existing;
        String show = emptyToNull(currentShow);
        String title = emptyToNull(currentTitle);
        if (show == null && title == null) return existing;
        if (incomingShow != null && !incomingShow.isEmpty() && incomingShow.equals(show)) return existing;
        return new InterruptedEpisode(id, show, title, currentPosition);
    }

    String toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("mediaId", mediaId);
            if (show != null) o.put("show", show);
            if (title != null) o.put("title", title);
            o.put("position", position);
            return o.toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    static InterruptedEpisode fromJson(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            JSONObject o = new JSONObject(json);
            String id = emptyToNull(o.optString("mediaId", null));
            if (id == null) return null;
            String show = emptyToNull(o.optString("show", null));
            String title = emptyToNull(o.optString("title", null));
            if (show == null && title == null) return null;
            return new InterruptedEpisode(id, show, title, o.optLong("position", 0L));
        } catch (JSONException e) {
            return null;
        }
    }

    private static String emptyToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    @Override public boolean equals(Object other) {
        if (!(other instanceof InterruptedEpisode)) return false;
        InterruptedEpisode o = (InterruptedEpisode) other;
        return position == o.position
                && mediaId.equals(o.mediaId)
                && Objects.equals(show, o.show)
                && Objects.equals(title, o.title);
    }

    @Override public int hashCode() {
        return Objects.hash(mediaId, show, title, position);
    }
}
