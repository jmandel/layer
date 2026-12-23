package dev.mandel.layer.pass

import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.vault.Membership

/** The vault's crypto (core/vault in Go via [GoCrypto]; a fake in tests). */
typealias PassCrypto = dev.mandel.layer.vault.VaultCrypto
typealias Records = dev.mandel.layer.vault.Records
typealias LayerRecords = dev.mandel.layer.vault.LayerRecords

/**
 * Pass's entries on top of its vault ([Membership] for [PassSpec], shared
 * with Codes), mirroring core/pass. Every record written is marked
 * test: true (prototype: test data only).
 */
class Vault(private val r: Records, private val crypto: PassCrypto, private val now: () -> Long = System::currentTimeMillis) {
    data class Snapshot(val entries: List<Entry>, val access: Access) {
        // Prepare complete browse sections with the local read, before publishing the snapshot.
        internal val sections = folders(entries)
    }

    val members = Membership(PassSpec, r, crypto, now)

    fun load(me: String): Snapshot {
        val entries = r.list(Colls.ENTRY).map { (id, o) -> Entry.from(id, o) }.filter { it.path.isNotEmpty() }.sortedBy { it.path.lowercase() }
        return Snapshot(entries, members.load(me))
    }

    /** Publish this device's pass identity (public half), asking to open the vault. */
    fun join(m: Member) = members.join(m)

    /** Make a vault key and wrap it for [m]; refuses when a vault exists. */
    fun create(m: Member, access: Access): ByteArray = members.create(m, access)

    /** Wrap the vault key for [m] (the "Allow <device>?" answer). */
    fun approve(key: ByteArray, m: Member, by: String) = members.approve(key, m, by)

    /** Refuse a request: the member record is marked removed (the device shows "No access" and can ask again). */
    fun deny(m: Member) = members.deny(m)

    /** Unwrap the vault key with this phone's identity. */
    fun unlock(identity: ByteArray, access: Access): ByteArray = members.unlock(identity, access)

    /** Every body (and prev) sealed with [oldKey], re-sealed with [key]. */
    fun resealWrites(oldKey: ByteArray, key: ByteArray, entries: List<Entry>): List<LayerClient.Write> {
        val old = crypto.vaultId(oldKey)
        return entries.mapNotNull { e ->
            val f = org.json.JSONObject()
            for ((field, sealed) in listOf("body" to e.body, "prev" to e.prev)) {
                if (sealed.isEmpty() || crypto.sealedVault(sealed) != old) continue
                f.put(field, crypto.seal(key, e.id, crypto.open(oldKey, e.id, sealed)))
            }
            if (f.length() > 0) LayerClient.Write(Colls.ENTRY, e.id, f) else null
        }
    }

    /**
     * Remove a device and rotate: a new vault key, every body re-sealed, wraps
     * redone for the remaining phones and desktops, in one batch. YubiKey
     * wraps can't be redone here; they're removed and returned by name.
     */
    fun revokeAndRotate(oldKey: ByteArray, revoke: String, snap: Snapshot): Pair<ByteArray, List<String>> =
        members.revokeAndRotate(oldKey, revoke, snap.access) { old, new -> resealWrites(old, new, snap.entries) }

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
        val writes = snap.entries.filter { it.test }.map { LayerClient.Write(Colls.ENTRY, it.id, null) } + members.wipeWrites(snap.access)
        r.batch(writes)
        return writes.count { it.coll == Colls.ENTRY }
    }

    companion object {
        fun newId(): String = Membership.newId()
    }
}
