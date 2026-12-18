package de.danoeh.antennapod.playback.service;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class Media3PlaybackServiceDurationGuardTest {
    @Test
    public void adSkipOffNeverOverwritesStreamedFeedDuration() {
        // Playing with ad-skip OFF sees stitched length (2646s vs 2186s feed): must preserve feed duration
        assertFalse(Media3PlaybackService.shouldUpdateDuration(
                false, 2_186_000, false, false, true, false, false, 2_646_000));
        // Even when feed duration was 0, playing with ad-skip OFF must not bake stitched duration into DB
        assertFalse(Media3PlaybackService.shouldUpdateDuration(
                false, 0, false, false, true, false, false, 2_646_000));
    }

    @Test
    public void passthroughStreamNeverOverwritesFeedDuration() {
        // Ad-skip ON, but stream fell back to passthrough (unbound): must not clobber feed duration
        assertFalse(Media3PlaybackService.shouldUpdateDuration(
                false, 2_186_000, true, false, true, false, false, 2_646_000));
    }

    @Test
    public void unsettledOrBypassedOrRefusedStreamPreservesFeedDuration() {
        // Unsettled before EOF
        assertFalse(Media3PlaybackService.shouldUpdateDuration(
                false, 2_186_000, true, true, false, true, false, 2_400_000));
        // User bypassed an ad via Undo
        assertFalse(Media3PlaybackService.shouldUpdateDuration(
                false, 2_186_000, true, true, true, true, true, 2_300_000));
        // Settled with refused plan (no active cuts, stitched length > feed + 30s)
        assertFalse(Media3PlaybackService.shouldUpdateDuration(
                false, 2_186_000, true, true, true, false, false, 2_646_000));
    }

    @Test
    public void settledCutOrCleanStreamAndLocalFilesUpdateDuration() {
        // Settled stream with active cuts (projected programme duration)
        assertTrue(Media3PlaybackService.shouldUpdateDuration(
                false, 2_186_000, true, true, true, true, false, 2_190_000));
        // Settled clean stream matching feed duration
        assertTrue(Media3PlaybackService.shouldUpdateDuration(
                false, 2_186_000, true, true, true, false, false, 2_195_000));
        // Settled stream when feed had no announced duration
        assertTrue(Media3PlaybackService.shouldUpdateDuration(
                false, 0, true, true, true, false, false, 2_186_000));
        // Local downloaded file always updates duration
        assertTrue(Media3PlaybackService.shouldUpdateDuration(
                true, 2_186_000, false, false, true, false, false, 2_188_000));
        // Non-positive player duration never updates
        assertFalse(Media3PlaybackService.shouldUpdateDuration(
                true, 2_186_000, true, true, true, true, false, 0));
    }
}
