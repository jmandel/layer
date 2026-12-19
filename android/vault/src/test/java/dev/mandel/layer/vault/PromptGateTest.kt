package dev.mandel.layer.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptGateTest {

    @Test
    fun beginFinishAndDuplicateGuard() {
        val transitions = mutableListOf<Boolean>()
        val gate = PromptGate { transitions += it }

        assertFalse(gate.isShowing)
        var launched = 0
        assertTrue(gate.begin(launch = { launched++ }, onLaunchFailure = { error("unexpected") }))
        assertTrue(gate.isShowing)
        assertEquals(1, launched)

        // Second concurrent prompt is blocked while first is active.
        assertFalse(gate.begin(launch = { launched++ }, onLaunchFailure = { error("unexpected") }))
        assertEquals(1, launched)

        gate.finish()
        assertFalse(gate.isShowing)
        assertEquals(listOf(true, false), transitions)

        // Subsequent prompt works cleanly after finish.
        assertTrue(gate.begin(launch = { launched++ }, onLaunchFailure = { error("unexpected") }))
        assertEquals(2, launched)
    }

    @Test
    fun launchExceptionResetsShowingAndReportsFailure() {
        val transitions = mutableListOf<Boolean>()
        val gate = PromptGate { transitions += it }
        var failure: Throwable? = null

        val started = gate.begin(
            launch = { throw IllegalStateException("BiometricPrompt failed to attach") },
            onLaunchFailure = { failure = it },
        )

        assertFalse(started)
        assertFalse("isShowing must reset when authenticate() throws", gate.isShowing)
        assertEquals("BiometricPrompt failed to attach", failure?.message)
        assertEquals(listOf(true, false), transitions)

        // Next tap on Unlock must succeed instead of silently returning.
        var retryLaunched = false
        assertTrue(gate.begin(launch = { retryLaunched = true }, onLaunchFailure = { error("unexpected") }))
        assertTrue(retryLaunched)
        assertTrue(gate.isShowing)
    }

    @Test
    fun cancelOnStopResetsStuckPromptEvenIfCancelThrows() {
        val transitions = mutableListOf<Boolean>()
        val gate = PromptGate { transitions += it }

        assertTrue(gate.begin(launch = {}, onLaunchFailure = { error("unexpected") }))
        assertTrue(gate.isShowing)

        var cancelCalled = false
        assertTrue(gate.cancel {
            cancelCalled = true
            throw RuntimeException("already detached")
        })
        assertTrue(cancelCalled)
        assertFalse(gate.isShowing)
        assertEquals(listOf(true, false), transitions)

        // Idempotent when already idle.
        assertFalse(gate.cancel { error("should not run when idle") })

        // Prompt can be shown again on resume.
        assertTrue(gate.begin(launch = {}, onLaunchFailure = { error("unexpected") }))
        assertTrue(gate.isShowing)
    }
}
