package com.jmandel.nightstand;

/**
 * Picks an episode from a feed listed newest first. Without a current episode it's the first one worth
 * playing. With one, it's the first worth playing after it, so asking again keeps moving instead of
 * returning to the one just left. At the end of the feed it falls back to the newest other one.
 */
final class NextEpisode<T> {
    private final String current;
    private boolean passedCurrent;
    private T newestOther;

    NextEpisode(String current) {
        this.current = current;
        passedCurrent = current == null;
    }

    /** Offer episodes in order until this returns true; then {@link #choice} is the one to play. */
    boolean offer(String id, boolean worthPlaying, T episode) {
        if (id != null && id.equals(current)) {
            passedCurrent = true;
            return false;
        }
        if (!worthPlaying) return false;
        if (passedCurrent) {
            newestOther = episode;
            return true;
        }
        if (newestOther == null) newestOther = episode;
        return false;
    }

    /** The one to play once the feed has run out or {@link #offer} said stop; null if there's none. */
    T choice() { return newestOther; }
}
