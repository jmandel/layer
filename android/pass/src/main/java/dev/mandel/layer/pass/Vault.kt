package dev.mandel.layer.pass

import dev.mandel.layer.client.LayerClient
import org.json.JSONObject
import java.security.SecureRandom

/**
 * The vault's crypto, implemented by core/pass in Go (passcore.aar, see
 * [GoCrypto]) so the phone and `layer pass` on the desktop share one
 * implementation. Unit tests use a fake.
 */
interface PassCrypto {
    fun newIdentity(): ByteArray
    fun recipientOf(identity: ByteArray): String
    fun fingerprint(recipient: String): String
    fun newVaultKey(): ByteArray
    fun vaultId(key: ByteArray): String
    fun sealedVault(sealed: String): String
    fun wrap(recipient: String, key: ByteArray): String
    fun unwrap(identity: ByteArray, blob: String): ByteArray
    fun seal(key: ByteArray, id: String, text: ByteArray): String
    fun open(key: ByteArray, id: String, sealed: String): ByteArray
}

/** What the vault needs from the layer: LayerClient on the phone, a map in tests. */
interface Records {
    fun list(coll: String): Map<String, JSONObject>
    fun set(coll: String, id: String, fields: JSONObject)
    fun delete(coll: String, id: String)
    fun batch(writes: List<LayerClient.Write>)
}

class LayerRecords(private val c: LayerClient) : Records {
    override fun list(coll: String): Map<String, JSONObject> {
        val o = c.list(coll)
        return o.keys().asSequence().associateWith { o.getJSONObject(it) }
    }
    override fun set(coll: String, id: String, fields: JSONObject) = c.set(coll, id, fields)
    override fun delete(coll: String, id: String) = c.delete(coll, id)
    override fun batch(writes: List<LayerClient.Write>) = c.batch(writes)
}

/**
 * Vault operations, mirroring core/pass/vault.go. Every record written is
 * marked test: true (prototype: test data only).
 */
class Vault(private val r: Records, private val crypto: PassCrypto, private val now: () -> Long = System::currentTimeMillis) {
    data class Snapshot(val entries: List<Entry>, val access: Access)

    fun load(me: String): Snapshot {
        val entries = r.list(Colls.ENTRY).map { (id, o) -> Entry.from(id, o) }.filter { it.path.isNotEmpty() }.sortedBy { it.path.lowercase() }
        val wraps = r.list(Colls.WRAP).map { (id, o) -> Wrap.from(id, o) }.filter { it.vault.isNotEmpty() }
        val members = r.list(Colls.MEMBER).map { (id, o) -> Member.from(id, o) }.filter { it.recipient.isNotEmpty() }.sortedBy { it.created }
        return Snapshot(entries, Access(Access.currentVault(wraps), wraps, members, me))
    }

    /** Publish this device's pass identity (public half), asking to open the vault. */
    fun join(m: Member) = r.set(Colls.MEMBER, m.id, m.copy(created = if (m.created == 0L) now() else m.created, test = true, removed = false).toJson())

    /** Make a vault key and wrap it for [m]; refuses when a vault exists. */
    fun create(m: Member, access: Access): ByteArray {
        check(access.noVault) { "A vault already exists; ask an unlocked device to approve this one" }
        join(m)
        val key = crypto.newVaultKey()
        approve(key, m, by = m.id)
        return key
    }

    /** Wrap the vault key for [m] (the "Allow <device>?" answer). */
    fun approve(key: ByteArray, m: Member, by: String) {
        val w = Wrap(m.id, m.kind, crypto.vaultId(key), crypto.wrap(m.recipient, key), m.id, m.name, by, now())
        r.set(Colls.WRAP, m.id, w.toJson())
    }

    /** Refuse a request: the member record is marked removed (the device shows "No access" and can ask again). */
    fun deny(m: Member) = r.set(Colls.MEMBER, m.id, JSONObject().put("removed", true))

    /** Unwrap the vault key with this phone's identity. */
    fun unlock(identity: ByteArray, access: Access): ByteArray {
        val w = access.mine ?: error("This phone hasn't been allowed to open the vault yet")
        val key = crypto.unwrap(identity, w.blob)
        check(crypto.vaultId(key) == access.vault) { "Wrap holds the wrong vault key" }
        return key
    }

    /**
     * Remove a device and rotate: a new vault key, every body re-sealed, wraps
     * redone for the remaining phones and desktops, in one batch. YubiKey
     * wraps can't be redone here; they're removed and returned by name.
     */
    fun revokeAndRotate(oldKey: ByteArray, revoke: String, snap: Snapshot): Pair<ByteArray, List<String>> {
        val key = crypto.newVaultKey()
        val old = crypto.vaultId(oldKey)
        val writes = mutableListOf<LayerClient.Write>()
        writes += LayerClient.Write(Colls.WRAP, revoke, null)
        writes += LayerClient.Write(Colls.MEMBER, revoke, JSONObject().put("removed", true))
        for (e in snap.entries) {
            val f = JSONObject()
            for ((field, sealed) in listOf("body" to e.body, "prev" to e.prev)) {
                if (sealed.isEmpty() || crypto.sealedVault(sealed) != old) continue
                f.put(field, crypto.seal(key, e.id, crypto.open(oldKey, e.id, sealed)))
            }
            if (f.length() > 0) writes += LayerClient.Write(Colls.ENTRY, e.id, f)
        }
        val dropped = mutableListOf<String>()
        val members = snap.access.members.filter { !it.removed }.associateBy { it.id }
        for (w in snap.access.wraps) {
            val m = members[w.member]
            if (w.member == revoke) continue
            if (w.vault == old && m != null && w.kind != "yubikey") {
                writes += LayerClient.Write(Colls.WRAP, m.id, Wrap(m.id, m.kind, crypto.vaultId(key), crypto.wrap(m.recipient, key), m.id, m.name, snap.access.me, now()).toJson())
            } else {
                writes += LayerClient.Write(Colls.WRAP, w.id, null)
                if (w.kind == "yubikey" && w.vault == old) dropped += w.name
            }
        }
        r.batch(writes)
        return key to dropped
    }

    fun reveal(key: ByteArray, e: Entry): Body = Body(String(crypto.open(key, e.id, e.body)))

    /** Create or update an entry; the previous body is kept in prev. */
    fun put(key: ByteArray, existing: Entry?, path: String, url: String, text: String): Entry {
        val p = path.trim().trim('/')
        require(p.isNotEmpty()) { "Name it first" }
        val id = existing?.id ?: newId()
        val e = Entry(id, p, url.trim(), crypto.seal(key, id, text.toByteArray()), existing?.body.orEmpty(), now(), test = true)
        r.set(Colls.ENTRY, id, e.toJson())
        return e
    }

    fun delete(e: Entry) = r.delete(Colls.ENTRY, e.id)
    fun restore(e: Entry) = r.set(Colls.ENTRY, e.id, e.toJson())

    /** ~12 obviously fake entries across folders, in one batch. */
    fun addSamples(key: ByteArray): Int {
        val gen = { Generator.generate(Generator.Options(20)) }
        val samples = listOf(
            Triple("example/bank", "bank.example.com", "${gen()}\nlogin: test-user\nnote: TEST DATA, not a real account"),
            Triple("example/email", "mail.example.com", "${gen()}\nlogin: test@example.com"),
            Triple("example/shop", "shop.example.org", "${gen()}\nlogin: shopper\nsecurity question: blue"),
            Triple("social/example-chat", "chat.example.net", "${gen()}\nusername: tester"),
            Triple("social/example-photos", "photos.example.net", "${gen()}\nemail: tester@example.net"),
            Triple("work/example-vpn", "vpn.example.com", "${gen()}\nlogin: t.user"),
            Triple("work/example-wiki", "wiki.example.com", "${gen()}\nlogin: t.user\nurl: https://wiki.example.com/login"),
            // RFC 6238's test secret ("12345678901234567890").
            Triple("2fa-test/example-totp", "totp.example.com", "${gen()}\nlogin: otp-tester\notpauth://totp/Example:otp-tester?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&issuer=Example"),
            Triple("wifi/example-home", "", "${gen()}\nssid: EXAMPLE-NET"),
            Triple("apps/example-android", "com.example.android", "${gen()}\nlogin: app-tester"),
            Triple("misc/example-pin", "", "0000\nnote: fake PIN"),
            Triple("misc/example-notes", "", "${gen()}\nline one\nline two\nkey: value"),
        )
        r.batch(samples.map { (path, url, text) ->
            val id = newId()
            LayerClient.Write(Colls.ENTRY, id, Entry(id, path, url, crypto.seal(key, id, text.toByteArray()), "", now(), true).toJson())
        })
        return samples.size
    }

    /** Delete every test entry and every wrap and member record. */
    fun wipe(snap: Snapshot): Int {
        val writes = snap.entries.filter { it.test }.map { LayerClient.Write(Colls.ENTRY, it.id, null) } +
            snap.access.wraps.map { LayerClient.Write(Colls.WRAP, it.id, null) } +
            snap.access.members.map { LayerClient.Write(Colls.MEMBER, it.id, null) }
        r.batch(writes)
        return writes.count { it.coll == Colls.ENTRY }
    }

    companion object {
        private val rng = SecureRandom()
        fun newId(): String = ByteArray(8).also(rng::nextBytes).joinToString("") { "%02x".format(it) }
    }
}
