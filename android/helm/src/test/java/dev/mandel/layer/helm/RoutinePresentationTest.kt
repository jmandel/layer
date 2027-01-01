package dev.mandel.layer.helm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RoutinePresentationTest {
    private fun makePlan(
        modeJson: String,
        source: String = "src-chat",
        reason: String? = null,
    ): Plan {
        val spec = JobSpec.parse(
            JSONObject("""{"name":"Hourly ride",$modeJson,"when":{"everySeconds":3600},"ask":{"prompt":"Check"}}"""),
            source = source,
        )
        return Plan("job-1", source, spec, 1, JobState.Active, 3_600_000L, reason = reason)
    }

    @Test
    fun chatDestinationResolvesBoundSourceAndDeletedStates() {
        val thisChat = makePlan(""""threadMode":"THIS_CHAT"""")
        val destThis = thisChat.chatDestination()
        assertEquals(ChatDestination("src-chat", ChatLinkKind.Bound), destThis)
        assertEquals("Open chat", destThis?.actionLabel)

        assertNull(thisChat.chatDestination(knownChats = setOf("other-chat")))

        // Deleted linked chat suppresses the link entirely
        val deletedLinked = thisChat.copy(reason = "Linked chat deleted")
        assertNull(deletedLinked.chatDestination())

        // NEW_CHAT falls back to source chat
        val perRun = makePlan(""""threadMode":"NEW_CHAT"""")
        assertEquals(ChatDestination("src-chat", ChatLinkKind.Source), perRun.chatDestination())
    }

    @Test
    fun runLogSummaryAndLabelsAreConsistent() {
        val ok = Record("r1", "job-1", 1, Outcome(ResultKind.Success, "ok"))
        val fail = Record("r2", "job-1", 2, Outcome(ResultKind.Failed, "err"))
        fun summary(triggers: List<Occurrence>, records: List<Record>) = runLogSummary(routineRuns(triggers, records))
        assertEquals("1 run", summary(emptyList(), listOf(ok)))
        assertEquals("2 runs · 1 failed", summary(emptyList(), listOf(ok, fail)))
        // A trigger and its record are one run, and a failure stays one once it's dismissed.
        assertEquals("3 runs · 1 failed", summary(
            listOf(trigger("r2", 2, TriggerState.Dismissed), trigger("r3", 3, TriggerState.Resolved)), listOf(ok, fail)))

        assertEquals("Needs you", triggerStateLabel(TriggerState.NeedsOwner))
        assertEquals("Checking", triggerStateLabel(TriggerState.Triaging))
        assertEquals("Resolved", triggerStateLabel(TriggerState.Resolved))

        assertEquals("Needs you", triggerEventLabel("NeedsOwner"))
        assertEquals("Checking", triggerEventLabel("Triaging"))
        assertEquals("Handed to agent", triggerEventLabel("Escalated"))
        assertEquals("Resolved", triggerEventLabel("Resolved"))

        assertEquals("Review chat settings", friendlyRoutineReason("Review conversation mode"))
        assertEquals("Linked chat deleted", friendlyRoutineReason("Linked chat deleted"))

        val thisChat = makePlan(""""threadMode":"THIS_CHAT"""").spec
        val perRun = makePlan(""""threadMode":"NEW_CHAT"""").spec
        assertEquals("This chat", routineThreadLabel(thisChat, inOriginChat = true))
        assertEquals("Linked chat", routineThreadLabel(thisChat, inOriginChat = false))
        assertEquals("New chat per run", routineThreadLabel(perRun))
    }

    @Test
    fun extractTriggerFindingsFormatsStructuredPayloadsAndUntruncatedSummary() {
        val longOutcome = "Status updated across checkpoints: " + "verified ".repeat(30)
        val events = listOf(
            TriggerEvent(1, 1000L, "System", "Triggered", """{"scheduled":1000}""", "r1"),
            TriggerEvent(2, 2000L, "Agent", "Update", """{"finding":"Checked portal","etaMinutes":12}""", "r1"),
            TriggerEvent(3, 3000L, "Agent", "Resolved", JSONObject().put("outcome", longOutcome).put("pickup_time", "12:45 PM").toString(), "r1"),
        )
        val findings = extractTriggerFindings(events)
        assertEquals(2, findings.size)
        assertEquals("Checked portal", findings[0].headline)
        assertEquals(listOf("Eta minutes" to "12"), findings[0].fields)
        assertEquals(longOutcome.trim(), findings[1].headline)
        assertEquals(listOf("Pickup time" to "12:45 PM"), findings[1].fields)

        val occ = Occurrence("o1", "job-1", 1, "s1", 1000L, 3000L, TriggerState.Resolved, "c1", 3, "Watch", summary = longOutcome.take(180))
        assertEquals(longOutcome.trim(), triggerFullSummary(occ, events))
        assertEquals("Pickup time", humanizeFieldKey("pickup_time"))
        assertEquals("Estimated dropoff", humanizeFieldKey("estimatedDropoff"))
    }

    private fun trigger(id: String, at: Long, state: TriggerState, summary: String = "", job: String = "job-1") =
        Occurrence(id, job, 1, id, at, at, state, null, 1, "Hourly ride", summary = summary)

    @Test
    fun repeatedFailuresAreOneRowUntilSomethingElseHappens() {
        val all = listOf(
            trigger("e", 5, TriggerState.Failed, "Timed out"), trigger("d", 4, TriggerState.Failed, "Timed out"),
            trigger("other", 4, TriggerState.Failed, "Timed out", job = "job-2"),
            trigger("c", 3, TriggerState.Resolved, "Fine"), trigger("b", 2, TriggerState.Failed, "Timed out"),
            trigger("a", 1, TriggerState.NeedsOwner, "Which one?"),
        )
        val rows = joinFailures(all.filter { it.state.attention }, all)
        assertEquals(listOf(listOf("e", "d"), listOf("other"), listOf("b"), listOf("a")), rows.map { row -> row.runs.map { it.id } })
        assertEquals(listOf(listOf("a")), joinFailures(listOf(all.last()), emptyList()).map { row -> row.runs.map { it.id } })
    }

    @Test
    fun aRunAndItsTriggerAreOneLineWithTheOutcomeFirst() {
        val triggers = listOf(trigger("r3", 30, TriggerState.Failed), trigger("r2", 20, TriggerState.Resolved, "Two rides found"))
        val records = listOf(
            Record("r3", "job-1", 29, Outcome(ResultKind.Failed, "Timed out\nstack")),
            Record("r2", "job-1", 19, Outcome(ResultKind.Success, "ok")),
            Record("r1", "job-1", 10, Outcome(ResultKind.Success, "")),
        )
        val runs = routineTimeline(triggers, records)
        assertEquals(listOf("Timed out", "Two rides found", "Done"), runs.map { it.latest.outcome })
        assertEquals(listOf("Failed", "", ""), runs.map { it.latest.state })
        assertEquals(records[0], runs[0].latest.record)
        val twice = routineTimeline(emptyList(), listOf(records[0], records[0].copy(id = "r0", at = 5)))
        assertEquals(2, twice.single().count)
        assertEquals("Failed: Timed out", runs[0].latest.line)
        assertEquals("Done", runs[2].latest.line)
        assertEquals("job-1" to "Routine", runs[2].latest.job to runs[2].latest.name)
    }

    private val utc = java.time.ZoneId.of("UTC")
    private val noon = java.time.Instant.parse("2027-03-10T12:00:00Z").toEpochMilli()

    private fun inEnglish(block: () -> Unit) {
        val before = java.util.Locale.getDefault()
        java.util.Locale.setDefault(java.util.Locale.US)
        try { block() } finally { java.util.Locale.setDefault(before) }
    }

    @Test
    fun anActiveRoutineSaysWhenItRunsNextAndWhatCameOfItLast() = inEnglish {
        val p = makePlan(""""threadMode":"NEW_CHAT"""").copy(next = noon + HOUR)
        val last = routineRuns(listOf(trigger("t", noon - HOUR, TriggerState.Resolved, "Two rides found")), emptyList()).single()
        assertEquals("Next 13:00 · Two rides found", activeLine(p, last, noon, utc, true))
        assertEquals("Next 13:00", activeLine(p, null, noon, utc, true))
        assertEquals("Next tomorrow 12:00", activeLine(p.copy(next = noon + 24 * HOUR), null, noon, utc, true))
        val listening = p.copy(next = 7, spec = JobSpec.parse(
            JSONObject("""{"name":"Ship","trigger":{"notification":{"packageName":"com.example.shop"}},"ask":{"prompt":"Check"}}"""), source = "src-chat"))
        assertNull(listening.nextDue)
        assertEquals("On notification · Two rides found", activeLine(listening, last, noon, utc, true))
    }

    @Test
    fun whatNoLongerRunsSaysWhyOrSinceWhen() = inEnglish {
        val p = makePlan(""""threadMode":"NEW_CHAT"""").copy(state = JobState.Paused)
        assertEquals("Paused · Every hour", planStatus(p, null, true))
        assertEquals("Paused after 3 failures", planStatus(p.copy(failures = 3), null, true))
        assertEquals("Review chat settings", planStatus(p.copy(reason = "Review conversation mode"), null, true))
        assertEquals("Timed out", planStatus(p, Attention(p.id, "src-chat", "Timed out"), true))
        val ended = p.copy(state = JobState.Finished)
        val last = routineRuns(listOf(trigger("t", noon - 24 * HOUR, TriggerState.Dismissed, "Timed out")), emptyList()).single()
        assertEquals("Ended yesterday · Dismissed: Timed out", endedLine(ended, last, noon, utc, true))
        assertEquals("Ended · Stopped by owner", endedLine(ended.copy(reason = OWNER_STOPPED), null, noon, utc, true))
    }
}
