package dev.mandel.layer.helm

import dev.mandel.layer.helm.call.AudioControl
import dev.mandel.layer.helm.call.CallPhase
import dev.mandel.layer.helm.call.CallState
import dev.mandel.layer.helm.call.CallSummary
import dev.mandel.layer.helm.call.DriverConfig
import dev.mandel.layer.helm.call.DriverState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
class PresenceTest {
    private val zone = ZoneId.of("UTC")
    private val now = Instant.parse("2026-12-26T18:00:00Z").toEpochMilli()
    private val head = Head("a", "Travel", "Booked for May 3", now)
    private val unread = head.copy(answeredAt = 20, seenAt = 10)
    private val run = Run("a", now - 2 * 60_000, "Reading the page", statusAt = 0)
    private val plan = Plan("job", "a", spec("""{"everySeconds":3600}""").copy(chatId = "a"), 1, JobState.Active, now + 75 * 60_000)
    private val watch = WatchView("a", "w", "Flights", WatchTrigger.Poll(30), "", now + HOUR)
    private val trigger = Occurrence("t", "job", 1, "slot", 0, 1, TriggerState.NeedsOwner, "a", 1, "Flights")
    private val issue = Attention("i", "a", "Timed out")

    /** Through the same facts Home has. */
    private fun of(
        head: Head = this.head, run: Run? = null, jobs: JobList = JobList(), watches: List<WatchView> = emptyList(),
        calls: List<CallSummary> = emptyList(), tasks: List<LinuxTask> = emptyList(), ports: List<Int> = emptyList(), open: Boolean = false,
    ): ChatPresence {
        val live = chatLiveStates(listOf(head), listOfNotNull(run?.runFact()), emptyList(),
            ports.map { PreviewFact("p$it", "a", it, "", now) }, watches.map { it.watchFact() }, jobs, tasks, calls)
        return chatPresence(head, live["a"], run, jobs, watches, calls, now, open, zone, is24Hour = true)
    }

    @Test fun theFirstThatHoldsWins() {
        assertEquals(listOf("NeedsYou", "Failed", "Running", "Unread", "Armed", "Idle"), Presence.entries.map { it.name })
        assertEquals(Presence.entries.size, Presence.entries.map { it.spoken }.filter { it.isNotBlank() }.distinct().size)
        val jobs = JobList(plans = listOf(plan), triggers = listOf(trigger), issues = listOf(issue))
        // Everything at once, then without the first each time.
        assertEquals(Presence.NeedsYou, of(unread, run, jobs).presence)
        val failed = jobs.copy(triggers = emptyList())
        assertEquals(ChatPresence(Presence.Failed, "Timed out"), of(unread, run, failed))
        val fine = failed.copy(issues = emptyList())
        assertEquals(ChatPresence(Presence.Running, "Reading the page · 2m"), of(unread, run, fine))
        assertEquals(ChatPresence(Presence.Unread, "Booked for May 3"), of(unread, null, fine))
        assertEquals(ChatPresence(Presence.Armed, "Next 19:15"), of(head, null, fine))
        assertEquals(ChatPresence(Presence.Idle, "Booked for May 3"), of())
    }

    @Test fun whatNeedsTheOwnerIsNotWhatFailed() {
        assertEquals(ChatPresence(Presence.NeedsYou, "Which airport?"),
            of(head.copy(summary = "Question · Which airport?", hasPendingQuestion = true)))
        assertEquals("Needs your decision", of(jobs = JobList(triggers = listOf(trigger))).summary)
        assertEquals("Fare or time?", of(jobs = JobList(triggers = listOf(trigger.copy(summary = "Fare or time?")))).summary)
        assertEquals(ChatPresence(Presence.Failed, "Routine failed"),
            of(jobs = JobList(triggers = listOf(trigger.copy(state = TriggerState.Failed)))))
        assertEquals("Review routine · ${plan.spec.name}", of(jobs = JobList(pending = listOf(Proposal("t", "add", plan)))).summary)
        assertEquals(ChatPresence(Presence.NeedsYou, "Flights · Update ready"), of(watches = listOf(watch.copy(pending = 1))))
        assertEquals(ChatPresence(Presence.NeedsYou, "Flights · Watch expired"),
            of(watches = listOf(watch.copy(status = WatchStatus.Expired, repeat = true))))
        val handed = run.copy(ownership = ScreenOwnership.OnPhone("t", 1, "app"), appLabel = "Maps")
        assertEquals(ChatPresence(Presence.NeedsYou, "Waiting for you in Maps"), of(run = handed))
        assertEquals(Presence.Running, of(run = run.copy(ownership = ScreenOwnership.OpeningOnPhone("t", "app"))).presence)
        val asked = head.copy(summary = "Question · Old", hasPendingQuestion = true, archivedAt = 5)
        assertEquals(Presence.Idle, of(asked).presence)
    }

    @Test fun callsAndTasksCountAsRunning() {
        val call = CallSummary("c", "a", "+1", "+1", "Cedar Dental", "Book", emptyList(), DriverConfig.Script(), CallState.AWAITING_OWNER,
            DriverState.IDLE, CallPhase.HUMAN, AudioControl(), now - 3 * 60_000, null, null, 600)
        assertEquals(ChatPresence(Presence.NeedsYou, "Approve call · Cedar Dental"), of(calls = listOf(call)))
        assertEquals(ChatPresence(Presence.Running, "On call · Cedar Dental · 3m"), of(run = run, calls = listOf(call.copy(state = CallState.ACTIVE, startedAt = now - 9 * 60_000, connectedAt = now - 3 * 60_000))))
        assertEquals(Presence.Idle, of(calls = listOf(call.copy(state = CallState.ENDED))).presence)
        assertEquals(ChatPresence(Presence.Running, "1 task running"), of(tasks = listOf(LinuxTask("t-1", "a", "Build", 0, 100))))
        assertEquals(ChatPresence(Presence.Idle, "Live on :8138 · Booked for May 3"), of(ports = listOf(8138)))
    }

    @Test fun unreadEndsWhenItsSeenOrInFrontOfTheOwner() {
        assertTrue(unread.unread)
        assertEquals(Presence.Unread, of(unread).presence)
        assertEquals(Presence.Idle, of(unread, open = true).presence)
        assertEquals(Presence.Idle, of(unread.copy(seenAt = 20)).presence)
        assertEquals(Presence.Unread, of(unread.copy(seenAt = 20, answeredAt = 30)).presence)
        assertFalse(head.unread)
    }

    @Test fun armedSaysWhatItWaitsFor() {
        assertEquals("Watching Flights", of(watches = listOf(watch)).summary)
        assertEquals("2 watches", of(watches = listOf(watch, watch.copy(id = "x"))).summary)
        assertEquals("Check back at 18:30", of(watches = listOf(watch.copy(on = WatchTrigger.Timer(now + 30 * 60_000, null)))).summary)
        assertEquals(Presence.Idle, of(jobs = JobList(plans = listOf(plan.copy(state = JobState.Paused)))).presence)
        assertEquals("another chat's", Presence.Idle, of(jobs = JobList(plans = listOf(plan.copy(spec = plan.spec.copy(chatId = "b"))))).presence)
    }

    @Test fun previewsSkipTheLeadIn() {
        assertEquals("Alarm set for 7:00", outcomeLine("The alarms on this phone:\n\nAlarm set for 7:00\nAnother"))
        assertEquals("Two.", outcomeLine("One:\n**Three:**\n  Two.  "))
        assertEquals("The alarms:", outcomeLine("The alarms:"))
        assertEquals("Only:", outcomeLine("\nOnly:\nThese:"))
        assertEquals("Done at 7:15", outcomeLine("Done at 7:15"))
        assertEquals("", outcomeLine("  \n"))
        assertEquals("It's cheaper", of(head.copy(summary = "What I found:\nIt's cheaper")).summary)
        val chat = Chat("a", "").with(Entry("s", null, Entry.Kind.SAY, "Here it is:\n\n- The Hi-Boy is **heavier**"))
        assertEquals("The Hi-Boy is heavier", chat.summary)
    }
}
