package dev.mandel.layer.helm.call

import org.junit.Assert.*
import org.junit.Test

class DialPolicyTest {
    private val grant = DialGrant("test", "415-555-0100", "+14155550100", "test", emptyList(),
        "script", issuedAtMs = 1000, expiresAtMs = 301000)

    @Test fun normalize() {
        for (number in listOf("(415) 555-0100", "1 415 555 0100", "+1.415.555.0100")) {
            assertEquals(grant.normalizedNumber, DialPolicy.normalize(number))
        }
        assertEquals("+442079460100", DialPolicy.normalize("+44 20 7946 0100"))
    }

    @Test fun blockShortCodesPremiumAndPostDial() {
        for (number in listOf("911", "112", "999", "988", "000", "110", "119", "+1911",
            "+1 900 555 0100", "9765550100", "4159760100", "4155550100,911", "*67#")) {
            assertTrue(number, runCatching { DialPolicy.normalize(number) }.isFailure)
        }
    }

    @Test fun expiryAndRedemption() {
        DialPolicy.validate(grant, 300999)
        assertThrows(IllegalArgumentException::class.java) { DialPolicy.consume(grant, 301000) }
        assertThrows(IllegalArgumentException::class.java) { DialPolicy.consume(grant, 999) }
        assertThrows(IllegalArgumentException::class.java) {
            DialPolicy.consume(grant.copy(expiresAtMs = 301001), 1000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DialPolicy.consume(grant.copy(number = "4155550111"), 1000)
        }
        assertTrue(DialPolicy.consume(grant, 1000).consumed)
        assertThrows(IllegalArgumentException::class.java) { DialPolicy.consume(grant, 1001) }
    }
}
