package com.jmandel.nightstand;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SpellingPauseTest {
    private static final class FakePlayer implements SpellingPause.Player {
        Object controller = new Object();
        String episode = "1";
        int generation, plays;
        boolean playing = true, paused, allowed = true;

        @Override public Object controller() { return controller; }
        @Override public String episode() { return episode; }
        @Override public int generation() { return generation; }
        @Override public boolean playing() { return playing; }
        @Override public boolean paused() { return paused; }
        @Override public boolean mayResume() { return allowed; }
        @Override public void play() { plays++; }
    }

    private final FakePlayer player = new FakePlayer();
    private final SpellingPause pause = new SpellingPause(player);

    private void state(boolean playing, boolean paused) {
        player.playing = playing;
        player.paused = paused;
        pause.changed();
    }

    private void pausedBySpelling() {
        pause.made();
        state(false, true);
    }

    private void staysSilent() {
        assertFalse(pause.active());
        assertFalse(pause.undo());
        assertEquals(0, player.plays);
    }

    @Test public void cancellingResumesOnce() {
        pausedBySpelling();
        assertTrue(pause.active());
        assertTrue(pause.undo());
        assertEquals(1, player.plays);
        assertFalse(pause.active());
        assertFalse(pause.undo());
        assertEquals(1, player.plays);
    }

    @Test public void aPauseTheOwnerMadeStays() {
        state(false, true);
        staysSilent();
    }

    @Test public void anotherEpisodeControllerOrRequestEndsIt() {
        pausedBySpelling();
        player.episode = "2";
        staysSilent();

        pausedBySpelling();
        player.controller = new Object();
        staysSilent();

        pausedBySpelling();
        player.generation++;
        staysSilent();
    }

    @Test public void aStoppedPlayerIsNotStarted() {
        pause.made();
        state(false, false);
        staysSilent();
    }

    @Test public void playedAndPausedAgainElsewhereItIsNoLongerSpellings() {
        pausedBySpelling();
        state(true, false);
        state(false, true);
        staysSilent();
    }

    @Test public void theSafetyRulesHaveTheLastWord() {
        pausedBySpelling();
        player.allowed = false;
        assertTrue("There's still something to cancel", pause.active());
        assertFalse(pause.undo());
        assertEquals(0, player.plays);
        player.allowed = true;
        assertFalse("And it's cancelled for good", pause.active());
    }

    @Test public void aPauseStillOnItsWayIsUndoneToo() {
        pause.made();
        pause.changed(); // a position update from before the pause
        assertTrue(pause.active());
        assertTrue(pause.undo());
        assertEquals(1, player.plays);
    }
}
