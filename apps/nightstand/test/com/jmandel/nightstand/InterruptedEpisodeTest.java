package com.jmandel.nightstand;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class InterruptedEpisodeTest {
    @Test public void capturesDifferentShowBeforeBedtimeAutoStart() {
        InterruptedEpisode saved = InterruptedEpisode.capture(
                "ep:ezra-42", "The Ezra Klein Show", "Why Housing Is So Hard", 1_634_000L,
                "Spilled Milk", null);
        assertNotNull(saved);
        assertEquals("ep:ezra-42", saved.mediaId);
        assertEquals("The Ezra Klein Show", saved.label());
        assertEquals(1_634_000L, saved.position);
        assertTrue(saved.matches("ep:ezra-42"));
    }

    @Test public void repeatedReconnectsToBedtimeShowDoNotClobberSavedEpisode() {
        InterruptedEpisode ezra = new InterruptedEpisode(
                "ep:ezra-42", "The Ezra Klein Show", "Why Housing Is So Hard", 1_634_000L);
        InterruptedEpisode afterSecondConnect = InterruptedEpisode.capture(
                "ep:sm-771", "Spilled Milk", "Episode 771: Naan", 120_000L,
                "Spilled Milk", ezra);
        assertEquals(ezra, afterSecondConnect);
    }

    @Test public void ignoresUnplayableDeckWithoutMediaId() {
        InterruptedEpisode existing = new InterruptedEpisode("ep:ezra-42", "Ezra Klein", "Ep", 50_000L);
        assertEquals(existing, InterruptedEpisode.capture(null, "Other", "Title", 10_000L, "Spilled Milk", existing));
        assertNull(InterruptedEpisode.capture("", "Other", "Title", 10_000L, "Spilled Milk", null));
    }

    @Test public void roundTripsJson() {
        InterruptedEpisode original = new InterruptedEpisode(
                "ep:ezra-42", "The Ezra Klein Show", "Why Housing Is So Hard", 1_634_000L);
        assertEquals(original, InterruptedEpisode.fromJson(original.toJson()));
        assertNull(InterruptedEpisode.fromJson(null));
        assertNull(InterruptedEpisode.fromJson("{bad json"));
    }
}
