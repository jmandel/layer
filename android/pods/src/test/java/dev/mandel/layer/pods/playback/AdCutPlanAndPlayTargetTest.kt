package dev.mandel.layer.pods.playback

import dev.mandel.antennapod.adcut.EditMap
import dev.mandel.layer.pods.model.AdCutSegment
import dev.mandel.layer.pods.model.PlayTarget
import dev.mandel.layer.pods.model.UserAgentMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdCutPlanAndPlayTargetTest {

    @Test
    fun adCutPlanMapsRawAndProgrammeTimelinesSafelyAcrossCutBoundaries() {
        // Pre-roll 0..60s (60s cut), mid-roll 300..390s (90s cut)
        val plan = AdCutPlan(
            cuts = listOf(
                AdCutSegment(startMs = 0L, endMs = 60_000L, label = "Pre-roll"),
                AdCutSegment(startMs = 300_000L, endMs = 390_000L, label = "Mid-roll"),
            ),
            rawDurationMs = 1_200_000L,
            programmeDurationMs = 1_050_000L,
        )
        assertEquals(150_000L, plan.totalCutMs)

        // Programme t=0 maps to raw t=60s (right after pre-roll)
        assertEquals(60_000L, plan.programmeToRawMs(0L))
        assertEquals(0L, plan.rawToProgrammeMs(60_000L))

        // Programme t=240s is right at the mid-roll cut boundary (raw 300s -> jumps to 390s)
        assertEquals(390_000L, plan.programmeToRawMs(240_000L))
        assertEquals(240_000L, plan.rawToProgrammeMs(390_000L))

        // Nightstand -10s triple-tap from programme t=245s (raw 395s) lands at programme t=235s -> raw 295s (programme audio BEFORE the cut!)
        val progNow = plan.rawToProgrammeMs(395_000L)
        assertEquals(245_000L, progNow)
        val rawAfterBack10 = plan.programmeToRawMs(progNow - 10_000L)
        assertEquals(295_000L, rawAfterBack10)
        assertEquals(null, plan.cutAtRaw(rawAfterBack10))
    }

    @Test
    fun editMapConvertsToAdCutPlanWithExactProgrammeDurationAndJson() {
        val map = EditMap.of(
            listOf(
                EditMap.Span(0L, 60_000_000L, "R1", false),
                EditMap.Span(300_000_000L, 390_000_000L, "R1", false),
            ),
        )
        val plan = AdCutPlaybackEngine.editMapToPlan(map, 1_200_000L)
        assertEquals(2, plan.cuts.size)
        assertEquals(150_000L, plan.totalCutMs)
        assertEquals(1_050_000L, plan.programmeDurationMs)
        assertTrue(!plan.editMapJson.isNullOrBlank())
        assertEquals(map, EditMap.fromJson(plan.editMapJson))
    }

    @Test
    fun userAgentInterceptorChoicesAndRetryRules() {
        assertEquals(PodsUserAgentInterceptor.ResolvedChoice.NONE, PodsUserAgentInterceptor.firstChoice(UserAgentMode.AUTO))
        assertEquals(PodsUserAgentInterceptor.ResolvedChoice.NONE, PodsUserAgentInterceptor.firstChoice(UserAgentMode.NONE))
        assertEquals(PodsUserAgentInterceptor.ResolvedChoice.ANTENNAPOD, PodsUserAgentInterceptor.firstChoice(UserAgentMode.ANTENNAPOD))
        assertEquals(PodsUserAgentInterceptor.ResolvedChoice.CHROME, PodsUserAgentInterceptor.firstChoice(UserAgentMode.CHROME))

        assertTrue(PodsUserAgentInterceptor.shouldRetry(403, "text/plain"))
        assertTrue(PodsUserAgentInterceptor.shouldRetry(200, "text/html; charset=utf-8"))
        assertFalse(PodsUserAgentInterceptor.shouldRetry(200, "audio/mpeg"))
        assertFalse(PodsUserAgentInterceptor.shouldRetry(304, null))
    }

    @Test
    fun playTargetEncodeDecodeRoundTrips() {
        val targets = listOf(
            PlayTarget.Latest("feed123"),
            PlayTarget.NextUnplayed("feed123"),
            PlayTarget.SpecificEpisode("feed123", "ep456"),
            PlayTarget.Search("Up First"),
            PlayTarget.Resume,
            PlayTarget.Suggested,
        )
        for (t in targets) {
            assertEquals(t, PlayTarget.decode(t.encode()))
        }
        // Blank search query decodes safely to Resume
        assertEquals(PlayTarget.Resume, PlayTarget.decode("search:   "))
        // Legacy saved widget/shortcut target "queue" safely decodes to Resume
        assertEquals(PlayTarget.Resume, PlayTarget.decode("queue"))
        // Explicit widget actions are distinct from toggle (H9)
        assertTrue(PlayTarget.ACTION_PLAY != PlayTarget.ACTION_PAUSE)
        assertTrue(PlayTarget.ACTION_PLAY != PlayTarget.ACTION_TOGGLE_PLAY)
        assertTrue(PlayTarget.ACTION_PAUSE != PlayTarget.ACTION_TOGGLE_PLAY)
    }

    @Test
    fun streamingHttpClientUsesTightTimeoutsAndTrackSwitchCancelsPreviousStream() {
        val base = okhttp3.OkHttpClient.Builder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val streaming = AdCutPlaybackEngine.newStreamingHttpClient(base)
        assertEquals(6_000, streaming.connectTimeoutMillis)
        assertEquals(10_000, streaming.readTimeoutMillis)

        assertTrue(PodsPlaybackService.shouldCancelPreviousStream("https://cdn.example/a.mp3", "https://cdn.example/b.mp3"))
        assertTrue(PodsPlaybackService.shouldCancelPreviousStream("https://cdn.example/a.mp3", ""))
        assertFalse(PodsPlaybackService.shouldCancelPreviousStream("https://cdn.example/a.mp3", "https://cdn.example/a.mp3"))
        assertFalse(PodsPlaybackService.shouldCancelPreviousStream(null, "https://cdn.example/b.mp3"))
        assertFalse(PodsPlaybackService.shouldCancelPreviousStream("", "https://cdn.example/b.mp3"))
    }

    @Test
    fun localEditMapBindingPrefersVerifiedSidecarAndRejectsUntiedStreamOrStaleMaps() {
        val dir = java.nio.file.Files.createTempDirectory("pods-adcut-local-bind").toFile()
        try {
            val audioFile = java.io.File(dir, "f1_ep1.audio")
            audioFile.writeBytes(ByteArray(4096) { 0x11 })
            val sidecar = AdCutPlaybackEngine.sidecarFor(audioFile)

            val streamMap = EditMap.of(listOf(EditMap.Span(0L, 45_000_000L, "R1", false)))
            val localMap = EditMap.of(listOf(EditMap.Span(0L, 90_000_000L, "R1", false)))
            val partialMap = EditMap.of(listOf(EditMap.Span(0L, 30_000_000L, "R1", true)), emptyList(), false)

            // 1. Untied raw stream JSON in DB MUST be rejected for a local file
            val rawStreamJson = streamMap.toJson()
            assertEquals(null, AdCutPlan.extractVerifiedLocalEditMap(rawStreamJson, audioFile))
            assertEquals(null, AdCutPlaybackEngine.resolveVerifiedLocalEditMap(audioFile, cachedEditMapJson = rawStreamJson))

            // 2. Partial (isFinal=false) bound JSON MUST be rejected
            val partialBoundJson = AdCutPlan.bindEditMapJsonToFile(partialMap.toJson(), audioFile)
            assertEquals(null, AdCutPlan.extractVerifiedLocalEditMap(partialBoundJson, audioFile))

            // 3. Verified local-bound DB JSON is accepted AND fromEditMapJson reads it transparently
            val localBoundJson = AdCutPlan.bindEditMapJsonToFile(localMap.toJson(), audioFile)
            assertTrue(AdCutPlan.isLocalBoundEditMapJson(localBoundJson))
            assertFalse(AdCutPlan.isLocalBoundEditMapJson(rawStreamJson))
            assertEquals(localMap, AdCutPlaybackEngine.resolveVerifiedLocalEditMap(audioFile, cachedEditMapJson = localBoundJson))
            val parsedPlan = AdCutPlan.fromEditMapJson(localBoundJson, rawDurationMs = 1_000_000L)
            assertEquals(1, parsedPlan.cuts.size)
            assertEquals(90_000L, parsedPlan.totalCutMs)
            assertEquals(910_000L, parsedPlan.programmeDurationMs)

            // 4. Verified .adcut.json sidecar takes priority over cached DB JSON
            val sidecarMap = EditMap.of(listOf(EditMap.Span(10_000_000L, 70_000_000L, "R2", false)))
            sidecar.writeText(AdCutPlan.bindEditMapJsonToFile(sidecarMap.toJson(), audioFile))
            assertEquals(sidecarMap, AdCutPlaybackEngine.resolveVerifiedLocalEditMap(audioFile, cachedEditMapJson = localBoundJson))

            // 5. Replacing audio bytes (different size/mtime) invalidates BOTH old sidecar and old DB cache
            audioFile.writeBytes(ByteArray(8192) { 0x22 })
            assertEquals(null, AdCutPlaybackEngine.resolveVerifiedLocalEditMap(audioFile, cachedEditMapJson = localBoundJson))
        } finally {
            dir.deleteRecursively()
        }
    }
}
