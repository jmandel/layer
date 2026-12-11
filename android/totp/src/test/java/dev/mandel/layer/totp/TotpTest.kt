package dev.mandel.layer.totp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Base64

class TotpTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun res(name: String) = javaClass.classLoader!!.getResource(name)!!.readText()

    // RFC 6238 appendix B, 8 digits.
    @Test fun rfc6238() {
        val seeds = mapOf(
            "SHA1" to "12345678901234567890",
            "SHA256" to "12345678901234567890123456789012",
            "SHA512" to "1234567890123456789012345678901234567890123456789012345678901234",
        )
        val cases = listOf(
            Triple(59L, "SHA1", "94287082"), Triple(59L, "SHA256", "46119246"), Triple(59L, "SHA512", "90693936"),
            Triple(1111111109L, "SHA1", "07081804"), Triple(1234567890L, "SHA256", "91819424"),
            Triple(20000000000L, "SHA512", "47863826"),
        )
        for ((t, algo, want) in cases) {
            val a = Account("x", "", "", Otp.base32Encode(seeds.getValue(algo).toByteArray()), algo, 8, 30)
            assertEquals("$algo @ $t", want, Otp.code(a, t * 1000))
        }
    }

    @Test fun base32RoundTripAndLenient() {
        val b = "hello world, layer!".toByteArray()
        assertEquals(hex(b), hex(Otp.base32Decode(Otp.base32Encode(b))))
        assertEquals(hex(Otp.base32Decode("JBSWY3DP")), hex(Otp.base32Decode("jbsw y3dp====")))
    }

    // RFC 7914 section 12 test vectors.
    @Test fun scryptVectors() {
        assertEquals(
            "77d6576238657b203b19ca42c18a0497f16b4844e3074ae8dfdffa3fede21442fcd0069ded0948f8326a753a0fc81f17e8d3e0fb2e0d3628cf35e20c38d18906",
            hex(Scrypt.derive(ByteArray(0), ByteArray(0), 16, 1, 1, 64)),
        )
        assertEquals(
            "fdbabe1c9d3472007856e7190d01e9fe7c6ad7cbc8237830e77376634b3731622eaf30d92e22a3886ff109279d9830dac727afb94a83ee6d8360cbdfa2cc0640",
            hex(Scrypt.derive("password".toByteArray(), "NaCl".toByteArray(), 1024, 8, 16, 64)),
        )
    }

    @Test fun otpauthLinks() {
        val a = Import.otpauth("otpauth://totp/GitHub:josh%40example.com?secret=JBSWY3DPEHPK3PXP&issuer=GitHub&digits=6", 5)
        assertEquals("GitHub", a.issuer); assertEquals("josh@example.com", a.label); assertEquals(5, a.added)
        val b = Import.otpauth("otpauth://totp/ACME%20Co:alice?secret=jbswy3dpehpk3pxp&algorithm=SHA256&period=60", 0)
        assertEquals("ACME Co", b.issuer); assertEquals("alice", b.label)
        assertEquals("SHA256", b.algo); assertEquals(60, b.period); assertEquals("JBSWY3DPEHPK3PXP", b.secret)
        val c = Import.otpauth("otpauth://totp/plainlabel?secret=JBSWY3DPEHPK3PXP", 0)
        assertEquals("plainlabel", c.issuer); assertEquals("plainlabel", c.title)
        expectError("only time-based") { Import.otpauth("otpauth://hotp/x?secret=JBSWY3DPEHPK3PXP&counter=1", 0) }
        expectError("base32") { Import.otpauth("otpauth://totp/x?secret=not!base32", 0) }
    }

    @Test fun googleMigrationQr() {
        // Hand-encoded MigrationPayload with one TOTP (SHA256, 8 digits) and one HOTP.
        fun field(n: Int, bytes: ByteArray) = byteArrayOf(((n shl 3) or 2).toByte(), bytes.size.toByte()) + bytes
        fun vint(n: Int, v: Int) = byteArrayOf(((n shl 3) or 0).toByte(), v.toByte())
        val secret = "12345678901234567890".toByteArray()
        val totp = field(1, secret) + field(2, "Example:alice".toByteArray()) + field(3, "Example".toByteArray()) +
            vint(4, 2) + vint(5, 2) + vint(6, 2)
        val hotp = field(1, secret) + field(2, "h".toByteArray()) + vint(6, 1)
        val payload = field(1, totp) + field(1, hotp)
        val uri = "otpauth-migration://offline?data=" + java.net.URLEncoder.encode(Base64.getEncoder().encodeToString(payload), "UTF-8")
        val got = Import.migration(uri, 0)
        assertEquals(1, got.size)
        assertEquals("Example", got[0].issuer); assertEquals("alice", got[0].label)
        assertEquals("SHA256", got[0].algo); assertEquals(8, got[0].digits)
        assertEquals(hex(secret), hex(Otp.base32Decode(got[0].secret)))
    }

    @Test fun aegisPlainAndEncrypted() {
        val (plain, skippedPlain) = Import.aegis(res("aegis_plain.json"), null, 0)
        assertEquals(listOf("Deno", "SPDX", "Airbnb"), plain.map { it.issuer })
        assertEquals(4, skippedPlain) // 3 HOTP + 1 Steam
        assertEquals("SHA256", plain[1].algo); assertEquals(7, plain[1].digits); assertEquals(20, plain[1].period)

        try {
            Import.aegis(res("aegis_encrypted.json"), null, 0); fail("expected NeedsPassword")
        } catch (_: Import.NeedsPassword) {}
        expectError("wrong Aegis password") { Import.aegis(res("aegis_encrypted.json"), "nope".toCharArray(), 0) }
        val (enc, _) = Import.aegis(res("aegis_encrypted.json"), "test".toCharArray(), 0)
        assertEquals(plain.map { it.id to it.secret }, enc.map { it.id to it.secret })
    }

    @Test fun searchRanking() {
        fun acct(issuer: String, label: String = "") = Account(issuer + label, issuer, label, "JBSWY3DPEHPK3PXP")
        val all = listOf(
            acct("GitHub", "jmandel"), acct("GitLab", "jmandel"), acct("Google", "work@corp.com"),
            acct("Amazon Web Services", "root"), acct("Tailscale"), acct("Bitwarden"),
        )
        assertEquals(listOf("GitHub", "GitLab"), Search.filter(all, "git").map { it.issuer })
        assertEquals("Amazon Web Services", Search.filter(all, "aws").first().issuer) // initials
        assertEquals("Amazon Web Services", Search.filter(all, "web").first().issuer) // word start
        assertEquals("Google", Search.filter(all, "corp").single().issuer) // label
        assertEquals("GitLab", Search.filter(all, "git lab").single().issuer) // all tokens
        assertEquals("Tailscale", Search.filter(all, "tlsc").single().issuer) // subsequence
        assertTrue(Search.filter(all, "zzz").isEmpty())
        assertEquals(all, Search.filter(all, "  "))
    }

    @Test fun suggestions() {
        val zone = ZoneId.of("America/Chicago")
        val monday9 = ZonedDateTime.of(2026, 12, 7, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        val week = 7 * 24 * 3600_000L
        val day = 24 * 3600_000L
        fun acct(id: String, added: Long = 0) = Account(id, id, "", "JBSWY3DPEHPK3PXP", added = added)

        // "work" used Monday 9am for four weeks; "bank" used Saturday evenings; "rare" once, long ago.
        var work: Usage? = null
        var bank: Usage? = null
        for (w in 4 downTo 1) {
            work = Suggest.record(work, monday9 - w * week, zone)
            bank = Suggest.record(bank, monday9 - w * week - 2 * day + 10 * 3600_000L, zone)
        }
        val rare = Suggest.record(null, monday9 - 60 * day, zone)
        val usage = mapOf("work" to listOf(work!!), "bank" to listOf(bank!!), "rare" to listOf(rare))
        val accts = listOf(acct("bank"), acct("rare"), acct("work"), acct("never"))

        val mondayMorning = Suggest.top(accts, usage, monday9 + 10 * 60_000, zone)
        assertEquals("work", mondayMorning.first().id)
        assertTrue("never-used accounts aren't suggested", mondayMorning.none { it.id == "never" })

        val saturdayEvening = Suggest.top(accts, usage, monday9 + 5 * day + 10 * 3600_000L, zone)
        assertEquals("bank", saturdayEvening.first().id)

        // Just used: recency wins over habit.
        val justUsed = usage + ("rare" to listOf(Suggest.record(rare, monday9, zone)))
        assertEquals("rare", Suggest.top(accts, justUsed, monday9 + 60_000, zone).first().id)

        // Added two minutes ago: first, whatever the history.
        val fresh = accts + acct("fresh", added = monday9)
        assertEquals("fresh", Suggest.top(fresh, usage, monday9 + 120_000, zone).first().id)

        // Usage from two devices adds up.
        val twoDevices = mapOf("bank" to listOf(bank, bank), "work" to listOf(work))
        assertTrue(
            Suggest.score(twoDevices.getValue("bank"), 0, monday9, zone) >
                Suggest.score(listOf(bank), 0, monday9, zone)
        )
        assertNull(Suggest.top(accts, emptyMap(), monday9, zone).firstOrNull())
        assertNotNull(Usage.fromJson(work.toJson()))
    }

    @Test fun tidyNames() {
        assertEquals("GitHub" to "jmandel", Names.tidy("", "GitHub:GitHub:jmandel"))
        assertEquals("Slack" to "Acme · me@x.org", Names.tidy("", "Slack:Slack (Acme):me@x.org"))
        assertEquals("Slack" to "Acme · me@x.org", Names.tidy("Slack (Acme)", "me@x.org"))
        assertEquals("Slack" to "Acme · me@x.org", Names.tidy("Slack", "Acme · me@x.org"))
        assertEquals("HL7" to "me@gmail.com", Names.tidy("", "HL7 me@gmail.com"))
        assertEquals("Instagram" to "", Names.tidy("", "Instagram"))
        assertEquals("GitHub" to "jmandel", Names.tidy("GitHub", "GitHub:jmandel"))
        assertEquals("LinkedIn" to "Secret", Names.tidy("LinkedIn", "Secret"))
        assertEquals("Twitter" to "@JoshCMandel", Names.tidy("Twitter", "@JoshCMandel"))
    }

    private fun expectError(msg: String, f: () -> Unit) {
        try {
            f(); fail("expected error containing '$msg'")
        } catch (e: Exception) {
            assertTrue("'${e.message}' should contain '$msg'", e.message.orEmpty().contains(msg))
        }
    }
}
