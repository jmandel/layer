package dev.mandel.layer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
