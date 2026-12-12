package dev.mandel.layer.totp

import dev.mandel.layer.vault.KeySession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTest {
    // Regression: reading the key with none held ran lock(), which ended the
    // plain screen unlock, so a phone not in the vault stayed on "Codes is locked".
    @Test fun readingTheKeyKeepsThePlainUnlock() {
        CodesSession.lock()
        CodesSession.legacy = true
        assertNull(CodesSession.key())
        assertFalse(CodesSession.unlocked)
        assertTrue("legacy unlock survived key()", CodesSession.legacy)
        CodesSession.lock()
        assertFalse(CodesSession.legacy)
    }

    @Test fun keyExpiresAfterItsWindowAndIsZeroed() {
        val s = KeySession(-1) // already closed
        val k = ByteArray(32) { 7 }
        s.open(k)
        assertNull(s.key())
        assertEquals(0, k.sum())
        val open = KeySession(60_000)
        open.open(ByteArray(32) { 1 })
        assertTrue(open.unlocked)
        open.lock()
        assertFalse(open.unlocked)
    }
}
