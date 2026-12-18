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
}
