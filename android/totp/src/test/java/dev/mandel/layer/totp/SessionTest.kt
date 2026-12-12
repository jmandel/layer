package dev.mandel.layer.totp

import dev.mandel.layer.vault.Access
import dev.mandel.layer.vault.KeySession
import dev.mandel.layer.vault.Member
import dev.mandel.layer.vault.Membership
import dev.mandel.layer.vault.Opener
import org.junit.Assert.assertArrayEquals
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

    /** Vault made on phone A; phone B set up and asking. */
    private class Phones {
        val crypto = FakeCrypto()
        val m = Membership(CodesSpec, FakeLayer(), crypto)
        val idA = crypto.newIdentity()
        val a = Member("phoneA", "A", "phone", crypto.recipientOf(idA))
        val vaultKey = m.create(a, m.load(a.id))
        val idB = crypto.newIdentity()
        val b = Member("phoneB", "B", "phone", crypto.recipientOf(idB)).also { m.join(it) }
    }

    // Regression: a phone waiting for access came back to Codes, and its startup prompt
    // was chosen from the access loaded before the sync that brought its wrap: the plain
    // prompt. The approval landed while it was up, so touching it left the codes hidden
    // and a second (vault) prompt had to follow, which on a real phone never showed. Now
    // a phone with an identity gets the identity prompt, and what it opens is decided at
    // success from the access loaded by then.
    @Test fun approvalWhilePromptIsUpOpensTheVaultFromThatPrompt() {
        CodesSession.lock()
        val p = Phones()
        // B's prompt opens while it's still waiting.
        var loaded: Access = p.m.load(p.b.id)
        assertNull(loaded.mine)
        val opener = Opener(p.m, CodesSession) { loaded }

        // A allows B, and B's sync reloads before the fingerprint is touched.
        p.m.approve(p.vaultKey, p.b, by = p.a.id)
        loaded = p.m.load(p.b.id)

        val opened = opener.open(p.idB, others = false)
        assertArrayEquals("the same prompt opened the vault", p.vaultKey, opened?.key)
        assertArrayEquals(p.vaultKey, CodesSession.key())
        CodesSession.lock()
    }

    @Test fun promptForAWaitingPhoneUnlocksPlainWithoutAKey() {
        CodesSession.lock()
        val p = Phones()
        val opener = Opener(p.m, CodesSession) { p.m.load(p.b.id) }
        assertNull("no wrap yet: the plain unlock", opener.open(p.idB, others = false))
        assertNull(CodesSession.key())
    }
}
