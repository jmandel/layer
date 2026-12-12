package dev.mandel.layer.pass

import dev.mandel.layer.client.LayerClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * JVM stand-in for core/pass (the real crypto is Go, tested in core/pass):
 * same shapes and checks, real AES-GCM bodies bound to the entry id; a
 * "wrap" is the key XORed with a hash of the identity, tagged with the
 * recipient so only that identity's wrap opens.
 */
class FakeCrypto : PassCrypto {
    private val rng = SecureRandom()
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    override fun newIdentity() = ByteArray(32).also(rng::nextBytes)
    override fun recipientOf(identity: ByteArray) = "fake1" + hex(sha(identity)).take(20)
    override fun fingerprint(recipient: String) = hex(sha(recipient.toByteArray())).take(12).uppercase().chunked(4).joinToString("-")
    override fun newVaultKey() = ByteArray(32).also(rng::nextBytes)
    override fun vaultId(key: ByteArray) = hex(sha(key + "id".toByteArray())).take(16)
    override fun sealedVault(sealed: String) = sealed.split('.').getOrElse(1) { "" }
    override fun wrap(recipient: String, key: ByteArray): String {
        val pad = sha(recipient.toByteArray())
        return recipient + ":" + Base64.getEncoder().encodeToString(ByteArray(32) { (key[it].toInt() xor pad[it].toInt()).toByte() })
    }
    override fun unwrap(identity: ByteArray, blob: String): ByteArray {
        val (to, body) = blob.split(':')
        check(to == recipientOf(identity)) { "no identity matched" }
        val pad = sha(to.toByteArray())
        val b = Base64.getDecoder().decode(body)
        return ByteArray(32) { (b[it].toInt() xor pad[it].toInt()).toByte() }
    }
    override fun seal(key: ByteArray, id: String, text: ByteArray): String {
        val nonce = ByteArray(12).also(rng::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(id.toByteArray())
        return "pass1." + vaultId(key) + "." + Base64.getUrlEncoder().encodeToString(nonce + c.doFinal(text))
    }
    override fun open(key: ByteArray, id: String, sealed: String): ByteArray {
        val parts = sealed.split('.')
        check(parts[1] == vaultId(key)) { "sealed with another vault key" }
        val raw = Base64.getUrlDecoder().decode(parts[2])
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw, 0, 12))
        c.updateAAD(id.toByteArray())
        return c.doFinal(raw, 12, raw.size - 12)
    }
}

/** In-memory records with field merge, like the layer. */
class MemRecords : Records {
    val data = mutableMapOf<String, MutableMap<String, JSONObject>>()
    override fun list(coll: String): Map<String, JSONObject> = data[coll].orEmpty().mapValues { JSONObject(it.value.toString()) }
    override fun set(coll: String, id: String, fields: JSONObject) {
        val rec = data.getOrPut(coll) { mutableMapOf() }.getOrPut(id) { JSONObject() }
        for (k in fields.keys()) rec.put(k, fields.get(k))
    }
    override fun delete(coll: String, id: String) { data[coll]?.remove(id) }
    override fun batch(writes: List<LayerClient.Write>) = writes.forEach { if (it.fields == null) delete(it.coll, it.id) else set(it.coll, it.id, it.fields!!) }
}

class PassTest {
    private val crypto = FakeCrypto()

    private fun device(name: String): Pair<Member, ByteArray> {
        val id = crypto.newIdentity()
        return Member(Vault.newId(), name, "phone", crypto.recipientOf(id)) to id
    }

    @Test fun memberFlow() {
        val r = MemRecords()
        val v = Vault(r, crypto)
        val (pixel, pixelId) = device("Pixel")
        val (fold, foldId) = device("Fold")

        val key = v.create(pixel, v.load(pixel.id).access)
        val vault = crypto.vaultId(key)
        try { v.create(fold, v.load(fold.id).access); fail("second vault") } catch (_: IllegalStateException) {}
        v.put(key, null, "example/bank", "bank.example.com", "pw1\nlogin: test-user")

        // The Fold asks; the Pixel sees it pending; the Fold can't unlock yet.
        v.join(fold)
        val seenByPixel = v.load(pixel.id).access
        assertEquals(listOf("Fold"), seenByPixel.pending.map { it.name })
        val seenByFold = v.load(fold.id).access
        assertNull(seenByFold.mine)
        assertEquals(fold.id, seenByFold.myRequest?.id)
        try { v.unlock(foldId, seenByFold); fail("unlocked before approval") } catch (_: IllegalStateException) {}

        // Approve: now the Fold opens the same vault key and reads the entry.
        v.approve(v.unlock(pixelId, seenByPixel), fold, pixel.id)
        val after = v.load(fold.id)
        assertTrue(after.access.pending.isEmpty())
        val foldKey = v.unlock(foldId, after.access)
        assertEquals(vault, crypto.vaultId(foldKey))
        val body = v.reveal(foldKey, after.entries.single())
        assertEquals("pw1", body.password)
        assertEquals("test-user", body.username)

        // Edit keeps prev; all records are test-marked.
        val e = v.put(foldKey, after.entries.single(), "example/bank", "bank.example.com", "pw2\nlogin: test-user")
        assertEquals("pw1\nlogin: test-user", String(crypto.open(key, e.id, e.prev)))
        assertTrue(r.data.values.flatMap { it.values }.all { it.optBoolean("test") })

        // A body can't be moved to another entry.
        try { crypto.open(key, "other", e.body); fail("moved body opened") } catch (_: Exception) {}

        // Revoke the Fold and rotate: new key, bodies re-sealed, Pixel still reads, Fold can't.
        val snap = v.load(pixel.id)
        val (newKey, dropped) = v.revokeAndRotate(key, fold.id, snap)
        assertTrue(dropped.isEmpty())
        val rotated = v.load(pixel.id)
        assertEquals(crypto.vaultId(newKey), rotated.access.vault)
        assertEquals("pw2", v.reveal(v.unlock(pixelId, rotated.access), rotated.entries.single()).password)
        assertEquals("pw1\nlogin: test-user", String(crypto.open(newKey, e.id, rotated.entries.single().prev)))
        assertNull(v.load(fold.id).access.mine)
        try { v.reveal(key, rotated.entries.single()); fail("old key opened rotated body") } catch (_: Exception) {}

        // Samples, then wipe removes test entries and all access records.
        assertEquals(12, v.addSamples(newKey))
        assertTrue(v.load(pixel.id).entries.all { "example" in it.path })
        v.wipe(v.load(pixel.id))
        val wiped = v.load(pixel.id)
        assertTrue(wiped.entries.isEmpty() && wiped.access.wraps.isEmpty() && wiped.access.members.isEmpty() && wiped.access.noVault)
    }

    @Test fun denyRemovesRequest() {
        val r = MemRecords()
        val v = Vault(r, crypto)
        val (pixel, _) = device("Pixel")
        val (fold, _) = device("Fold")
        v.create(pixel, v.load(pixel.id).access)
        v.join(fold)
        v.deny(v.load(pixel.id).access.pending.single())
        assertTrue(v.load(pixel.id).access.pending.isEmpty())
        // Denied ≠ wiped: the record stays, marked removed, so the Fold shows
        // "No access" instead of asking again by itself.
        val seen = v.load(fold.id).access
        assertNull(seen.myRequest)
        assertTrue(seen.removed && seen.myRecord != null)
        // "Ask for access" clears it.
        v.join(fold)
        assertEquals(listOf("Fold"), v.load(pixel.id).access.pending.map { it.name })
        assertFalse(v.load(fold.id).access.removed)
    }

    @Test fun revokedIsNotWiped() {
        val r = MemRecords()
        val v = Vault(r, crypto)
        val (pixel, pixelId) = device("Pixel")
        val (fold, _) = device("Fold")
        val key = v.create(pixel, v.load(pixel.id).access)
        v.join(fold)
        v.approve(key, fold, pixel.id)
        v.revokeAndRotate(v.unlock(pixelId, v.load(pixel.id).access), fold.id, v.load(pixel.id))
        val revoked = v.load(fold.id).access
        assertTrue(revoked.mine == null && revoked.removed && revoked.myRecord != null)
        assertTrue(v.load(pixel.id).access.pending.isEmpty())
        // After a wipe the record is gone entirely: that's the case that re-asks automatically.
        v.wipe(v.load(pixel.id))
        assertNull(v.load(fold.id).access.myRecord)
    }

    @Test fun currentVaultPrefersMostWrapsThenOldest() {
        fun w(v: String, t: Long) = Wrap("x$t", "phone", v, "", "m$t", "", created = t)
        assertEquals("a", Access.currentVault(listOf(w("b", 1), w("a", 5), w("a", 6))))
        assertEquals("b", Access.currentVault(listOf(w("b", 1), w("a", 5))))
        assertEquals("", Access.currentVault(emptyList()))
    }

    @Test fun search() {
        val es = listOf(Entry("1", "work/example-vpn", "vpn.example.com"), Entry("2", "example/bank", "bank.example.com"))
        assertEquals(listOf("1"), Search.filter(es, "VPN work").map { it.id })
        assertEquals(listOf("2"), Search.filter(es, "bank.example").map { it.id })
        assertEquals(2, Search.filter(es, " ").size)
        assertTrue(Search.filter(es, "shop").isEmpty())
    }

    @Test fun generator() {
        repeat(50) {
            val p = Generator.generate(Generator.Options(12, lower = true, upper = false, digits = true, symbols = false))
            assertEquals(12, p.length)
            assertTrue(p.any { it.isDigit() } && p.any { it.isLowerCase() })
            assertFalse(p.any { it.isUpperCase() || it in Generator.SYMBOLS })
        }
        val all = Generator.generate(Generator.Options(4))
        assertTrue(all.any { it in Generator.SYMBOLS } && all.any { it.isUpperCase() })
        try { Generator.generate(Generator.Options(3)); fail("too short") } catch (_: IllegalArgumentException) {}
        try { Generator.generate(Generator.Options(8, false, false, false, false)); fail("no classes") } catch (_: IllegalArgumentException) {}
        assertNotEquals(Generator.generate(Generator.Options()), Generator.generate(Generator.Options()))
    }

    @Test fun totpRfc6238() {
        val url = "otpauth://totp/x?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&digits=8"
        val p = Totp.parse(url, "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", "8", null, null, "totp")!!
        assertEquals("94287082", Totp.code(p, 59_000))
        assertEquals("07081804", Totp.code(p, 1111111109_000))
        assertEquals("89005924", Totp.code(p, 1234567890_000))
        assertEquals(25, Totp.remaining(p, 65_000))
        assertNull(Totp.parse(url, "GEZ", null, null, null, "hotp"))
    }

    @Test fun bodyParsing() {
        val b = Body("s3cret\r\nLogin: me\nnote: x\notpauth://totp/a?secret=GEZDGNBV")
        assertEquals("s3cret", b.password)
        assertEquals("me", b.username)
        // Lines shown as fields (username, url, otpauth) aren't repeated under Other lines.
        assertEquals("note: x", b.extra)
        assertTrue(b.otpauth!!.startsWith("otpauth://"))
        val sample = Body("pw\nlogin: otp-tester\nurl: https://wiki.example.com/login\nemail: second@example.com\notpauth://totp/E:x?secret=GEZDGNBV\nkey: value")
        assertEquals("otp-tester", sample.username)
        assertEquals("https://wiki.example.com/login", sample.url)
        assertEquals("email: second@example.com\nkey: value", sample.extra)
        assertEquals("", Body("pw\nlogin: a").extra)
    }

    @Test fun autofillMatching() {
        val bank = Entry("1", "example/bank", "https://www.bank.example.com/login")
        assertTrue(Match.matches(bank, "bank.example.com", isWeb = true))
        assertTrue(Match.matches(bank, "login.bank.example.com", isWeb = true))
        assertFalse(Match.matches(bank, "evilbank.example.com", isWeb = true))
        assertFalse(Match.matches(bank, "com.example.bank", isWeb = false))
        val app = Entry("2", "apps/example-android", "com.example.android")
        assertTrue(Match.matches(app, "com.example.android", isWeb = false))
        assertFalse(Match.matches(app, "com.example.android.evil", isWeb = false))
        assertTrue(Match.matches(Entry("3", "sites/shop.example.org"), "shop.example.org", isWeb = true))
    }
}
