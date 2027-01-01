package dev.mandel.layer.helm

import dev.mandel.layer.helm.call.AudioControl
import dev.mandel.layer.helm.call.CallPhase
import dev.mandel.layer.helm.call.CallState
import dev.mandel.layer.helm.call.CallSummary
import dev.mandel.layer.helm.call.DriverConfig
import dev.mandel.layer.helm.call.DriverState
import dev.mandel.layer.helm.call.TranscriptEntry
import dev.mandel.layer.helm.call.TranscriptSpeaker
import dev.mandel.layer.helm.call.TranscriptStatus
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfacePresentationTest {
    private val call = CallSummary("c", "chat", "+9995550100", "+9995550100", "Clinic", "Book", emptyList(),
        DriverConfig.GeminiLive("", ""), CallState.ACTIVE, DriverState.READY, CallPhase.HUMAN, AudioControl(), 0, null, null, 600, connectedAt = 0)

    @Test fun aCallSaysWhetherItsOnForHowLongAndWhatSpeaks() {
        assertEquals("Live · 02:00 · Gemini Live", callSubtitle(call, 120))
        assertEquals("Ended · 02:00 · Gemini Live", callSubtitle(call.copy(state = CallState.ENDED), 120))
        assertEquals("You're talking · 00:05 · Gemini Live",
            callSubtitle(call.copy(control = AudioControl(localMic = true, agentOutput = false, agentListen = false)), 5))
        assertEquals("Ringing · Gemini Live", callSubtitle(call.copy(state = CallState.RINGING, connectedAt = null), 0))
        assertEquals("Ended · Gemini Live", callSubtitle(call.copy(state = CallState.ENDED, connectedAt = null), 0))
        val listening = call.copy(attached = true, driver = DriverConfig.Script(),
            control = AudioControl(monitor = false, localMic = true, agentOutput = false, agentListen = true))
        assertEquals("Listening · 02:00", callSubtitle(listening, 120))
        assertEquals("Detached · 02:00", callSubtitle(listening.copy(state = CallState.ENDED, endReason = dev.mandel.layer.helm.call.DETACHED), 120))
    }

    @Test fun aCallSaysItsLimitOnlyWhenItHasOne() {
        assertEquals("No time limit · Hang up or take over anytime", callLimit(null))
        assertEquals("No time limit · Detach or hang up anytime", callLimit(null, attached = true))
        for ((seconds, words) in listOf(1 to "1 second", 60 to "1 minute", 75 to "75 seconds", 120 to "2 minutes"))
            assertEquals("$words after answer · Allows time to finish speaking", callLimit(seconds))
        assertEquals("2 minutes after attach · Detaches automatically", callLimit(120, attached = true))
        assertEquals("01:05", callClock(65, null))
        assertEquals("01:05 of 01:15", callClock(65, 75))
    }

    @Test fun onlySilenceThatStillGrowsIsOpen() {
        fun said(id: String, seq: Int, at: Long) = TranscriptEntry(id, seq, TranscriptSpeaker.REMOTE, "Hi", TranscriptStatus.FINAL, at)
        val entries = listOf(said("a", 1, 0), said("b", 2, 20_000))
        val live = CallSpine(entries, call, 60_000).gaps
        assertTrue(live.all { it.kind.dead })
        assertEquals(listOf(false, true), live.map { it.open })
        val over = CallSpine(entries, call.copy(state = CallState.ENDED, endedAt = 60_000), 90_000).gaps
        assertTrue(over.none { it.open })
    }

    @Test fun aHandoffWaitsUntilItsTaken() {
        assertEquals(Driver.Helm, Driver.of(false, null))
        assertEquals(Driver.NeedsYou, Driver.of(true, "Sign in"))
        assertEquals(Driver.You, Driver.of(true, null))
    }

    @Test fun contextCountsAreRounded() {
        assertEquals(listOf("999", "1K", "2.3K", "40K", "272K", "1M", "42.9M"),
            listOf(999L, 1000L, 2345L, 40_123L, 272_000L, 999_700L, 42_900_000L).map(::compactCount))
    }

    @Test fun aQuietDeckNamesWhatsNext() {
        val hour = 3_600_000L
        val deck = Deck(ready = true, upcoming = listOf(Deck.Wake("a", "Past", 0), Deck.Wake("b", "Ride check", 10 * hour)))
        assertEquals("All clear · Next: Ride check, 10 AM", quietLine(deck, hour, ZoneOffset.UTC))
        assertEquals("All clear · Nothing scheduled", quietLine(Deck(ready = true), 0, ZoneOffset.UTC))
        assertFalse(Health(connected = true, vm = Linux.VmState.Off).degraded)
        assertTrue(Health(connected = false).degraded)
    }
}
