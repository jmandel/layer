package com.jmandel.nightstand;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Builds the outbound prompt and reads proposed settings from an incoming link.
 *
 * Links look like https://nightstand.config.joshuamandel.com/nightstand#<url-encoded JSON>.
 * The app claims that host without domain verification (approved once with
 * {@code pm set-app-links-user-selection}); the JSON rides in the fragment,
 * which browsers never send to the server.
 */
final class PolicyTransfer {
    static final String LINK = "https://nightstand.config.joshuamandel.com/nightstand";

    private PolicyTransfer() {}

    static String prompt(Settings s) {
        StringBuilder fields = new StringBuilder();
        for (Settings.Field f : Settings.FIELDS) fields.append(f.describe()).append('\n');
        return "You're helping me configure Nightstand, an Android screensaver app for sleepless nights. "
                + "When I turn on my headphones while it's showing, it plays the newest unfinished episode of "
                + "my auto-start show through them at a very low volume. Tap pauses/resumes, double-tap skips forward, "
                + "triple-tap skips back, and dragging up or down changes the volume up to the cap. "
                + "Holding still opens the Shelf, a spoken row I move along by flicking sideways: next episode, the "
                + "auto-start show, then the shows I've listened to most lately. One flick left of it I can write part "
                + "of a title instead. Swiping inward from a side edge goes back or exits. "
                + "The dim clock drifts to avoid burn-in.\n\n"
                + "Its whole configuration is one JSON object. Fields:\n"
                + "- \"kind\": always \"" + Settings.KIND + "\"\n"
                + "- \"version\": always 1\n"
                + fields
                + "\nExample: a dim amber 24-hour clock that's a little bolder:\n"
                + "{\"kind\": \"" + Settings.KIND + "\", \"version\": 1, \"clockColor\": \"#B36B00\", "
                + "\"clockBrightness\": 50, \"clockWeight\": 300, \"clockFormat\": \"24h\"}\n"
                + "(Fields you leave out keep their current values, but please send them all.)\n\n"
                + "My current configuration:\n```json\n" + s.toJson() + "\n```\n\n"
                + "Reply with a one-line summary and a link I can tap to review the changes in Nightstand. "
                + "Use " + LINK + "# followed by the complete new configuration as compact, "
                + "URL-encoded JSON (encodeURIComponent).";
    }

    /** The policy carried by a link's fragment (or ?json=), or null. */
    static JSONObject fromLink(android.net.Uri uri) {
        String json = uri.getFragment();
        if (json == null || json.isEmpty()) json = uri.getQueryParameter("json");
        if (json == null) return null;
        try {
            JSONObject o = new JSONObject(json);
            return Settings.KIND.equals(o.optString("kind")) ? o : null;
        } catch (JSONException e) {
            return null;
        }
    }
}
