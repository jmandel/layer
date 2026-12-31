package com.jmandel.nightstand;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A fixed row of things to point at. You start at the Shelf itself; Spell is one to the left.
 * To the right: the next episode, an interrupted episode if bedtime auto-start took over from one,
 * the auto-start show, then the other shows.
 * Nothing moves while the Shelf is open and neither end wraps around.
 */
final class ShelfState {
    static final int MAX_SHOWS = 5;

    enum Kind { HOME, NEXT_EPISODE, RESUME, SHOW }
    enum Step { MOVED, SPELL, END }

    static final class Item {
        final Kind kind;
        /** The show it's about; null for HOME, and for NEXT_EPISODE when no show is known. */
        final String show;

        Item(Kind kind, String show) {
            this.kind = kind;
            this.show = show;
        }

        String spoken() {
            if (kind == Kind.HOME) return "Shelf";
            if (kind == Kind.RESUME) return show == null ? "Previous episode" : "Back to " + show;
            if (kind == Kind.SHOW) return show;
            return show == null ? "Next episode" : "Next episode, " + show;
        }
    }

    private final List<Item> items = new ArrayList<>();
    private final int showStart;
    private int position;

    ShelfState(String current, String pinned, List<String> ranked, Collection<String> subscribed) {
        this(current, null, pinned, ranked, subscribed);
    }

    /**
     * @param current    show that's playing or paused, or null
     * @param resumeShow show/label of the episode interrupted by bedtime auto-start, or null
     * @param pinned     auto-start show, or empty. Always the first show, whatever its rank
     * @param ranked     shows by how much they've been listened to lately
     * @param subscribed every show that can be played, in the player's order; fills any slots left over
     */
    ShelfState(String current, String resumeShow, String pinned, List<String> ranked, Collection<String> subscribed) {
        items.add(new Item(Kind.HOME, null));
        items.add(new Item(Kind.NEXT_EPISODE, current));
        if (resumeShow != null && !resumeShow.isBlank()) items.add(new Item(Kind.RESUME, resumeShow));
        showStart = items.size();
        // Only the pinned show is taken out of the ranking. The current one keeps its place there.
        Set<String> shows = new LinkedHashSet<>();
        shows.add(pinned);
        shows.addAll(ranked);
        shows.addAll(subscribed);
        for (String show : shows) {
            if (items.size() == showStart + MAX_SHOWS) break;
            if (subscribed.contains(show)) items.add(new Item(Kind.SHOW, show));
        }
    }

    Item item() { return items.get(position); }

    boolean hasShows() { return items.size() > showStart; }

    /** The same place on a Shelf built before the shows were known. */
    ShelfState at(ShelfState earlier) {
        position = Math.min(earlier.position, items.size() - 1);
        return this;
    }

    Step right() {
        if (position == items.size() - 1) return Step.END;
        position++;
        return Step.MOVED;
    }

    Step left() {
        if (position == 0) return Step.SPELL;
        position--;
        return Step.MOVED;
    }
}
