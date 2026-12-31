package com.jmandel.nightstand;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class NextEpisodeTest {
    /** Episodes newest first; a trailing "x" marks one that isn't worth playing. */
    private static String choose(String current, String... episodes) {
        NextEpisode<String> next = new NextEpisode<>(current);
        for (String e : episodes) {
            String id = e.replace("x", "");
            if (next.offer(id, !e.endsWith("x"), id)) break;
        }
        return next.choice();
    }

    @Test public void withoutACurrentOneItIsTheNewestWorthPlaying() {
        assertEquals("2", choose(null, "3x", "2", "1"));
    }

    @Test public void nextMovesOnInsteadOfGoingBackAndForth() {
        assertEquals("3", choose("4", "4", "3", "2"));
        assertEquals("2", choose("3", "4", "3", "2"));
        assertEquals("1", choose("3", "4", "3", "2x", "1"));
    }

    @Test public void theCurrentOneNeedNotBeWorthPlaying() {
        assertEquals("2", choose("3", "3x", "2"));
    }

    @Test public void afterTheLastItReturnsToTheNewestOther() {
        assertEquals("3", choose("1", "3", "2", "1"));
        assertEquals("3", choose("not in this feed", "3", "2"));
    }

    @Test public void nothingElseIsNothing() {
        assertNull(choose("1", "2x", "1"));
        assertNull(choose(null));
    }
}
