package dev.mandel.layer.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException

class DoorStateMachineTest {
    @Test
    fun anUpdateReopensOnlyWhatWasOpenAndOnlyUntilThen() {
        val open = DoorSnapshot(doorOpen = true, expiresAtMs = 5_000L)
        assertEquals(5_000L, DoorStateMachine.openUntil(open))
        assertTrue(DoorStateMachine.mayResume(5_000L, 4_000L))
        assertFalse(DoorStateMachine.mayResume(5_000L, 5_000L))
        assertFalse(DoorStateMachine.mayResume(DoorStateMachine.openUntil(open.copy(doorOpen = false)), 0L))
        assertTrue(DoorStateMachine.mayResume(DoorStateMachine.openUntil(open.copy(expiresAtMs = 0L)), 9_000L))
    }

    @Test
    fun expiryCalculationAndChecks() {
        val now = 1_700_000_000_000L
        assertEquals(now + 30 * 60_000L, DoorStateMachine.computeExpiryMs(now, DoorDuration.MIN_30))
        assertEquals(now + 60 * 60_000L, DoorStateMachine.computeExpiryMs(now, DoorDuration.HOUR_1))
        assertEquals(now + 240 * 60_000L, DoorStateMachine.computeExpiryMs(now, DoorDuration.HOUR_4))
        assertEquals(0L, DoorStateMachine.computeExpiryMs(now, DoorDuration.MANUAL))

        val timed = DoorSnapshot(doorOpen = true, duration = DoorDuration.MIN_30, expiresAtMs = now + 60_000L)
        assertEquals(60_000L, timed.remainingMs(now))
        assertFalse(timed.isExpired(now + 59_999L))
        assertTrue(timed.isExpired(now + 60_000L))
        assertEquals(0L, timed.remainingMs(now + 90_000L))

        val manual = DoorSnapshot(doorOpen = true, duration = DoorDuration.MANUAL, expiresAtMs = 0L)
        assertNull(manual.remainingMs(now + 999_999_999L))
        assertFalse(manual.isExpired(now + 999_999_999L))
    }

    @Test
    fun reconnectBackoffIsExponentialAndCapped() {
        assertEquals(1_000L, DoorStateMachine.reconnectBackoffMs(1))
        assertEquals(2_000L, DoorStateMachine.reconnectBackoffMs(2))
        assertEquals(4_000L, DoorStateMachine.reconnectBackoffMs(3))
        assertEquals(8_000L, DoorStateMachine.reconnectBackoffMs(4))
        assertEquals(15_000L, DoorStateMachine.reconnectBackoffMs(5))
        assertEquals(30_000L, DoorStateMachine.reconnectBackoffMs(6))
        assertEquals(30_000L, DoorStateMachine.reconnectBackoffMs(50))
    }

    @Test
    fun formattingHelpersProduceCleanCopy() {
        assertEquals("Until stopped", DoorStateMachine.formatRemaining(null))
        assertEquals("Expired", DoorStateMachine.formatRemaining(0L))
        assertEquals("42s left", DoorStateMachine.formatRemaining(42_000L))
        assertEquals("45m left", DoorStateMachine.formatRemaining(45 * 60_000L))
        assertEquals("1h left", DoorStateMachine.formatRemaining(60 * 60_000L))
        assertEquals("1h 12m left", DoorStateMachine.formatRemaining((72 * 60_000L)))

        assertEquals("Manual", DoorStateMachine.formatTimerDigits(null))
        assertEquals("45:00", DoorStateMachine.formatTimerDigits(45 * 60_000L))
        assertEquals("1:05:09", DoorStateMachine.formatTimerDigits((3600 + 300 + 9) * 1000L))
        assertEquals("00:42", DoorStateMachine.formatTimerDigits(42_000L))
    }

    @Test
    fun summarizeRequestProducesReadableLabels() {
        assertEquals("Screenshot captured", DoorStateMachine.summarizeRequest("exec", null, listOf("screencap", "-p"), null, 0))
        assertEquals("Shell: getprop ro.product.model", DoorStateMachine.summarizeRequest("exec", "getprop ro.product.model", null, null, 0))
        assertEquals("Install APK (14.2 MB)", DoorStateMachine.summarizeRequest("install", null, null, null, (14.2 * 1024 * 1024).toLong()))
        assertEquals("Push app.apk", DoorStateMachine.summarizeRequest("push", null, null, "/data/local/tmp/app.apk", 0))
        assertEquals("Pull log.txt", DoorStateMachine.summarizeRequest("pull", null, null, "/sdcard/log.txt", 0))
        assertEquals("Forward tcp:8080", DoorStateMachine.summarizeRequest("forward", null, null, null, 0, "tcp:8080"))
        assertEquals("Forward localabstract:scrcpy", DoorStateMachine.summarizeRequest("forward", null, null, null, 0, "localabstract:scrcpy"))
    }

    @Test
    fun readyPortParserValidatesRange() {
        assertEquals(41823, HelperBootstrap.parseReadyPort("PORT=41823 VERSION=2\n"))
        assertEquals(41823, HelperBootstrap.parseReadyPort("PORT=41823 VERSION=1\n"))
        assertNull(HelperBootstrap.parseReadyPort("PORT=0 VERSION=2"))
        assertNull(HelperBootstrap.parseReadyPort("PORT=99999 VERSION=2"))
        assertNull(HelperBootstrap.parseReadyPort("error starting"))
    }

    @Test
    fun doorFrameRoundTripsAndRejectsOversize() {
        val original = DoorFrame(DoorFrame.TYPE_STDOUT, 42, byteArrayOf(1, 2, 3, 4, 5))
        val bos = ByteArrayOutputStream()
        DoorFrame.write(bos, original)
        val decoded = DoorFrame.read(DataInputStream(ByteArrayInputStream(bos.toByteArray())))
        assertEquals(original, decoded)

        var threw = false
        try {
            DoorFrame.write(ByteArrayOutputStream(), DoorFrame(DoorFrame.TYPE_STDOUT, 1, ByteArray(DoorFrame.MAX_PAYLOAD + 1)))
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun pairingFeedbackProgressAndErrorsAreConsistent() {
        val autoProgress = DoorStateMachine.pairingProgressNotice(null)
        assertTrue(DoorStateMachine.isProgressNotice(autoProgress))
        assertTrue(autoProgress.contains("Wireless debugging"))

        val manualProgress = DoorStateMachine.pairingProgressNotice(36949)
        assertTrue(DoorStateMachine.isProgressNotice(manualProgress))
        assertTrue(manualProgress.contains("36949"))

        assertFalse(DoorStateMachine.isProgressNotice("Paired. You can now start the local helper."))
        assertFalse(DoorStateMachine.isProgressNotice(null))

        assertEquals(
            "Pairing failed. Check the code and try again.",
            DoorStateMachine.pairingFailureNotice("  "),
        )
        assertEquals(
            "Wrong pairing code",
            DoorStateMachine.pairingFailureNotice("Wrong pairing code"),
        )
    }

    @Test
    fun openRefusesWithoutLiveHelperOrLayerJoin() {
        val now = 1_700_000_000_000L
        val nonRunning = listOf(
            HelperStatus.Checking,
            HelperStatus.NotPaired,
            HelperStatus.Stopped,
            HelperStatus.Starting,
            HelperStatus.Error("wireless debugging off"),
        )
        for (status in nonRunning) {
            val base = DoorSnapshot(paired = true, layerJoined = true, helperStatus = status)
            val after = DoorStateMachine.open(base, now, DoorDuration.HOUR_1)
            assertFalse("must refuse ON for $status", after.doorOpen)
            assertEquals(TunnelStatus.Off, after.tunnelStatus)
            assertEquals(0L, after.expiresAtMs)
        }

        val notJoined = DoorSnapshot(
            paired = true,
            layerJoined = false,
            helperStatus = HelperStatus.Running(41823, 2),
        )
        assertFalse(DoorStateMachine.open(notJoined, now, DoorDuration.HOUR_1).doorOpen)

        val refused = DoorStateMachine.refuseOpen(
            DoorSnapshot(paired = true, helperStatus = HelperStatus.Checking),
            paired = true,
            layerJoined = true,
        )
        assertFalse(refused.doorOpen)
        assertEquals(HelperStatus.Stopped, refused.helperStatus)
        assertEquals(DoorStateMachine.HELPER_REQUIRED_NOTICE, refused.statusNotice)
    }

    @Test
    fun openSucceedsWithRunningHelperAndAutoClosesWhenHelperDies() {
        val t0 = 1_700_000_000_000L
        val ready = DoorSnapshot(
            paired = true,
            layerJoined = true,
            helperStatus = HelperStatus.Running(41823, 2),
        )
        val opened = DoorStateMachine.open(ready, t0, DoorDuration.HOUR_1).copy(
            tunnelStatus = TunnelStatus.Connected("woodear", t0 + 1_000L),
            activeCommands = 2,
        )
        assertTrue(opened.doorOpen)
        assertEquals(t0 + 60 * 60_000L, opened.expiresAtMs)
        assertNull(opened.lastClosedReason)

        val t1 = t0 + 120_000L
        val nonRunning = listOf(
            HelperStatus.Stopped,
            HelperStatus.NotPaired,
            HelperStatus.Checking,
            HelperStatus.Starting,
            HelperStatus.Error("boom"),
        )
        for (status in nonRunning) {
            val closed = DoorStateMachine.withHelper(opened, status, t1)
            assertFalse("open door must auto-close when helper becomes $status", closed.doorOpen)
            assertEquals(0L, closed.expiresAtMs)
            assertEquals(TunnelStatus.Off, closed.tunnelStatus)
            assertEquals(0, closed.activeCommands)
            assertEquals(DoorClosedReason.HELPER_STOPPED, closed.lastClosedReason)
            assertEquals(t1, closed.lastClosedAtMs)
            assertEquals(status == HelperStatus.Stopped, closed.autoClosed)
        }
    }

    @Test
    fun autoClosedNoticeClearsOnHelperRestartOrDismissAndFirstCloseReasonWins() {
        val t0 = 1_700_000_000_000L
        val opened = DoorStateMachine.open(
            DoorSnapshot(paired = true, helperStatus = HelperStatus.Running(41823, 2)),
            t0,
            DoorDuration.HOUR_1,
        )
        val autoClosed = DoorStateMachine.withHelper(opened, HelperStatus.Stopped, t0 + 60_000L)
        assertTrue(autoClosed.autoClosed)

        // First reason wins: a later close(ERROR) must not overwrite HELPER_STOPPED.
        val afterSecondClose = DoorStateMachine.close(autoClosed, t0 + 90_000L, DoorClosedReason.ERROR, "later")
        assertEquals(DoorClosedReason.HELPER_STOPPED, afterSecondClose.lastClosedReason)
        assertEquals(t0 + 60_000L, afterSecondClose.lastClosedAtMs)

        // Restarting the helper clears the auto-closed notice automatically.
        val restarted = DoorStateMachine.withHelper(autoClosed, HelperStatus.Running(42000, 2), t0 + 120_000L)
        assertFalse(restarted.autoClosed)
        assertNull(restarted.lastClosedReason)
        assertEquals(0L, restarted.lastClosedAtMs)
        assertTrue(restarted.canEnableDoor)

        // User dismissing clears the auto-closed notice while keeping helper Stopped.
        val dismissed = DoorStateMachine.dismissNotice(autoClosed)
        assertFalse(dismissed.autoClosed)
        assertNull(dismissed.lastClosedReason)
        assertEquals(0L, dismissed.lastClosedAtMs)
        assertEquals(HelperStatus.Stopped, dismissed.helperStatus)

        // Manual stop followed by stopping helper records USER, never autoClosed.
        val manualOff = DoorStateMachine.close(opened, t0 + 30_000L, DoorClosedReason.USER)
        val afterManualHelperStop = DoorStateMachine.withHelper(manualOff, HelperStatus.Stopped, t0 + 31_000L)
        assertEquals(DoorClosedReason.USER, afterManualHelperStop.lastClosedReason)
        assertFalse(afterManualHelperStop.autoClosed)
    }
}
