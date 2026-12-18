package dev.mandel.layer

import dev.mandel.layer.vault.Member
import dev.mandel.layer.vault.Wrap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaitingTest {
    // As the vault apps declare them in their manifests (dev.mandel.layer.namespaces).
    private val ns = mapOf(
        "dev.mandel.layer.totp" to listOf("totp.account/", "totp.usage/", "totp.wrap/", "totp.member/", "_meta.coll/totp.account/"),
        "dev.mandel.layer.pass" to listOf("pass.entry/", "pass.wrap/", "pass.member/"),
        "helper:fetch-logos" to listOf("totp.logo/"),
    )

    @Test fun ownerIsTheAppDeclaringTheMemberRecords() {
        assertEquals("dev.mandel.layer.totp", Waiting.ownerOf(ns, "totp.member"))
        assertEquals("dev.mandel.layer.pass", Waiting.ownerOf(ns, "pass.member"))
    }

    @Test fun noOwnerWhenNoAppDeclaresIt() {
        assertNull(Waiting.ownerOf(ns, "notes.member"))
        // A prefix of the name isn't the collection: totp.memberx isn't totp.member.
        assertNull(Waiting.ownerOf(mapOf("x" to listOf("totp.memberx/")), "totp.member"))
    }

    @Test fun wholeAppPrefixCountsToo() {
        assertEquals("x", Waiting.ownerOf(mapOf("x" to listOf("totp.")), "totp.member"))
    }

    @Test fun detectsSelfRequestByLocalMemberId() {
        val fold = Member("m_fold", "Pixel 11 Pro Fold", "phone", "age1pq1fold")
        val woodearWrap = Wrap("m_woodear", "desktop", "v1", "blob", "m_woodear", "woodear")
        assertTrue(
            Waiting.isSelfRequest(
                member = fold,
                wraps = listOf(woodearWrap),
                currentVault = "v1",
                localMemberId = "m_fold",
                localNames = setOf("Some Other Name"),
            ),
        )
    }

    @Test fun detectsSelfRequestRetroactivelyByDeviceNameWhenUnwrapped() {
        val fold = Member("m_fold", "Pixel 11 Pro Fold", "phone", "age1pq1fold")
        val woodearWrap = Wrap("m_woodear", "desktop", "v1", "blob", "m_woodear", "woodear")
        assertTrue(
            Waiting.isSelfRequest(
                member = fold,
                wraps = listOf(woodearWrap),
                currentVault = "v1",
                localMemberId = null,
                localNames = setOf("pixel 11 pro fold", "yogi"),
            ),
        )
        // If this phone ALREADY has a wrap in the current vault, another pending phone with the same model name is NOT self.
        val foldWrap = Wrap("m_existing", "phone", "v1", "blob", "m_existing", "Pixel 11 Pro Fold")
        assertFalse(
            Waiting.isSelfRequest(
                member = fold,
                wraps = listOf(woodearWrap, foldWrap),
                currentVault = "v1",
                localMemberId = null,
                localNames = setOf("Pixel 11 Pro Fold"),
            ),
        )
        // A desktop request is never mistaken for this phone.
        val desktop = Member("m_desk", "Pixel 11 Pro Fold", "desktop", "age1pq1desk")
        assertFalse(
            Waiting.isSelfRequest(
                member = desktop,
                wraps = listOf(woodearWrap),
                currentVault = "v1",
                localMemberId = null,
                localNames = setOf("Pixel 11 Pro Fold"),
            ),
        )
    }
}
