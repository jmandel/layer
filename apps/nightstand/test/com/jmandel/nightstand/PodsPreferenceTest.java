package com.jmandel.nightstand;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PodsPreferenceTest {

    @Test
    public void prefersPodsWhenInstalledAndFallsBackToAntennaPod() {
        String withPods = Podcasts.pickPackage(true, null);
        assertEquals(Podcasts.PODS_PKG, withPods);
        assertEquals(Podcasts.PODS_SERVICE_CLASS, Podcasts.serviceClassForPackage(withPods));
        assertTrue(Podcasts.isPodsPackage(withPods));

        String withoutPods = Podcasts.pickPackage(false, null);
        assertEquals(Podcasts.PKG, withoutPods);
        assertEquals(Podcasts.ANTENNAPOD_SERVICE_CLASS, Podcasts.serviceClassForPackage(withoutPods));
        assertFalse(Podcasts.isPodsPackage(withoutPods));

        String custom = Podcasts.pickPackage(true, "com.example.custom");
        assertEquals("com.example.custom", custom);
        assertFalse(Podcasts.isPodsPackage(custom));
    }

    @Test
    public void bypassesLegacyHistoryWhenBoundToPods() {
        // Episode <75% played in Pods (5/35 min = 14%), even if legacy history wrongly marked it finished.
        Podcasts.Episode podsEp = new Podcasts.Episode(false, 5 * 60_000L, 35 * 60_000L);
        assertTrue(NightSession.worthPlayingEpisode(
                podsEp,
                /* useLegacyHistory= */ false,
                /* historyFinished= */ true,
                /* historyDur= */ 35 * 60_000L,
                /* historyPos= */ 34 * 60_000L,
                /* maxPlayedPercent= */ 75));

        // Same inputs when bound to AntennaPod L still consult legacy history.
        assertFalse(NightSession.worthPlayingEpisode(
                podsEp,
                /* useLegacyHistory= */ true,
                /* historyFinished= */ true,
                /* historyDur= */ 35 * 60_000L,
                /* historyPos= */ 34 * 60_000L,
                /* maxPlayedPercent= */ 75));

        // Short unplayed episode (10 min total) is now eligible (<75% played).
        assertTrue(NightSession.worthPlayingEpisode(
                new Podcasts.Episode(false, 0L, 10 * 60_000L),
                false, false, 0L, 0L, 75));

        // Partially played short episode at 74% is eligible; at 75% or above is skipped.
        assertTrue(NightSession.worthPlayingEpisode(
                new Podcasts.Episode(false, 74_000L, 100_000L),
                false, false, 0L, 0L, 75));
        assertFalse(NightSession.worthPlayingEpisode(
                new Podcasts.Episode(false, 75_000L, 100_000L),
                false, false, 0L, 0L, 75));

        // Long episode at 80% played (even with 24 min left) is skipped.
        assertFalse(NightSession.worthPlayingEpisode(
                new Podcasts.Episode(false, 96 * 60_000L, 120 * 60_000L),
                false, false, 0L, 0L, 75));

        // Episode marked played is skipped even when position was reset to 0.
        assertFalse(NightSession.worthPlayingEpisode(
                new Podcasts.Episode(true, 0L, 35 * 60_000L),
                false, false, 0L, 0L, 75));

        // Unknown duration remains eligible unless played.
        assertTrue(NightSession.worthPlayingEpisode(
                new Podcasts.Episode(false, 120_000L, 0L),
                false, false, 0L, 0L, 75));
    }

    @Test
    public void settingsDefaultsMaxPlayedPercentAndIgnoresLegacyMinMinutesLeft() throws Exception {
        Settings settings = new Settings((org.json.JSONObject) null);
        assertEquals(75, settings.maxPlayedPercent());

        java.util.List<String> errors = new java.util.ArrayList<>();
        org.json.JSONObject parsed = settings.parse(
                new org.json.JSONObject("{\"kind\":\"nightstand-policy\",\"minMinutesLeft\":15,\"maxPlayedPercent\":80}"),
                errors);
        assertTrue(errors.toString(), errors.isEmpty());
        assertEquals(80, parsed.getInt("maxPlayedPercent"));
    }
}
