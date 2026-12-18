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
        // Unplayed episode with 30 min left in Pods, even if legacy history wrongly marked it finished.
        Podcasts.Episode podsEp = new Podcasts.Episode(false, 5 * 60_000L, 35 * 60_000L);
        assertTrue(NightSession.worthPlayingEpisode(
                podsEp,
                /* useLegacyHistory= */ false,
                /* historyFinished= */ true,
                /* historyDur= */ 35 * 60_000L,
                /* historyPos= */ 34 * 60_000L,
                /* minMinutesLeft= */ 15));

        // Same inputs when bound to AntennaPod L still consult legacy history.
        assertFalse(NightSession.worthPlayingEpisode(
                podsEp,
                /* useLegacyHistory= */ true,
                /* historyFinished= */ true,
                /* historyDur= */ 35 * 60_000L,
                /* historyPos= */ 34 * 60_000L,
                /* minMinutesLeft= */ 15));

        // Pods episode marked played or with < minMinutesLeft is still skipped properly.
        assertFalse(NightSession.worthPlayingEpisode(
                new Podcasts.Episode(true, 0L, 35 * 60_000L),
                false, false, 0L, 0L, 15));
        assertFalse(NightSession.worthPlayingEpisode(
                new Podcasts.Episode(false, 25 * 60_000L, 35 * 60_000L),
                false, false, 0L, 0L, 15));
    }
}
