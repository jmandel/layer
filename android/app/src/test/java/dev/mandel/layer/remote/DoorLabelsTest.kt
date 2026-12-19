package dev.mandel.layer.remote

import org.junit.Assert.assertEquals
import org.junit.Test

class DoorLabelsTest {
    private val now = 1_700_000_000_000L
    private val off = DoorSnapshot(paired = true, helperStatus = HelperStatus.Running(41823, 1))
    private val on = off.copy(
        doorOpen = true,
        expiresAtMs = now + 45 * 60_000L,
        tunnelStatus = TunnelStatus.Connected("woodear.example.ts.net", now - 60_000L),
    )
    private val lost = on.copy(tunnelStatus = TunnelStatus.Reconnecting("100.64.0.1", 2, now + 4_000L, "timeout"))

    @Test
    fun peerNameAndRelativeTime() {
        assertEquals("woodear", DoorLabels.peerName("woodear.example.ts.net"))
        assertEquals("woodear", DoorLabels.peerName("100.64.0.1"))
        assertEquals("woodear", DoorLabels.peerName("[fd7a::1]"))
        assertEquals("laptop", DoorLabels.peerName("laptop"))

        assertEquals("0s ago", DoorLabels.ago(now, now + 500))
        assertEquals("12s ago", DoorLabels.ago(now, now - 12_000))
        assertEquals("2m ago", DoorLabels.ago(now, now - 125_000))
        assertEquals("2h ago", DoorLabels.ago(now, now - 2 * 3_600_000L))
        assertEquals("3d ago", DoorLabels.ago(now, now - 72 * 3_600_000L))

        assertEquals("Turned off", DoorLabels.turnedOffAgo(now, 0L))
        assertEquals("Turned off just now", DoorLabels.turnedOffAgo(now, now - 12_000L))
        assertEquals("Turned off 2m ago", DoorLabels.turnedOffAgo(now, now - 125_000L))
    }

    @Test
    fun homeEntryAndTileSubtitle() {
        assertEquals("Remote agent access · ON (45m left)", DoorLabels.homeEntry(on, now))
        assertEquals("Remote agent access · ON (until stopped)", DoorLabels.homeEntry(on.copy(expiresAtMs = 0L), now))
        assertEquals("Remote agent access · Off", DoorLabels.homeEntry(off, now))
        assertEquals("Remote agent access · Helper stopped", DoorLabels.homeEntry(off.copy(helperStatus = HelperStatus.Stopped), now))
        assertEquals("Remote agent access · Setup needed", DoorLabels.homeEntry(off.copy(paired = false, helperStatus = HelperStatus.NotPaired), now))
        assertEquals("Remote agent access · Setup needed", DoorLabels.homeEntry(off.copy(layerJoined = false), now))
        assertEquals("45m left", DoorLabels.tileSubtitle(on, now))
        assertEquals("Until stopped", DoorLabels.tileSubtitle(on.copy(expiresAtMs = 0L), now))
        assertEquals("Reconnecting", DoorLabels.tileSubtitle(lost, now))
        assertEquals("Helper stopped", DoorLabels.tileSubtitle(off.copy(helperStatus = HelperStatus.Stopped), now))
    }

    @Test
    fun notificationCopyMatchesState() {
        assertEquals("Remote agent access ON", DoorLabels.notificationTitle(on))
        assertEquals("Remote agent access ON · Until stopped", DoorLabels.notificationTitle(on.copy(expiresAtMs = 0L)))
        assertEquals("Connected to woodear", DoorLabels.notificationText(on))
        assertEquals(
            "Connected to woodear",
            DoorLabels.notificationText(on.copy(lastCommand = CommandActivity("Shell: id", now - 90_000L))),
        )
        assertEquals(
            "Connected to woodear · Shell: id",
            DoorLabels.notificationText(on.copy(lastCommand = CommandActivity("Shell: id", now))),
        )
        assertEquals("Remote agent access · Reconnecting…", DoorLabels.notificationTitle(lost))
        assertEquals("Reconnecting to woodear…", DoorLabels.notificationText(lost))
        assertEquals("Remote agent access turned off", DoorLabels.AUTO_CLOSED_TITLE)
    }
}
