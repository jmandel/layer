package dev.mandel.layer.helm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RoutinePresentationTest {
    private fun makePlan(
        modeJson: String,
        source: String = "src-chat",
        sharedChat: String? = null,
        reason: String? = null,
    ): Plan {
        val spec = JobSpec.parse(
            JSONObject("""{"name":"Hourly ride",$modeJson,"when":{"everySeconds":3600},"ask":{"prompt":"Check"}}"""),
            source = source,
        )
        return Plan("job-1", source, spec, 1, JobState.Active, 3_600_000L, sharedChat = sharedChat, reason = reason)
    }

    @Test
    fun chatDestinationResolvesBoundSourceAndDeletedStates() {
        val thisChat = makePlan(""""threadMode":"THIS_CHAT"""")
        val destThis = thisChat.chatDestination()
        assertEquals(ChatDestination("src-chat", ChatLinkKind.Bound), destThis)
        assertEquals("Open chat", destThis?.actionLabel)

        val sharedWithThread = makePlan(""""threadMode":"SHARED"""", sharedChat = "shared-1")
        val destShared = sharedWithThread.chatDestination()
        assertEquals(ChatDestination("shared-1", ChatLinkKind.Bound), destShared)
        assertEquals("Open chat", destShared?.actionLabel)

        // Reset SHARED before next run falls back to source chat
        val sharedReset = makePlan(""""threadMode":"SHARED"""", sharedChat = null)
        val destReset = sharedReset.chatDestination(knownChats = setOf("src-chat"))
        assertEquals(ChatDestination("src-chat", ChatLinkKind.Source), destReset)
        assertEquals("Open source chat", destReset?.actionLabel)

        // Unknown/deleted source chat hides the button when knownChats is provided
        assertNull(sharedReset.chatDestination(knownChats = setOf("other-chat")))

        // Deleted linked chat suppresses the link entirely
        val deletedLinked = thisChat.copy(reason = "Linked chat deleted")
        assertNull(deletedLinked.chatDestination())

        // NEW_PER_RUN falls back to source chat
        val perRun = makePlan(""""threadMode":"NEW_PER_RUN"""")
        assertEquals(ChatDestination("src-chat", ChatLinkKind.Source), perRun.chatDestination())
    }

    @Test
    fun distinctRecordChatSuppressesDuplicatesOfHeaderDestination() {
        val header = ChatDestination("src-chat", ChatLinkKind.Bound)
        assertNull(distinctRecordChat("src-chat", header))
        assertNull(distinctRecordChat(null, header))
        assertNull(distinctRecordChat("", header))
        assertEquals("other-chat", distinctRecordChat("other-chat", header))
        assertEquals("run-chat", distinctRecordChat("run-chat", null))
    }

    @Test
    fun runLogSummaryAndLabelsAreConsistent() {
        val ok = Record("r1", "job-1", 1, Outcome(ResultKind.Success, "ok"))
        val fail = Record("r2", "job-1", 2, Outcome(ResultKind.Failed, "err"))
        assertEquals("1 run", runLogSummary(listOf(ok)))
        assertEquals("2 runs · 1 failed", runLogSummary(listOf(ok, fail)))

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
        val shared = makePlan(""""threadMode":"SHARED"""").spec
        val perRun = makePlan(""""threadMode":"NEW_PER_RUN"""").spec
        assertEquals("This chat", routineThreadLabel(thisChat, inOriginChat = true))
        assertEquals("Linked chat", routineThreadLabel(thisChat, inOriginChat = false))
        assertEquals("Shared chat", routineThreadLabel(shared))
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
}
