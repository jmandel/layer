package com.jmandel.nightstand;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ShelfStateTest {
    private static final List<String> SUBSCRIBED = List.of("A", "B", "C", "D", "E", "F", "G");

    private static List<String> spoken(ShelfState shelf) {
        List<String> out = new ArrayList<>();
        out.add(shelf.item().spoken());
        while (shelf.right() == ShelfState.Step.MOVED) out.add(shelf.item().spoken());
        return out;
    }

    @Test public void thePinnedShowIsFirstWhateverItsRankAndAppearsOnce() {
        assertEquals(List.of("Shelf", "Next episode, B", "C", "B", "A", "D", "E"),
                spoken(new ShelfState("B", "C", List.of("B", "A", "C"), SUBSCRIBED)));
    }

    @Test public void withoutAPinnedShowTheRankingStarts() {
        assertEquals(List.of("Shelf", "Next episode, B", "G", "B", "A", "C", "D"),
                spoken(new ShelfState("B", "", List.of("G", "B"), SUBSCRIBED)));
    }

    @Test public void onlySubscribedShowsAreOffered() {
        assertEquals(List.of("Shelf", "Next episode, Gone", "A"),
                spoken(new ShelfState("Gone", "Unsubscribed", List.of("Gone", "A"), List.of("A"))));
    }

    @Test public void neitherEndWraps() {
        ShelfState shelf = new ShelfState(null, "", List.of(), List.of());
        assertFalse(shelf.hasShows());
        assertEquals(ShelfState.Step.SPELL, shelf.left());
        assertEquals("Shelf", shelf.item().spoken());
        assertEquals(ShelfState.Step.MOVED, shelf.right());
        assertEquals("Next episode", shelf.item().spoken());
        assertEquals(ShelfState.Step.END, shelf.right());
        assertEquals("Next episode", shelf.item().spoken());
        assertEquals(ShelfState.Step.MOVED, shelf.left());
        assertEquals(ShelfState.Kind.HOME, shelf.item().kind);
    }

    @Test public void lateShowsKeepYourPlace() {
        ShelfState early = new ShelfState("A", "B", List.of(), List.of());
        early.right();
        ShelfState late = new ShelfState("A", "B", List.of(), SUBSCRIBED).at(early);
        assertEquals(ShelfState.Kind.NEXT_EPISODE, late.item().kind);
        assertTrue(late.hasShows());
        late.right();
        assertEquals("B", late.item().spoken());
    }

    @Test public void interruptedEpisodeAppearsRightAfterNextEpisodeWithoutTakingAShowSlot() {
        ShelfState shelf = new ShelfState("Spilled Milk", "Ezra Klein", "Spilled Milk",
                List.of("Ezra Klein", "A", "B", "C", "D"), SUBSCRIBED);
        assertEquals(
                List.of("Shelf", "Next episode, Spilled Milk", "Back to Ezra Klein", "A", "B", "C", "D", "E"),
                spoken(shelf));
    }

    @Test public void interruptedEpisodeStillWorksWhenSubscribedListIsEmptyYet() {
        ShelfState early = new ShelfState("Spilled Milk", "Ezra Klein", "Spilled Milk", List.of(), List.of());
        assertFalse(early.hasShows());
        assertEquals(ShelfState.Step.MOVED, early.right());
        assertEquals(ShelfState.Kind.NEXT_EPISODE, early.item().kind);
        assertEquals(ShelfState.Step.MOVED, early.right());
        assertEquals(ShelfState.Kind.RESUME, early.item().kind);
        assertEquals("Back to Ezra Klein", early.item().spoken());
        assertEquals(ShelfState.Step.END, early.right());
    }
}
