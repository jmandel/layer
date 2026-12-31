package dev.mandel.layer.pods.ui

import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeAiScore
import dev.mandel.layer.pods.model.EpisodeTranscriptUi
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.PredictedEpisode
import dev.mandel.layer.pods.model.TranscriptDisplayCue
import dev.mandel.layer.pods.model.TranscriptGap
import dev.mandel.layer.pods.model.TranscriptLayerReadiness
import dev.mandel.layer.pods.model.TranscriptParagraph
import dev.mandel.layer.pods.model.TranscriptProvenance
import dev.mandel.layer.pods.model.TranscriptSource
import dev.mandel.layer.pods.model.TranscriptStatus
import dev.mandel.layer.pods.model.TranscriptThermalBanner
import dev.mandel.layer.pods.model.TranscriptTimelineItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhaseTwoFormatTest {
    private fun t(
        status: TranscriptStatus = TranscriptStatus.NONE,
        readiness: TranscriptLayerReadiness = TranscriptLayerReadiness.LAYER_MISSING,
        sources: List<TranscriptSource> = emptyList(),
        thermal: TranscriptThermalBanner = TranscriptThermalBanner.NONE,
        provenance: TranscriptProvenance? = null,
        timed: Boolean = true,
    ) = EpisodeTranscriptUi(
        feedId = "f", epId = "e", status = status, layerReadiness = readiness, sources = sources,
        thermal = thermal, provenance = provenance, timed = timed,
    )

    private val publisher = listOf(TranscriptSource(url = "https://example.com/t.vtt", mime = "text/vtt"))

    // ---- transcript phases ----

    @Test fun standaloneWithoutPublisherIsQuietlyUnavailable() {
        assertEquals(TranscriptPhase.UNAVAILABLE, Fmt.transcriptPhase(t(), audioOnPhone = true))
    }

    @Test fun publisherTranscriptIsOfferedEvenWithoutLayer() {
        assertEquals(TranscriptPhase.OFFER_PUBLISHER, Fmt.transcriptPhase(t(sources = publisher), audioOnPhone = false))
    }

    @Test fun readyModelOffersOnDeviceOrDownloadByAudioPresence() {
        val ready = t(readiness = TranscriptLayerReadiness.READY)
        assertEquals(TranscriptPhase.OFFER_ON_DEVICE, Fmt.transcriptPhase(ready, audioOnPhone = true))
        assertEquals(TranscriptPhase.OFFER_DOWNLOAD, Fmt.transcriptPhase(ready, audioOnPhone = false))
    }

    @Test fun layerReadinessStatesMapOneToOne() {
        assertEquals(TranscriptPhase.ACCESS_REQUIRED, Fmt.transcriptPhase(t(readiness = TranscriptLayerReadiness.ACCESS_REQUIRED), true))
        assertEquals(TranscriptPhase.MODEL_MISSING, Fmt.transcriptPhase(t(readiness = TranscriptLayerReadiness.MODEL_MISSING), true))
        assertEquals(TranscriptPhase.MODEL_DOWNLOADING, Fmt.transcriptPhase(t(readiness = TranscriptLayerReadiness.MODEL_DOWNLOADING), true))
        assertEquals(TranscriptPhase.UNSUPPORTED, Fmt.transcriptPhase(t(readiness = TranscriptLayerReadiness.UNSUPPORTED), true))
    }

    @Test fun cancelledFallsBackToTheOffer() {
        assertEquals(TranscriptPhase.OFFER_PUBLISHER, Fmt.transcriptPhase(t(status = TranscriptStatus.CANCELLED, sources = publisher), true))
    }

    @Test fun activeStatesAndThermalPause() {
        assertEquals(TranscriptPhase.RUNNING, Fmt.transcriptPhase(t(status = TranscriptStatus.RUNNING), true))
        assertEquals(TranscriptPhase.RUNNING, Fmt.transcriptPhase(t(status = TranscriptStatus.RUNNING, thermal = TranscriptThermalBanner.REDUCED), true))
        assertEquals(TranscriptPhase.THERMAL_PAUSED, Fmt.transcriptPhase(t(status = TranscriptStatus.RUNNING, thermal = TranscriptThermalBanner.PAUSED), true))
        assertEquals(TranscriptPhase.THERMAL_PAUSED, Fmt.transcriptPhase(t(status = TranscriptStatus.QUEUED, thermal = TranscriptThermalBanner.CRITICAL), true))
        assertEquals(TranscriptPhase.DOWNLOADING_AUDIO, Fmt.transcriptPhase(t(status = TranscriptStatus.WAITING_AUDIO), true))
        assertEquals(TranscriptPhase.FETCHING, Fmt.transcriptPhase(t(status = TranscriptStatus.FETCHING), true))
        assertEquals(TranscriptPhase.PAUSED, Fmt.transcriptPhase(t(status = TranscriptStatus.PAUSED), true))
        assertEquals(TranscriptPhase.FAILED, Fmt.transcriptPhase(t(status = TranscriptStatus.FAILED), true))
        assertEquals(TranscriptPhase.READY, Fmt.transcriptPhase(t(status = TranscriptStatus.READY), true))
    }

    @Test fun provenanceLabels() {
        assertEquals("On-device · Parakeet", Fmt.transcriptProvenance(t(provenance = TranscriptProvenance.ON_DEVICE)))
        assertEquals(
            "On-device · Parakeet v3",
            Fmt.transcriptProvenance(t(provenance = TranscriptProvenance.ON_DEVICE).copy(modelId = "parakeet-tdt-0.6b-v3-tpu")),
        )
        assertEquals(
            "On-device · Parakeet 110M",
            Fmt.transcriptProvenance(t(provenance = TranscriptProvenance.ON_DEVICE).copy(modelId = "parakeet-tdt-ctc-110m-en-int8")),
        )
        assertEquals(
            "On-device · SenseVoice",
            Fmt.transcriptProvenance(t(provenance = TranscriptProvenance.ON_DEVICE).copy(modelId = "sense-voice-small-int8")),
        )
        assertEquals(
            "On-device · Parakeet 0.6B",
            Fmt.transcriptProvenance(t(provenance = TranscriptProvenance.ON_DEVICE).copy(modelId = "parakeet-tdt-0.6b-v2-int8")),
        )
        assertEquals("Publisher transcript", Fmt.transcriptProvenance(t(provenance = TranscriptProvenance.PUBLISHER)))
        assertEquals("Publisher · Text only", Fmt.transcriptProvenance(t(provenance = TranscriptProvenance.PUBLISHER, timed = false)))
    }

    // ---- measured progress ----

    @Test fun coverageIsMeasuredNeverFaked() {
        assertEquals("12:30 of 58:10 · 21%", Fmt.transcriptCoverage(750_000L, 3_490_000L, null))
        assertEquals("12:30 transcribed", Fmt.transcriptCoverage(750_000L, null, null))
        assertEquals("Starting…", Fmt.transcriptCoverage(0L, null, null))
    }

    @Test fun etaUnderAMinuteRoundsToFiveSeconds() {
        assertEquals("Finishing…", Fmt.eta(-1L))
        assertEquals("Finishing…", Fmt.eta(0L))
        assertEquals("<10 sec left", Fmt.eta(1L))
        assertEquals("<10 sec left", Fmt.eta(9_999L))
        assertEquals("~10 sec left", Fmt.eta(10_000L))
        assertEquals("~10 sec left", Fmt.eta(12_499L))
        assertEquals("~15 sec left", Fmt.eta(12_500L))
        assertEquals("~45 sec left", Fmt.eta(45_000L))
        assertEquals("~55 sec left", Fmt.eta(57_499L))
    }

    @Test fun etaCarriesIntoMinutesNeverSixtySeconds() {
        assertEquals("~1 min left", Fmt.eta(57_500L))
        assertEquals("~1 min left", Fmt.eta(59_999L))
        assertEquals("~1 min left", Fmt.eta(60_000L))
        assertEquals("~1 min left", Fmt.eta(89_999L))
        assertEquals("~2 min left", Fmt.eta(90_000L))
        assertEquals("~2 min left", Fmt.eta(120_000L))
        assertEquals("~59 min left", Fmt.eta(59 * 60_000L + 29_999L))
    }

    @Test fun etaCarriesIntoHoursNeverSixtyMinutes() {
        val min = 60_000L
        assertEquals("~1 h left", Fmt.eta(59 * min + 30_000L))
        assertEquals("~1 h left", Fmt.eta(60 * min))
        assertEquals("~1 h left", Fmt.eta(62 * min))
        assertEquals("~1 h 5 min left", Fmt.eta(63 * min))
        assertEquals("~1 h 55 min left", Fmt.eta(117 * min))
        assertEquals("~2 h left", Fmt.eta(118 * min))
        assertEquals("~10 h 30 min left", Fmt.eta(630 * min))
    }

    @Test fun runningNoteGivesTimeLeftOnlyOnceMeasured() {
        val running = t(status = TranscriptStatus.RUNNING).copy(durationMs = 1_820_000L)
        assertEquals("Estimating time left…", Fmt.transcriptRunningNote(running))
        assertEquals("~2 min left", Fmt.transcriptRunningNote(running.copy(coveredMs = 60_000L, estimatedRemainingMs = 125_000L)))
        assertEquals("Finishing…", Fmt.transcriptRunningNote(running.copy(coveredMs = 1_820_000L, estimatedRemainingMs = 0L)))
    }

    @Test fun runningNotePromisesNoEstimateWhenLengthIsUnknown() {
        val running = t(status = TranscriptStatus.RUNNING)
        assertNull(Fmt.transcriptRunningNote(running))
        assertNull(Fmt.transcriptRunningNote(running.copy(durationMs = 0L, realtimeFactor = 8.5f)))
    }

    @Test fun runningNoteExplainsAWarmPhoneAndKeepsTheEta() {
        val warm = t(status = TranscriptStatus.RUNNING, thermal = TranscriptThermalBanner.REDUCED)
        assertEquals("Going slower to stay cool", Fmt.transcriptRunningNote(warm))
        assertEquals("Going slower to stay cool", Fmt.transcriptRunningNote(warm.copy(durationMs = 1_820_000L)))
        assertEquals(
            "~4 min left · Going slower to stay cool",
            Fmt.transcriptRunningNote(warm.copy(durationMs = 1_820_000L, estimatedRemainingMs = 240_000L)),
        )
    }

    @Test fun audioDownloadFigures() {
        assertEquals("23 MB of 54 MB · 43%", Fmt.audioDownload(23L * 1024 * 1024, 54L * 1024 * 1024, null))
        assertEquals("23 MB downloaded", Fmt.audioDownload(23L * 1024 * 1024, 0L, null))
        assertEquals("Starting · 54 MB", Fmt.audioDownload(0L, 54L * 1024 * 1024, null))
    }

    @Test fun gapAndQueueWords() {
        assertEquals("Not transcribed yet · 12:30–18:45", Fmt.gapLabel(TranscriptGap(0, 0, 750_000L, 1_125_000L)))
        assertEquals("Queued · 2 episodes ahead", Fmt.queued(2))
        assertEquals("Queued · starting soon", Fmt.queued(null))
    }

    // ---- plain-English errors (§6) ----

    @Test fun rawErrorsNeverReachTheScreen() {
        val fallback = "Transcription stopped unexpectedly. What's already transcribed is kept."
        assertEquals(fallback, Fmt.transcriptError("java.io.IOException: ENOSPC (No space left on device)"))
        assertEquals(fallback, Fmt.transcriptError("android.os.DeadObjectException\n\tat android.os.BinderProxy.transact"))
        assertEquals(fallback, Fmt.transcriptError(null))
        assertEquals("Couldn't open downloaded audio file.", Fmt.transcriptError("Couldn't open downloaded audio file."))
    }

    @Test fun autoTranscribeHintExplainsBlockingCalmly() {
        assertTrue(Fmt.autoTranscribeHint(false, "Layer is missing").startsWith("Prepare transcripts"))
        assertEquals("Download English transcription in Layer.", Fmt.autoTranscribeHint(true, "Download English transcription in Layer."))
        assertFalse(Fmt.autoTranscribeHint(true, "kotlin.IllegalStateException: boom").contains("Exception"))
    }

    // ---- quotes ----

    @Test fun quoteSpanCoversOnlyTheSelectedCues() {
        val p = TranscriptParagraph(
            id = "p", rawStartMs = 1_000, rawEndMs = 9_000, displayStartMs = 500, speaker = null,
            cues = listOf(
                TranscriptDisplayCue(1_000, 0, 1_000, 3_000, 500, "Hello there.", 0, 12),
                TranscriptDisplayCue(3_000, 1, 3_000, 6_000, 2_500, "General idea.", 13, 26),
                TranscriptDisplayCue(6_000, 2, 6_000, 9_000, 5_500, "Last bit.", 27, 36),
            ),
            text = "Hello there. General idea. Last bit.",
        )
        assertEquals(QuoteSpan(3_000, 6_000, 2_500), Fmt.quoteSpan(p, "idea"))
        assertEquals(QuoteSpan(3_000, 9_000, 2_500), Fmt.quoteSpan(p, " General idea. Last "))
        assertEquals(QuoteSpan(1_000, 9_000, 500), Fmt.quoteSpan(p, "not in here"))
    }

    // ---- full transcript copy ----

    private fun para(text: String, displayMs: Long? = null, speaker: String? = null, rawMs: Long? = displayMs) =
        TranscriptTimelineItem.Paragraph(TranscriptParagraph("p-$text", rawMs, null, displayMs, speaker, emptyList(), text))

    @Test fun fullTranscriptSeparatesPlainParagraphsWithBlankLines() {
        assertEquals("First.\n\nSecond.", Fmt.fullTranscript(null, null, listOf(para("First."), para("Second."))))
    }

    @Test fun fullTranscriptPrefixesTimesAndSpeakersWhenKnown() {
        assertEquals(
            "Pilot\nSystems Show\n\n[0:00] Ann: Welcome.\n\n[12:34] Thanks.\n\nBo: Bye.\n\n[1:02:03] End.",
            Fmt.fullTranscript(
                "Pilot", "Systems Show",
                listOf(para("Welcome.", 0L, "Ann"), para("Thanks.", 754_000L), para("Bye.", speaker = "Bo"), para("End.", 3_723_000L)),
            ),
        )
    }

    @Test fun fullTranscriptPrefersProgrammeTimeAndFallsBackToRaw() {
        assertEquals("[0:05] A", Fmt.fullTranscript(null, null, listOf(para("A", displayMs = 5_000L, rawMs = 65_000L))))
        assertEquals("[1:05] A", Fmt.fullTranscript(null, null, listOf(para("A", displayMs = null, rawMs = 65_000L))))
    }

    @Test fun fullTranscriptOmitsTimesWhenUntimed() {
        assertEquals("Ann: Hi.", Fmt.fullTranscript("", "", listOf(para("Hi.", 5_000L, "Ann")), timed = false))
    }

    @Test fun fullTranscriptHeaderUsesOnlyTheTitlesPresent() {
        val items = listOf(para("Hi."))
        assertEquals("Pilot\n\nHi.", Fmt.fullTranscript(" Pilot ", "  ", items))
        assertEquals("Systems Show\n\nHi.", Fmt.fullTranscript(null, "Systems\nShow", items))
    }

    @Test fun fullTranscriptTidiesWhitespaceAndSkipsBlankParagraphs() {
        assertEquals(
            "One two three.\n\nFour.",
            Fmt.fullTranscript(null, null, listOf(para("  One\n two \t three. "), para(" \n "), para("Four.", speaker = "  "))),
        )
    }

    @Test fun fullTranscriptIsEmptyWithoutAnyText() {
        val gap = TranscriptTimelineItem.Gap(TranscriptGap(0, 10_000, 0, 10_000))
        assertEquals("", Fmt.fullTranscript("Pilot", "Systems Show", emptyList()))
        assertEquals("", Fmt.fullTranscript("Pilot", "Systems Show", listOf(para("  "), gap)))
    }

    @Test fun fullTranscriptMarksPartsNotTranscribedYet() {
        val gap = TranscriptTimelineItem.Gap(TranscriptGap(0, 0, 750_000L, 1_125_000L))
        assertEquals(
            "[0:00] A\n\n[Not transcribed yet · 12:30–18:45]\n\n[18:45] B",
            Fmt.fullTranscript(null, null, listOf(para("A", 0L), gap, para("B", 1_125_000L))),
        )
    }

    @Test fun timelineIndexSkipsGaps() {
        val para = { id: String -> TranscriptTimelineItem.Paragraph(TranscriptParagraph(id, 0, 0, 0, null, emptyList(), id)) }
        val items = listOf(para("a"), TranscriptTimelineItem.Gap(TranscriptGap(0, 10_000, 0, 10_000)), para("b"))
        val (pOfItem, itemOfP) = timelineIndex(items)
        assertEquals(listOf(0, -1, 1), pOfItem.toList())
        assertEquals(listOf(0, 2), itemOfP.toList())
    }

    // ---- show filters ----

    private fun ep(id: String, played: Boolean = false, pos: Long = 0L, dl: DownloadState = DownloadState.NONE) =
        Episode(id = id, feedId = "f", mediaUrl = "u", title = id, durationMs = 3_600_000L, positionMs = pos, played = played, downloadState = dl)

    private val eps = listOf(
        ep("new"),
        ep("newDl", dl = DownloadState.DOWNLOADED),
        ep("started", pos = 600_000L),
        ep("startedDl", pos = 600_000L, dl = DownloadState.DOWNLOADED),
        ep("credits", pos = 3_590_000L),
        ep("done", played = true),
        ep("doneDl", played = true, dl = DownloadState.DOWNLOADED),
    )

    private fun ids(f: Set<EpisodeFilter>) = Fmt.filterEpisodes(eps, f).map { it.id }

    @Test fun statusFiltersWidenEachOther() {
        assertEquals(eps.map { it.id }, ids(emptySet()))
        assertEquals(listOf("new", "newDl"), ids(setOf(EpisodeFilter.UNPLAYED)))
        assertEquals(listOf("started", "startedDl", "credits"), ids(setOf(EpisodeFilter.IN_PROGRESS)))
        assertEquals(listOf("new", "newDl", "done", "doneDl"), ids(setOf(EpisodeFilter.UNPLAYED, EpisodeFilter.PLAYED)))
    }

    @Test fun downloadedNarrowsAnyStatus() {
        assertEquals(listOf("newDl", "startedDl", "doneDl"), ids(setOf(EpisodeFilter.DOWNLOADED)))
        assertEquals(listOf("newDl"), ids(setOf(EpisodeFilter.UNPLAYED, EpisodeFilter.DOWNLOADED)))
        assertEquals(listOf("startedDl"), ids(setOf(EpisodeFilter.IN_PROGRESS, EpisodeFilter.DOWNLOADED)))
    }

    @Test fun filterWords() {
        assertEquals("Unplayed · Downloaded · 1 episode", Fmt.filterSummary(setOf(EpisodeFilter.DOWNLOADED, EpisodeFilter.UNPLAYED), 1))
        assertEquals("In progress · 12 episodes", Fmt.filterSummary(setOf(EpisodeFilter.IN_PROGRESS), 12))
        assertEquals("Starred · Unplayed · Downloaded · 3 episodes", Fmt.filterSummary(setOf(EpisodeFilter.DOWNLOADED, EpisodeFilter.UNPLAYED, EpisodeFilter.STARRED), 3))
        assertEquals("starred", Fmt.filterPhrase(setOf(EpisodeFilter.STARRED)))
        assertEquals("starred downloaded unplayed", Fmt.filterPhrase(setOf(EpisodeFilter.UNPLAYED, EpisodeFilter.DOWNLOADED, EpisodeFilter.STARRED)))
        assertEquals("downloaded unplayed or played", Fmt.filterPhrase(setOf(EpisodeFilter.PLAYED, EpisodeFilter.DOWNLOADED, EpisodeFilter.UNPLAYED)))
    }

    // ---- For You & taste ----

    private val feed = Feed(id = "f", url = "u", title = "Systems Show")

    @Test fun predictionReasonPrefersAiRationaleInOneLine() {
        val base = PredictedEpisode(episode = ep("x"), feed = feed, score = 1f, reason = "You finish most episodes")
        assertEquals(PredictionReason("You finish most episodes", "Systems Show"), Fmt.predictionReason(base))
        val cloud = base.copy(aiRationale = "Matches your systems interests.", aiSource = EpisodeAiScore.SOURCE_CLOUD)
        assertEquals("AI · Matches your systems interests · Systems Show", Fmt.predictionReason(cloud).plain)
        val local = base.copy(aiRationale = "Deep dive on databases", aiSource = EpisodeAiScore.SOURCE_LOCAL)
        assertEquals("On device", Fmt.predictionReason(local).lead)
        val blank = base.copy(reason = "")
        assertEquals("Systems Show", Fmt.predictionReason(blank).plain)
    }

    @Test fun tasteBudgetAndUpdatedWords() {
        assertEquals(5, Fmt.utf8Bytes("ab", "é!"))
        val now = 1_000_000_000_000L
        assertEquals("Not set up yet", Fmt.tasteUpdated(0L, now))
        assertEquals("Updated just now", Fmt.tasteUpdated(now - 5_000L, now))
        assertEquals("Updated 3 h ago", Fmt.tasteUpdated(now - 3 * 3_600_000L, now))
    }

    @Test fun starsIntersectWithStatusAndDownloaded() {
        val star = ep("star", played = true, dl = DownloadState.DOWNLOADED).copy(starred = true)
        val items = listOf(star, star.copy(starred = false), star.copy(played = false), star.copy(downloadState = DownloadState.NONE))
        assertEquals(listOf(star), Fmt.filterEpisodes(items, setOf(EpisodeFilter.STARRED, EpisodeFilter.PLAYED, EpisodeFilter.DOWNLOADED)))
    }
}
