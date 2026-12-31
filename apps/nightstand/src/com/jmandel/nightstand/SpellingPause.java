package com.jmandel.nightstand;

import java.util.Objects;

/**
 * The pause a spelling stroke made, so that cancelling the spelling undoes that one and no other.
 * It stops counting once the player, the episode or anything else that was asked of playback changes.
 */
final class SpellingPause {
    interface Player {
        Object controller();
        String episode();
        /** Changes with every playback request other than spelling's own. */
        int generation();
        /** Playing, or about to. */
        boolean playing();
        boolean paused();
        /** Whether the headphone and speaker rules let playback resume now. */
        boolean mayResume();
        void play();
    }

    private final Player player;
    private boolean made, landed;
    private Object controller;
    private String episode;
    private int generation;

    SpellingPause(Player player) { this.player = player; }

    /** A spelling stroke has just asked a playing player to pause. */
    void made() {
        made = true;
        landed = false;
        controller = player.controller();
        episode = player.episode();
        generation = player.generation();
    }

    /** The player's state changed. Once it has paused, playing again is somebody else's doing. */
    void changed() {
        if (!made) return;
        if (!player.playing()) landed = true;
        else if (landed) made = false;
    }

    /** Whether playback is paused because of spelling, or the pause is still on its way to the player. */
    boolean active() {
        return made && controller == player.controller() && generation == player.generation()
                && Objects.equals(episode, player.episode())
                && (player.paused() || (!landed && player.playing()));
    }

    /** Resumes if this pause is still the reason for the silence and playback is allowed. True if it did. */
    boolean undo() {
        boolean resume = active() && player.mayResume();
        made = false;
        controller = null;
        if (resume) player.play();
        return resume;
    }
}
