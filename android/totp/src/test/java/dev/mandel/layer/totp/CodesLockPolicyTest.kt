package dev.mandel.layer.totp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodesLockPolicyTest {

    @Test
    fun autoUnlockFiresImmediatelyWhenLocalIdentityExistsWithoutWaitingForAccess() {
        // Before window focus: never fire biometric prompt (prevents Android 14-17 silent drop).
        assertFalse(
            CodesLockPolicy.shouldAutoUnlock(
                locked = true,
                promptOnLoad = true,
                declined = false,
                hasIdentity = true,
                hasAccess = false,
                hasWindowFocus = false,
                promptShowing = false,
                loadError = null,
                unlockError = null,
            ),
        )
        // With a local identity AND window focus: auto-unlock fires IMMEDIATELY even before Layer IPC loads access!
        assertTrue(
            CodesLockPolicy.shouldAutoUnlock(
                locked = true,
                promptOnLoad = true,
                declined = false,
                hasIdentity = true,
                hasAccess = false,
                hasWindowFocus = true,
                promptShowing = false,
                loadError = null,
                unlockError = null,
            ),
        )
    }

    @Test
    fun autoUnlockWithoutLocalIdentityWaitsForAccessAndWindowFocus() {
        // Brand-new phone (no local identity) before access metadata loads: wait for loaded().
        assertFalse(
            CodesLockPolicy.shouldAutoUnlock(
                locked = true,
                promptOnLoad = true,
                declined = false,
                hasIdentity = false,
                hasAccess = false,
                hasWindowFocus = true,
                promptShowing = false,
                loadError = null,
                unlockError = null,
            ),
        )
        // Brand-new phone once access AND window focus are ready: auto-unlock fires!
        assertTrue(
            CodesLockPolicy.shouldAutoUnlock(
                locked = true,
                promptOnLoad = true,
                declined = false,
                hasIdentity = false,
                hasAccess = true,
                hasWindowFocus = true,
                promptShowing = false,
                loadError = null,
                unlockError = null,
            ),
        )
    }

    @Test
    fun autoUnlockBlockedWhenDeclinedShowingOrErrorPresent() {
        assertFalse(
            CodesLockPolicy.shouldAutoUnlock(
                locked = true, promptOnLoad = true, declined = true,
                hasIdentity = true, hasAccess = true, hasWindowFocus = true, promptShowing = false,
                loadError = null, unlockError = null,
            ),
        )
        assertFalse(
            CodesLockPolicy.shouldAutoUnlock(
                locked = true, promptOnLoad = true, declined = false,
                hasIdentity = true, hasAccess = true, hasWindowFocus = true, promptShowing = true,
                loadError = null, unlockError = null,
            ),
        )
        assertFalse(
            CodesLockPolicy.shouldAutoUnlock(
                locked = true, promptOnLoad = true, declined = false,
                hasIdentity = true, hasAccess = true, hasWindowFocus = true, promptShowing = false,
                loadError = "Layer unavailable", unlockError = null,
            ),
        )
        assertFalse(
            CodesLockPolicy.shouldAutoUnlock(
                locked = true, promptOnLoad = true, declined = false,
                hasIdentity = true, hasAccess = true, hasWindowFocus = true, promptShowing = false,
                loadError = null, unlockError = "Too many attempts",
            ),
        )
    }

    @Test
    fun unlockButtonHiddenWhileUnlockingAndShownOnDeclineOrError() {
        // Initial launch / auto-unlocking state: calm "Unlocking…" with NO button.
        assertFalse(CodesLockPolicy.shouldShowUnlockButton(declined = false, loadError = null, unlockError = null))

        // User cancelled/dismissed biometric prompt: show Unlock button.
        assertTrue(CodesLockPolicy.shouldShowUnlockButton(declined = true, loadError = null, unlockError = null))

        // Load error or biometric error: show error + Unlock button.
        assertTrue(CodesLockPolicy.shouldShowUnlockButton(declined = false, loadError = "Layer offline", unlockError = null))
        assertTrue(CodesLockPolicy.shouldShowUnlockButton(declined = false, loadError = null, unlockError = "Hardware unavailable"))
    }
}
