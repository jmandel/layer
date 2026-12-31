package com.jmandel.nightstand;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The pretend player and the tones, which are both plain data until something real plays them. */
public class SimulationTest {
    private long now = 5000;
    private int changes;
    private final Deck.Simulated deck = new Deck.Simulated(() -> now, () -> changes++);

    @Test public void anEmptyDeckCannotPlay() {
        deck.play();
        assertFalse(deck.playing());
        assertFalse(deck.paused());
        assertFalse(deck.loaded());
    }

    @Test public void keepsTimeOnlyWhilePlaying() {
        deck.play("1", "Show", "Episode", 60_000);
        now += 5000;
        assertEquals(65_000, deck.position());
        deck.seekTo(deck.position() + 30_000);
        deck.pause();
        now += 5000;
        assertEquals(95_000, deck.position());
        assertTrue(deck.paused());
        deck.play();
        now += 1000;
        assertEquals(96_000, deck.position());
        assertEquals(4, changes);
    }

    @Test public void knowsItsShow() {
        deck.play("1", "Show", "Episode", 0);
        assertTrue(deck.isFrom("Show"));
        assertFalse(deck.isFrom("Other"));
        assertEquals("1", deck.episode());
    }

    /** Closing the Shelf resumes a simulated episode that opening it paused, by the same rules as a real one. */
    @Test public void aPauseForChoosingIsUndoneOnTheSimulatedDeckToo() {
        SpellingPause pause = new SpellingPause(new SpellingPause.Player() {
            @Override public Object controller() { return deck; }
            @Override public String episode() { return deck.episode(); }
            @Override public int generation() { return 0; }
            @Override public boolean playing() { return deck.active(); }
            @Override public boolean paused() { return deck.paused(); }
            @Override public boolean mayResume() { return true; }
            @Override public void play() { deck.play(); }
        });
        deck.play("1", "Show", "Episode", 0);
        deck.pause();
        pause.made();
        assertTrue(pause.undo());
        assertTrue(deck.playing());

        deck.pause();   // by hand this time
        assertFalse(pause.undo());
        assertFalse(deck.playing());
    }

    @Test public void tonesAreQuietAndStartAndEndInSilence() {
        for (Earcons.Cue cue : Earcons.Cue.values()) {
            short[] tone = Earcons.samples(cue);
            int peak = 0;
            for (short s : tone) peak = Math.max(peak, Math.abs(s));
            assertTrue(cue + " peaks at " + peak, peak > 500 && peak <= Short.MAX_VALUE * Earcons.LEVEL);
            assertEquals(0, tone[0]);
            assertTrue(Math.abs(tone[tone.length - 1]) < 10);
        }
    }
}
