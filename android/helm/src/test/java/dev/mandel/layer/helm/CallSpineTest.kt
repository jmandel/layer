package dev.mandel.layer.helm

import dev.mandel.layer.helm.call.*
import dev.mandel.layer.helm.call.TranscriptSpeaker.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CallSpineTest {
    private val summary = CallSummary("id", "chat", "", "", "", "", emptyList(), DriverConfig.GeminiLive("", ""),
        CallState.ACTIVE, DriverState.READY, CallPhase.HUMAN, AudioControl(), 1000, null, null, 600)

    private fun entry(at: Long, speaker: TranscriptSpeaker, text: String = "Hello", duration: Long = 0,
                      request: String? = null) = TranscriptEntry("$at-$speaker", 0, speaker, text,
        TranscriptStatus.FINAL, at, JSONObject().put("startMs", at).put("endMs", at + duration)
            .put("requestId", request).toString())

    @Test fun liveRailStepsAtBucketBoundariesAndEndedRailUsesExactDuration() {
        for ((duration, bucket) in listOf(19_000L to 60_000L, 60_000L to 60_000L, 60_001L to 120_000L,
            120_001L to 300_000L, 300_001L to 600_000L, 600_001L to 600_001L)) {
            val now = summary.startedAt + duration
            val live = CallSpine(emptyList(), summary, now)
            assertEquals(bucket, live.railTotalMs)
            assertEquals(10_000f / bucket, live.fraction(summary.startedAt + 10_000), 0f)
            val ended = CallSpine(emptyList(), summary.copy(state = CallState.ENDED, endedAt = now), now + 1000)
            assertEquals(duration, ended.railTotalMs)
            assertEquals(1f, ended.fraction(now), 0f)
        }
    }

    @Test fun exactBoundariesAndInlineDividers() {
        for ((ms, kind) in listOf(1199L to GapKind.CRISP, 1200L to GapKind.CRISP, 1999L to GapKind.CRISP,
            2000L to GapKind.PAUSE, 3999L to GapKind.PAUSE, 4000L to GapKind.AWKWARD,
            9999L to GapKind.AWKWARD, 10000L to GapKind.DEAD_AIR)) {
            val map = CallSpine(listOf(entry(1000, REMOTE, duration = 1000), entry(2000 + ms, AGENT)), summary, 2000 + ms)
            assertEquals(kind, map.gaps.single().kind)
            assertEquals(if (ms < 1200) 2 else 3, map.items.size)
            assertEquals(if (kind.dead) 3 else 2, map.size)
            assertEquals(map.items.lastIndex, map.entryAt(map.size - 1))
            assertEquals(map.size - 1, map.turnAt(map.items.lastIndex))
        }
    }

    @Test fun supervisionDoesNotSplitAudibleSilenceAndMilestonesMapToList() {
        val map = CallSpine(listOf(entry(43000, AGENT, duration = 8600), entry(1000, REMOTE, duration = 1000),
            entry(3000, OWNER), entry(4000, SYSTEM), entry(53000, TOOL, "DTMF 1", 500)), summary, 104000)
        assertEquals(listOf(41000L, 1400L, 50500L), map.gaps.map { it.endMs - it.startMs })
        assertEquals(listOf(1, 2, 3, 6), map.magnets)
        assertEquals(listOf(0, 1, 2, 3, 4, 6, 7), map.stops.map { it.itemIndex })
        assertEquals(CallReadout("5 / 7", "0:42 / 1:43", "Agent · 8.6s", 2, 2), map.masthead(4))
        val labels = map.labels(300f, 20f)
        assertTrue(labels.any { it.highlighted && it.text.contains("Dead air") })
        assertTrue(labels.any { it.text == "0:30" })
        assertTrue(labels.zipWithNext().all { (a, b) -> b.y - a.y >= 20f })
    }

    @Test fun lookupUsesPendingTimeAndMatchesOutOfOrderAnswers() {
        val a = entry(3000, TOOL, "ask_helm: A", request = "a")
        val b = entry(4000, TOOL, "ask_helm: B", request = "b")
        val answer = entry(5000, TOOL, "Supervisor answer: B", request = "b")
        val rows = listOf(entry(1000, AGENT, duration = 1000), a, b, answer)
        val map = CallSpine(rows, summary, 17999)
        assertEquals(b.utteranceId, map.answers.keys.single())
        assertEquals(GapKind.LOOKUP, map.gaps.single().kind)
        assertEquals(GapKind.LOOKUP_DEAD_AIR, CallSpine(rows, summary, 18000).gaps.single().kind)
        val fallback = CallSpine(rows + entry(6000, TOOL, "Supervisor answer: A"), summary, 18000)
        assertEquals(6000L, fallback.answers.getValue(a.utteranceId).startMs)
        assertEquals(GapKind.DEAD_AIR, fallback.gaps.single().kind)
        val short = CallSpine(listOf(entry(2000, REMOTE), a), summary, 3100)
        assertTrue(short.items.any { it is CallRow.Gap })
    }

    @Test fun cancelledLookupClosesAndOnlyContinuousSilenceCounts() {
        val ask = entry(2000, TOOL, "ask_helm: A", request = "a")
        val cancel = entry(18000, TOOL, "ask_helm cancelled", request = "a").let {
            it.copy(metaJson = JSONObject(it.metaJson!!).put("kind", "lookup_cancelled").toString())
        }
        val rows = listOf(ask, entry(17000, REMOTE))
        assertEquals(GapKind.LOOKUP, CallSpine(rows, summary, 19000).gaps.single().kind)
        val map = CallSpine(rows + cancel, summary, 19000)
        assertEquals(18000L, map.answers.getValue(ask.utteranceId).startMs)
        assertEquals(GapKind.PAUSE, map.gaps.single().kind)
        assertTrue(map.stops.none { it.dead })
    }

    @Test fun stalledRemotePartialExposesSilenceSinceLastTextChange() {
        val partial = entry(1000, REMOTE, duration = 500).copy(status = TranscriptStatus.PARTIAL)
        val gap = CallSpine(listOf(partial), summary, 11500).gaps.single()
        assertEquals(1500L, gap.startMs)
        assertEquals(GapKind.DEAD_AIR, gap.kind)
    }

    @Test fun overlappingRunsAndOpenPartialsDoNotCreateFalseDeadAir() {
        val rows = listOf(entry(1000, REMOTE, duration = 15000), entry(2000, AGENT, duration = 500),
            entry(17000, AGENT).copy(status = TranscriptStatus.PARTIAL))
        assertEquals(1000L, CallSpine(rows, summary, 40000).gaps.single().let { it.endMs - it.startMs })
        val ended = CallSpine(rows.dropLast(1), summary.copy(state = CallState.ENDED, endedAt = 26000), 99999)
        assertEquals(26000L, ended.gaps.single().endMs)
        assertEquals(GapKind.DEAD_AIR, ended.gaps.single().kind)
        assertTrue(CallSpine(emptyList(), summary, 99999).gaps.isEmpty())
    }

    @Test fun legacyAndMalformedMetadataStayReadable() {
        for (meta in listOf(null, "{}", "{", """{"startMs":1000}""", """{"playedMs":750}""")) {
            val row = CallSpine(listOf(entry(1000, AGENT).copy(metaJson = meta)), summary, 5000).rows.single()
            assertTrue(row.estimated)
            assertTrue(row.duration.startsWith("~"))
            assertTrue(row.endMs > row.startMs)
        }
    }

    @Test fun liveRemoteSpeakingSuppressesFalseTrailingDeadAirUntilTranscriptArrives() {
        val agent = entry(1000, AGENT, duration = 4000)
        // Remote starts speaking at 6500ms; by 18000ms without buffered text yet, no false dead air.
        val live = CallSpine(listOf(agent), summary, 18_000, remoteSpeakingStartMs = 6_500)
        assertEquals(2, live.rows.size)
        assertEquals("Speaking…", live.rows.last().entry.text)
        assertEquals(6_500L, live.rows.last().startMs)
        assertEquals(18_000L, live.rows.last().endMs)
        assertTrue(live.gaps.none { it.kind.dead })
        assertEquals(1_500L, live.gaps.single().let { it.endMs - it.startMs })
        // Once the real remote transcript lands at 6500ms, no duplicate placeholder is shown.
        val landed = CallSpine(listOf(agent, entry(6_500, REMOTE, "Got it", duration = 11_500)),
            summary, 18_000, remoteSpeakingStartMs = 6_500)
        assertEquals(2, landed.rows.size)
        assertEquals("Got it", landed.rows.last().entry.text)
        assertTrue(landed.gaps.none { it.kind.dead })
    }

    @Test fun relativeGrabDetentGearsAndEdgeAdvance() {
        val map = CallSpine((1..21).map { entry(it * 1000L, if (it == 13) OWNER else REMOTE) }, summary, 21000)
        val drag = CallSpineDrag(map, 10, 400f, 200f)
        drag.move(236f, 0f, 10f)
        assertTrue(drag.locked)
        assertEquals(12, drag.turn)
        drag.move(236f, 60f, 0f)
        assertEquals(SpineGear.X4, drag.gear)
        drag.move(236f, 119f, 0f)
        assertEquals(SpineGear.FINE, drag.gear)
        drag.move(236f, 108f, 0f)
        assertEquals(SpineGear.FINE, drag.gear)
        assertEquals(12, drag.turn)
        drag.advance(drag.edge(399f, 400f), 399f)
        assertEquals(13, drag.turn)
        drag.move(399f, 0f, 0f)
        assertEquals(SpineGear.FULL, drag.gear)
    }
}
