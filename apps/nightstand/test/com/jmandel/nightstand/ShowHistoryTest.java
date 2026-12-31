package com.jmandel.nightstand;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ShowHistoryTest {
    private static final long HOUR = 3600_000L, DAY = 24 * HOUR, NOW = 1_800_000_000_000L;

    private final ShowHistory history = new ShowHistory();
    private long steady;

    /** Listens in 2 s ticks, as the session does. */
    private void listen(String show, int seconds, long wall) {
        history.tick(show, steady, wall);
        for (int s = 2; s <= seconds; s += 2) history.tick(show, steady += 2000, wall + s * 1000L);
        history.tick(null, steady, wall + seconds * 1000L);
    }

    @Test public void moreListeningRanksHigher() {
        listen("A", 600, NOW);
        listen("B", 1200, NOW);
        assertEquals(List.of("B", "A"), history.ranked(NOW + HOUR));
    }

    @Test public void listeningHalvesInThirtyDays() {
        listen("Old", 1000, NOW);
        listen("Less than half", 480, NOW + 30 * DAY);
        assertEquals(List.of("Old", "Less than half"), history.ranked(NOW + 30 * DAY + HOUR));
        listen("Less than half", 40, NOW + 30 * DAY + HOUR);
        assertEquals("Less than half", history.ranked(NOW + 30 * DAY + 2 * HOUR).get(0));
    }

    @Test public void aPickComesFirstTonightAndIsWorthLittleAfterwards() {
        listen("A", 3600, NOW);
        history.picked("B", NOW + HOUR);
        history.picked("C", NOW + 2 * HOUR);
        assertEquals(List.of("C", "B", "A"), history.ranked(NOW + 3 * HOUR));
        assertEquals("A", history.ranked(NOW + DAY).get(0));
    }

    @Test public void timeGoesToTheShowThatWasPlaying() {
        history.tick("A", 0, NOW);
        history.tick("B", 8000, NOW + 8000);
        history.tick(null, 10_000, NOW + 10_000);
        history.tick("B", 20_000, NOW + 20_000);   // paused in between: worth nothing
        assertEquals(List.of("A", "B"), history.ranked(NOW + HOUR));
    }

    @Test public void aLongGapBetweenTicksIsNotListening() {
        history.tick("A", 0, NOW);
        history.tick(null, 5 * HOUR, NOW + 5 * HOUR);
        listen("B", 12, NOW + 5 * HOUR);
        assertEquals("B", history.ranked(NOW + 6 * HOUR).get(0));
    }

    @Test public void settingTheClockBackNeitherInflatesNorFreezesScores() {
        long future = NOW + 3650 * DAY;
        listen("A", 1000, future);
        listen("B", 990, NOW);
        assertEquals("No growth", List.of("A", "B"), history.ranked(NOW + HOUR));
        // A ages from now on, rather than waiting ten years.
        listen("C", 600, NOW + 30 * DAY);
        assertEquals("C", history.ranked(NOW + 30 * DAY + HOUR).get(0));
    }

    @Test public void aPickFromTheFutureStopsLeading() {
        history.picked("A", NOW + 3650 * DAY);
        listen("B", 3600, NOW);
        assertEquals("B", history.ranked(NOW + DAY).get(0));
    }

    @Test public void survivesSavingAndRubbish() {
        listen("A", 600, NOW);
        history.picked("B", NOW);
        ShowHistory again = ShowHistory.fromJson(history.toJson());
        assertEquals(history.ranked(NOW + HOUR), again.ranked(NOW + HOUR));
        assertEquals(history.ranked(NOW + DAY), again.ranked(NOW + DAY));
        assertTrue(ShowHistory.fromJson("nonsense").ranked(NOW).isEmpty());
        assertTrue(ShowHistory.fromJson("{\"A\": 3, \"B\": {\"seconds\": -5}}").ranked(NOW).isEmpty());
    }

    @Test public void staysBoundedAndKeepsWhatWasJustPicked() {
        for (int i = 0; i < 100; i++) listen("Show " + i, 100 + i * 10, NOW + i * HOUR);
        history.picked("New", NOW + 100 * HOUR);
        List<String> ranked = history.ranked(NOW + 100 * HOUR);
        assertEquals(ShowHistory.MAX_SHOWS, ranked.size());
        assertEquals("New", ranked.get(0));
        assertTrue(ranked.contains("Show 99"));
    }

    @Test public void lastIsTheMostRecentNotTheMostHeard() {
        assertNull(history.last());
        listen("A", 3600, NOW);
        listen("B", 10, NOW + DAY);
        assertEquals("B", history.last());
    }
}
