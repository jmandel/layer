package dev.mandel.layer.pods.playback

import org.junit.Assert.*
import org.junit.Test

class MediaTapRecognizerTest {
    private var now = 0L
    private var episode = "a"
    private val commands = mutableListOf<String>()
    private val timers = mutableMapOf<() -> Unit, Long>()
    private val taps = MediaTapRecognizer(
        clock = { now },
        schedule = { delay, task ->
            timers[task] = now + delay
            val cancel: () -> Unit = { timers.remove(task) }
            cancel
        },
        generation = { episode },
        toggle = { commands += "toggle" },
        forward = { commands += "+30" },
        backward = { commands += "-10" },
    )

    private fun press(code: Int = 79, action: Int = 0, repeat: Int = 0, time: Long = now,
                      device: Int = 1, pkg: String = "bose") =
        taps.handle(code, action, repeat, time, device, pkg)

    private fun advance(ms: Long) {
        now += ms
        timers.filterValues { it <= now }.keys.forEach { it() }
    }

    @Test fun singleWaitsAndConsumesUpAndHeldDown() {
        assertTrue(press())
        advance(200)
        assertTrue(press(repeat = 1))
        assertTrue(press(action = 1))
        advance(99)
        assertTrue(commands.isEmpty())
        advance(1)
        assertEquals(listOf("toggle"), commands)
    }

    @Test fun doubleUsesSlidingDeadlineEvenWithoutUp() {
        press(85)
        advance(299)
        press(85)
        advance(299)
        assertTrue(commands.isEmpty())
        advance(1)
        assertEquals(listOf("+30"), commands)
    }

    @Test fun tripleIsImmediateAndFourthStartsFresh() {
        repeat(3) { press(); advance(200) }
        assertEquals(listOf("-10"), commands)
        press()
        advance(300)
        assertEquals(listOf("-10", "toggle"), commands)
    }

    @Test fun lateDeliveryUsesEventTimeAndExpiredWindowStartsNewGesture() {
        now = 900
        press(time = 400)
        press(time = 700)
        assertEquals(listOf("toggle"), commands)
        press(time = 850)
        advance(249)
        assertEquals(1, commands.size)
        advance(1)
        assertEquals(listOf("toggle", "+30"), commands)
    }

    @Test fun sourcesNeverMerge() {
        press()
        press(device = 2)
        press(device = 2, pkg = "car")
        advance(300)
        assertEquals(listOf("toggle", "toggle", "toggle"), commands)
    }

    @Test fun dedicatedCommandsCancelGestureAndConsumeRelease() {
        for (key in listOf(87, 90, 88, 89)) {
            press()
            assertTrue(press(key))
            assertTrue(press(key, repeat = 1))
            assertTrue(press(key, action = 1))
            advance(400)
        }
        assertEquals(listOf("+30", "+30", "-10", "-10"), commands)
    }

    @Test fun stopOrExplicitPlayDelegatesAndResets() {
        for (key in listOf(86, 126, 127)) {
            press()
            assertFalse(press(key))
            advance(300)
        }
        assertTrue(commands.isEmpty())
    }

    @Test fun switchAndTeardownInvalidateEvenAlreadyDispatchedCallbacks() {
        press()
        episode = "b"
        advance(300)
        press()
        val queued = timers.keys.single()
        taps.reset()
        queued()
        assertTrue(commands.isEmpty())
    }
}
