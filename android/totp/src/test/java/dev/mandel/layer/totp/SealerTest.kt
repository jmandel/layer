package dev.mandel.layer.totp

import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.vault.VaultCrypto
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * A fake layer with the real one's semantics (core/state.go): each field is
 * last-writer-wins by stamp; deleting a record writes a tombstone that hides
 * fields written at or before it; a write after the tombstone brings the
 * record back; Trash ([deleted]) lists deleted records with their hidden
 * fields. [history] keeps every value ever written (the old segments).
 */
class FakeLayer : AccountStore {
    private class Cell(val v: Any, val at: Long)
    private class Rec { val fields = mutableMapOf<String, Cell>(); var deleted: Long? = null }
    private val data = mutableMapOf<String, MutableMap<String, Rec>>()
    private var clock = 0L
    val history = mutableListOf<String>()
    /** Corrupts what's written to a field (to test the read-back check). */
    var mangle: (id: String, field: String, v: Any) -> Any = { _, _, v -> v }

    private fun live(r: Rec) = r.fields.filter { (_, c) -> r.deleted.let { it == null || c.at > it } }
    private fun json(m: Map<String, Cell>) = JSONObject().apply { m.forEach { (k, c) -> put(k, c.v) } }

    override fun list(coll: String): Map<String, JSONObject> =
        data[coll].orEmpty().mapNotNull { (id, r) -> live(r).takeIf { it.isNotEmpty() }?.let { id to json(it) } }.toMap()

    override fun deleted(coll: String): Map<String, JSONObject> =
        data[coll].orEmpty().filter { (_, r) -> r.deleted != null && live(r).isEmpty() && r.fields.isNotEmpty() }
            .mapValues { (_, r) -> json(r.fields) }

    override fun set(coll: String, id: String, fields: JSONObject) {
        val t = ++clock
        val r = data.getOrPut(coll) { mutableMapOf() }.getOrPut(id) { Rec() }
        for (k in fields.keys()) {
            val v = mangle(id, k, fields.get(k))
            r.fields[k] = Cell(v, t)
            history += "$coll/$id/$k=$v"
        }
    }

    override fun delete(coll: String, id: String) {
        data.getOrPut(coll) { mutableMapOf() }.getOrPut(id) { Rec() }.deleted = ++clock
    }

    override fun batch(writes: List<LayerClient.Write>) = writes.forEach { if (it.fields == null) delete(it.coll, it.id) else set(it.coll, it.id, it.fields!!) }

    /** Every value currently held, live or in Trash (what a checkpoint would keep). */
    fun current(): String = data.flatMap { (coll, recs) -> recs.flatMap { (id, r) -> r.fields.map { (k, c) -> "$coll/$id/$k=${c.v}" } } }.joinToString("\n")
}

/** JVM stand-in for core/vault's crypto ("codes1.<vault>.<AES-GCM>" bound to the record id). */
class FakeCrypto : VaultCrypto {
    private val rng = SecureRandom()
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    override fun newIdentity() = ByteArray(32).also(rng::nextBytes)
    override fun recipientOf(identity: ByteArray) = "fake1" + hex(sha(identity)).take(20)
    override fun fingerprint(recipient: String) = hex(sha(recipient.toByteArray())).take(12).uppercase().chunked(4).joinToString("-")
    override fun newVaultKey() = ByteArray(32).also(rng::nextBytes)
    override fun vaultId(key: ByteArray) = hex(sha(key + "codes".toByteArray())).take(16)
    override fun sealedVault(sealed: String) = sealed.split('.').takeIf { it.size == 3 && it[0] == "codes1" }?.get(1).orEmpty()
    override fun wrap(recipient: String, key: ByteArray) = recipient + ":" + Base64.getEncoder().encodeToString(key)
    override fun unwrap(identity: ByteArray, blob: String): ByteArray {
        val (to, body) = blob.split(':')
        check(to == recipientOf(identity)) { "no identity matched" }
        return Base64.getDecoder().decode(body)
    }
    override fun seal(key: ByteArray, id: String, text: ByteArray): String {
        val nonce = ByteArray(12).also(rng::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(id.toByteArray())
        return "codes1." + vaultId(key) + "." + Base64.getUrlEncoder().encodeToString(nonce + c.doFinal(text))
    }
    override fun open(key: ByteArray, id: String, sealed: String): ByteArray {
        val parts = sealed.split('.')
        check(parts.size == 3 && parts[1] == vaultId(key)) { "sealed with another vault key" }
        val raw = Base64.getUrlDecoder().decode(parts[2])
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw, 0, 12))
        c.updateAAD(id.toByteArray())
        return c.doFinal(raw, 12, raw.size - 12)
    }
}

class SealerTest {
    private val crypto = FakeCrypto()
    private val acc = Vault.ACCOUNTS
    private val secrets = mapOf("a1" to "JBSWY3DPEHPK3PXP", "a2" to "GEZDGNBVGY3TQOJQ", "a3" to "KRSXG5CTMVRXEZLU", "gone" to "MFRGGZDFMZTWQ2LK")

    /** Plaintext accounts as Codes wrote them before the vault; "gone" deleted (in Trash). */
    private fun legacyLayer() = FakeLayer().apply {
        for ((id, s) in secrets) set(acc, id, JSONObject().put("issuer", "Issuer $id").put("label", "me").put("secret", s).put("digits", 6).put("period", 30))
        set(acc, "usage-only", JSONObject().put("issuer", "Broken").put("secret", "not base32!"))
        delete(acc, "gone")
    }

    @Test fun migrationSealsVerifiesAndClears() {
        val layer = legacyLayer()
        val key = crypto.newVaultKey()
        val r = Sealer(layer, crypto).run(key)
        assertTrue(r.failed.toString(), r.ok)
        assertEquals(4, r.sealed)
        assertEquals(4, r.cleared)

        // Live accounts: plaintext gone, sealed opens to the old secret, names and parameters kept.
        val live = layer.list(acc)
        for (id in listOf("a1", "a2", "a3")) {
            val o = live.getValue(id)
            assertEquals("", o.getString("secret"))
            assertEquals(secrets[id], String(crypto.open(key, id, o.getString("sealed"))))
            assertEquals("Issuer $id", o.getString("issuer"))
            assertEquals(6, o.getInt("digits"))
        }
        // The trashed account stayed in Trash (not brought back), sealed, plaintext gone.
        assertNull(live["gone"])
        val trashed = layer.deleted(acc).getValue("gone")
        assertEquals("", trashed.getString("secret"))
        assertEquals(secrets["gone"], String(crypto.open(key, "gone", trashed.getString("sealed"))))
        // An unusable "secret" isn't touched (nothing to seal) and nothing is lost.
        assertEquals("not base32!", live.getValue("usage-only").getString("secret"))
        // No plaintext secret anywhere in current state, live or Trash.
        val now = layer.current()
        for (s in secrets.values) assertFalse("plaintext $s still held", s in now)
        // (The old values are only in history, i.e. old segments, until a checkpoint covers them.)
        assertTrue(layer.history.any { secrets.getValue("a1") in it })

        // What the second phone (no key yet) reads: names, no secret, not readable.
        val seen = live.map { (id, o) -> Account.fromJson(id, o) }.filter { it.sealed.isNotEmpty() }
        assertEquals(3, seen.size)
        assertTrue(seen.all { !it.readable && it.title.startsWith("Issuer") })

        // Running again finds nothing to do.
        assertFalse(Sealer(layer, crypto).needed(key))
        assertEquals(Sealer.Report(0, 0, emptyList()), Sealer(layer, crypto).run(key))
    }

    @Test fun aMismatchLeavesEveryPlaintextInPlace() {
        val layer = legacyLayer()
        // The layer returns a different sealed value for a2 than was written.
        layer.mangle = { id, f, v -> if (id == "a2" && f == "sealed") crypto.seal(crypto.newVaultKey(), id, "AAAAAAAAAAAAAAAA".toByteArray()) else v }
        val r = Sealer(layer, crypto).run(crypto.newVaultKey())
        assertFalse(r.ok)
        assertEquals(0, r.cleared)
        assertEquals(listOf("Issuer a2 / me"), r.failed)
        val live = layer.list(acc)
        for (id in listOf("a1", "a2", "a3")) assertEquals(secrets[id], live.getValue(id).getString("secret"))
        assertEquals(secrets["gone"], layer.deleted(acc).getValue("gone").getString("secret"))
        assertNull(live["gone"])
    }

    @Test fun laterPlaintextIsSealedAndWinsOverAnOlderSeal() {
        val layer = legacyLayer()
        val key = crypto.newVaultKey()
        Sealer(layer, crypto).run(key)
        // An older Codes on the other phone re-imports a1 with a new secret, in plaintext.
        layer.set(acc, "a1", JSONObject().put("issuer", "Issuer a1").put("secret", "ONSWG4TFOQONSWG4TFOQ"))
        assertTrue(Sealer(layer, crypto).needed(key))
        val r = Sealer(layer, crypto).run(key)
        assertEquals(1, r.cleared)
        val o = layer.list(acc).getValue("a1")
        assertEquals("ONSWG4TFOQONSWG4TFOQ", String(crypto.open(key, "a1", o.getString("sealed"))))
        assertEquals("", o.getString("secret"))
    }

    @Test fun reSealsAnotherVaultsSecretsWithItsKey() {
        val layer = legacyLayer()
        val other = crypto.newVaultKey()
        Sealer(layer, crypto).run(other) // a vault made on the other phone while apart
        val key = crypto.newVaultKey()
        assertFalse(Sealer(layer, crypto).needed(key)) // without the other key, nothing it can do
        val r = Sealer(layer, crypto).run(key, mapOf(crypto.vaultId(other) to other))
        assertEquals(4, r.sealed)
        for ((id, o) in layer.list(acc) + layer.deleted(acc)) {
            if (id == "usage-only") continue
            assertEquals(secrets[id], String(crypto.open(key, id, o.getString("sealed"))))
        }
        assertNull(layer.list(acc)["gone"])
    }

    @Test fun rotationReSealsLiveAndTrashAndRefusesForeignSeals() {
        val layer = legacyLayer()
        val key = crypto.newVaultKey()
        Sealer(layer, crypto).run(key)
        val nk = crypto.newVaultKey()
        layer.batch(Sealer(layer, crypto).resealWrites(key, nk))
        assertNull(layer.list(acc)["gone"])
        for ((id, o) in layer.list(acc) + layer.deleted(acc)) {
            if (id == "usage-only") continue
            assertEquals(secrets[id], String(crypto.open(nk, id, o.getString("sealed"))))
        }
        layer.set(acc, "x", JSONObject().put("issuer", "X").put("sealed", crypto.seal(crypto.newVaultKey(), "x", "AAAA".toByteArray())))
        try {
            Sealer(layer, crypto).resealWrites(nk, crypto.newVaultKey())
            fail("rotated over a secret sealed under another vault")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("another vault key"))
        }
    }
}
