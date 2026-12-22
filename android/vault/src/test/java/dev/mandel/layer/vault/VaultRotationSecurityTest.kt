package dev.mandel.layer.vault

import dev.mandel.layer.client.LayerClient
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class VaultRotationSecurityTest {
    private class MemRecords : Records {
        val data = mutableMapOf<String, MutableMap<String, JSONObject>>()
        override fun list(coll: String): Map<String, JSONObject> =
            data[coll].orEmpty().mapValues { JSONObject(it.value.toString()) }
        override fun set(coll: String, id: String, fields: JSONObject) {
            val cur = data.getOrPut(coll) { mutableMapOf() }.getOrPut(id) { JSONObject() }
            for (k in fields.keys()) cur.put(k, fields.get(k))
        }
        override fun delete(coll: String, id: String) {
            data[coll]?.remove(id)
        }
        override fun batch(writes: List<LayerClient.Write>) {
            for (w in writes) {
                if (w.fields == null) delete(w.coll, w.id) else set(w.coll, w.id, w.fields!!)
            }
        }
    }

    private class GcmCrypto : VaultCrypto {
        private val rng = SecureRandom()
        private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

        override fun newIdentity() = ByteArray(32).also(rng::nextBytes)
        override fun recipientOf(identity: ByteArray) = "age1pq1" + hex(sha(identity)).take(24)
        override fun fingerprint(recipient: String) = hex(sha(recipient.toByteArray())).take(12).uppercase()
        override fun newVaultKey() = ByteArray(32).also(rng::nextBytes)
        override fun vaultId(key: ByteArray) = hex(sha(key + "id".toByteArray())).take(16)
        override fun sealedVault(sealed: String) = sealed.split('.').getOrElse(1) { "" }
        override fun wrap(recipient: String, key: ByteArray): String {
            val pad = sha(recipient.toByteArray())
            val enc = ByteArray(32) { (key[it].toInt() xor pad[it].toInt()).toByte() }
            return "$recipient:${Base64.getEncoder().encodeToString(enc)}"
        }
        override fun unwrap(identity: ByteArray, blob: String): ByteArray {
            val (to, body) = blob.split(':', limit = 2)
            check(to == recipientOf(identity)) { "wrong identity" }
            val pad = sha(to.toByteArray())
            val b = Base64.getDecoder().decode(body)
            return ByteArray(32) { (b[it].toInt() xor pad[it].toInt()).toByte() }
        }
        override fun seal(key: ByteArray, id: String, text: ByteArray): String {
            val nonce = ByteArray(12).also(rng::nextBytes)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            c.updateAAD("codes:$id:${vaultId(key)}".toByteArray())
            return "codes1.${vaultId(key)}.${Base64.getUrlEncoder().withoutPadding().encodeToString(nonce + c.doFinal(text))}"
        }
        override fun open(key: ByteArray, id: String, sealed: String): ByteArray {
            val parts = sealed.split('.')
            check(parts.size == 3 && parts[1] == vaultId(key)) { "wrong vault" }
            val raw = Base64.getUrlDecoder().decode(parts[2])
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw, 0, 12))
            c.updateAAD("codes:$id:${vaultId(key)}".toByteArray())
            return c.doFinal(raw, 12, raw.size - 12)
        }
    }

    private val spec = VaultSpec("codes", "totp.", test = false)

    @Test
    fun rotateDoesNotWrapToSwappedRecipient() {
        val crypto = GcmCrypto()
        val r = MemRecords()
        val m = Membership(spec, r, crypto)

        val phoneId = crypto.newIdentity()
        val phone = Member("phone", "Phone", "phone", crypto.recipientOf(phoneId))
        val foldId = crypto.newIdentity()
        val fold = Member("fold", "Fold", "phone", crypto.recipientOf(foldId))
        val otherId = crypto.newIdentity()
        val other = Member("other", "Other", "phone", crypto.recipientOf(otherId))
        val evilId = crypto.newIdentity()
        val evilRecipient = crypto.recipientOf(evilId)

        val oldKey = m.create(phone, m.load(phone.id))
        m.join(fold)
        m.approve(oldKey, fold, by = phone.id)
        m.join(other)
        m.approve(oldKey, other, by = phone.id)

        // Attacker without the vault key swaps fold's recipient before a rotation.
        r.set(spec.members, "fold", JSONObject().put("recipient", evilRecipient))

        val (newKey, _) = m.revokeAndRotate(oldKey, revoke = other.id, access = m.load(phone.id), reseal = { _, _ -> emptyList() })

        // Fold's wrap must have been dropped (not wrapped to evil), requiring re-approval.
        val afterPhone = m.load(phone.id)
        assertEquals(crypto.vaultId(newKey), afterPhone.vault)
        assertArrayEquals(newKey, m.unlock(phoneId, afterPhone))
        assertNull("tampered member wrap must be dropped", r.data[spec.wraps]?.get("fold"))
        assertEquals(listOf("fold"), afterPhone.pending.map { it.id })
        assertNull(m.unlockIfAllowed(evilId, m.load("fold")))
    }

    @Test
    fun rotateRejectsStrippedAndReplayedRecipientSeal() {
        val crypto = GcmCrypto()
        val r = MemRecords()
        val m = Membership(spec, r, crypto)

        val phoneId = crypto.newIdentity()
        val phone = Member("phone", "Phone", "phone", crypto.recipientOf(phoneId))
        val foldId = crypto.newIdentity()
        val fold = Member("fold", "Fold", "phone", crypto.recipientOf(foldId))
        val tabletId = crypto.newIdentity()
        val tablet = Member("tablet", "Tablet", "phone", crypto.recipientOf(tabletId))
        val otherId = crypto.newIdentity()
        val other = Member("other", "Other", "phone", crypto.recipientOf(otherId))
        val evilRecipient = crypto.recipientOf(crypto.newIdentity())

        val oldKey = m.create(phone, m.load(phone.id))
        m.join(fold); m.approve(oldKey, fold, by = phone.id)
        m.join(tablet); m.approve(oldKey, tablet, by = phone.id)
        m.join(other); m.approve(oldKey, other, by = phone.id)

        // Downgrade attack: strip recipient_seal and swap fold's recipient.
        r.set(spec.members, "fold", JSONObject().put("recipient", evilRecipient))
        r.set(spec.wraps, "fold", JSONObject().put("recipient_seal", ""))

        // Cross-member replay: copy phone's recipient_seal onto tablet.
        val phoneSeal = r.data[spec.wraps]!!["phone"]!!.getString("recipient_seal")
        r.set(spec.wraps, "tablet", JSONObject().put("recipient_seal", phoneSeal))

        m.revokeAndRotate(oldKey, revoke = other.id, access = m.load(phone.id), reseal = { _, _ -> emptyList() })

        assertNull("downgraded fold wrap must be dropped", r.data[spec.wraps]?.get("fold"))
        assertNull("replayed tablet wrap must be dropped", r.data[spec.wraps]?.get("tablet"))
        assertNotNull("owner wrap must remain", r.data[spec.wraps]?.get("phone"))
    }

    @Test
    fun rotateLocalPinBlocksCompromisedMemberAndMigratesLegacySelf() {
        val crypto = GcmCrypto()
        val r = MemRecords()
        val m = Membership(spec, r, crypto)

        val phoneId = crypto.newIdentity()
        val phone = Member("phone", "Phone", "phone", crypto.recipientOf(phoneId))
        val foldId = crypto.newIdentity()
        val fold = Member("fold", "Fold", "phone", crypto.recipientOf(foldId))
        val evilId = crypto.newIdentity()
        val evilRecipient = crypto.recipientOf(evilId)

        val oldKey = m.create(phone, m.load(phone.id))
        m.join(fold); m.approve(oldKey, fold, by = phone.id)

        // Legacy self-wrap (no recipient_seal) + compromised member forging recipient_seal for fold.
        r.set(spec.wraps, "phone", JSONObject().put("recipient_seal", ""))
        val forgedSeal = crypto.seal(oldKey, "wrap-recipient:fold", evilRecipient.toByteArray(Charsets.UTF_8))
        r.set(spec.members, "fold", JSONObject().put("recipient", evilRecipient))
        r.set(spec.wraps, "fold", JSONObject().put("recipient_seal", forgedSeal))

        val (newKey, _) = m.revokeAndRotate(
            oldKey = oldKey,
            revoke = "revoked-other",
            access = m.load(phone.id),
            pinnedRecipients = mapOf(phone.id to phone.recipient, fold.id to fold.recipient),
            reseal = { _, _ -> emptyList() },
        )

        assertNull("forged fold wrap must be blocked by local pin", r.data[spec.wraps]?.get("fold"))
        val after = m.load(phone.id)
        assertArrayEquals(newKey, m.unlock(phoneId, after))
        assertTrue(
            "migrated self wrap must carry a fresh recipient_seal",
            r.data[spec.wraps]!!["phone"]!!.optString("recipient_seal").isNotEmpty(),
        )
    }
}
