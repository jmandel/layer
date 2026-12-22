package dev.mandel.layer.vault

import dev.mandel.layer.client.LayerClient
import org.json.JSONObject
import java.security.SecureRandom

/**
 * One vault (core/vault's Spec): [name] goes into every crypto label (so
 * Pass's and Codes' vaults never open as each other's), [prefix] is where
 * its member records live. [test] marks every record test: true (the Pass
 * prototype).
 *
 *   <prefix>wrap/<member id>    {kind, vault, blob, member, name, by, created, test}
 *   <prefix>member/<member id>  {name, kind, recipient, created, removed, test}
 */
data class VaultSpec(val name: String, val prefix: String, val test: Boolean) {
    val wraps get() = prefix + "wrap"
    val members get() = prefix + "member"
}

/**
 * The vault's crypto, implemented by core/vault in Go (vaultcore.aar, linked
 * by each app as its GoCrypto, bound to its vault's name) so phones and the
 * desktop share one implementation. Unit tests use a fake.
 */
interface VaultCrypto {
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

/** What a vault needs from the layer: LayerClient on the phone, a map in tests. */
interface Records {
    fun list(coll: String): Map<String, JSONObject>
    fun set(coll: String, id: String, fields: JSONObject)
    fun delete(coll: String, id: String)
    fun batch(writes: List<LayerClient.Write>)
}

open class LayerRecords(protected val c: LayerClient) : Records {
    override fun list(coll: String): Map<String, JSONObject> {
        val o = c.list(coll)
        return o.keys().asSequence().associateWith { o.getJSONObject(it) }
    }
    override fun set(coll: String, id: String, fields: JSONObject) = c.set(coll, id, fields)
    override fun delete(coll: String, id: String) = c.delete(coll, id)
    override fun batch(writes: List<LayerClient.Write>) = c.batch(writes)
}

data class Wrap(
    val id: String, val kind: String, val vault: String, val blob: String, val member: String,
    val name: String, val by: String = "", val created: Long = 0, val test: Boolean = true,
    val recipientSeal: String = "",
) {
    fun toJson(): JSONObject = JSONObject().put("kind", kind).put("vault", vault).put("blob", blob)
        .put("member", member).put("name", name).put("by", by).put("created", created).put("test", test)
        .apply { if (recipientSeal.isNotEmpty()) put("recipient_seal", recipientSeal) }

    companion object {
        fun from(id: String, o: JSONObject) = Wrap(
            id, o.optString("kind"), o.optString("vault"), o.optString("blob"), o.optString("member"),
            o.optString("name"), o.optString("by"), o.optLong("created"), o.optBoolean("test"),
            o.optString("recipient_seal"),
        )
    }
}

/**
 * A device's identity for one vault, public half. [removed]: its access was
 * revoked or its request denied. The record stays (rather than being deleted)
 * so the device can tell that apart from a wipe; it asks again only when the
 * person taps "Ask for access", which writes removed = false.
 */
data class Member(
    val id: String, val name: String, val kind: String, val recipient: String,
    val created: Long = 0, val test: Boolean = true, val removed: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("kind", kind).put("recipient", recipient)
        .put("created", created).put("test", test).put("removed", removed)

    companion object {
        fun from(id: String, o: JSONObject) = Member(
            id, o.optString("name"), o.optString("kind"), o.optString("recipient"), o.optLong("created"), o.optBoolean("test"),
            o.optBoolean("removed"),
        )
    }
}

/** The vault as this phone sees it: who has access and what this phone can do. */
data class Access(val vault: String, val wraps: List<Wrap>, val members: List<Member>, val me: String) {
    /** No vault anywhere yet: this phone may create one. */
    val noVault get() = vault.isEmpty()
    val mine get() = wraps.firstOrNull { it.vault == vault && it.member == me }
    /** This phone's member record in any state; null after a wipe or before setup. */
    val myRecord get() = members.firstOrNull { it.id == me }
    /** This phone is asking (not removed or denied). */
    val myRequest get() = myRecord?.takeIf { !it.removed }
    /** This phone was removed from the vault, or its request was denied. */
    val removed get() = myRecord?.removed == true
    /** Devices asking to open the vault: a member record, not removed, no wrap yet. */
    val pending get() = members.filter { m -> m.id != me && !m.removed && wraps.none { it.vault == vault && it.member == m.id } }

    companion object {
        /** A vault's access as device [me] sees it, from its wrap and member records. */
        fun load(r: Records, spec: VaultSpec, me: String): Access {
            val wraps = r.list(spec.wraps).map { (id, o) -> Wrap.from(id, o) }.filter { it.vault.isNotEmpty() }
            val members = r.list(spec.members).map { (id, o) -> Member.from(id, o) }.filter { it.recipient.isNotEmpty() }.sortedBy { it.created }
            return Access(currentVault(wraps), wraps, members, me)
        }

        /** The vault in use: most wraps, oldest on a tie (two phones that each made one while apart). */
        fun currentVault(wraps: List<Wrap>): String = wraps.groupBy { it.vault }
            .entries.sortedWith(compareByDescending<Map.Entry<String, List<Wrap>>> { it.value.size }
                .thenBy { e -> e.value.minOf { it.created } }.thenBy { it.key })
            .firstOrNull()?.key.orEmpty()
    }
}

/**
 * What an unlock prompt opens once it succeeds. It reads [access] then, not
 * when the prompt opened: an approval can land while the prompt is up, and
 * the same prompt must then open the vault. Null: this phone still has no
 * wrap (a phone waiting for access unlocks the plain way).
 */
class Opener(private val membership: Membership, private val session: KeySession, private val access: () -> Access?) {
    class Opened(val key: ByteArray, val others: Map<String, ByteArray>)

    /** [others]: also unwrap keys of other vaults this phone holds (callers zero them). */
    fun open(identity: ByteArray, others: Boolean): Opened? =
        access()?.let { open(identity, it, others) }

    /** Unwrap against an explicit [access] snapshot (e.g. loaded off the main thread after prompt success). */
    fun open(identity: ByteArray, access: Access, others: Boolean): Opened? {
        val key = membership.unlockIfAllowed(identity, access) ?: return null
        val extra = if (others) membership.unlockOthers(identity, access) else emptyMap()
        session.open(key)
        return Opened(key, extra)
    }
}

/**
 * Membership operations of one vault, mirroring core/vault/vault.go. The app
 * keeps its own records (entries, accounts) and passes their re-sealing in
 * to [revokeAndRotate].
 */
class Membership(
    val spec: VaultSpec, private val r: Records, val crypto: VaultCrypto,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun load(me: String): Access = Access.load(r, spec, me)

    /** Publish this device's identity (public half), asking to open the vault. */
    fun join(m: Member) = r.set(spec.members, m.id, m.copy(created = if (m.created == 0L) now() else m.created, test = spec.test, removed = false).toJson())

    /** Make a vault key and wrap it for [m]; refuses when a vault exists. */
    fun create(m: Member, access: Access): ByteArray {
        check(access.noVault) { "A vault already exists; ask an unlocked device to approve this one" }
        join(m)
        val key = crypto.newVaultKey()
        approve(key, m, by = m.id)
        return key
    }

    private fun wrapRecipientRecordId(memberId: String): String = "wrap-recipient:$memberId"

    private fun wrapFor(key: ByteArray, m: Member, by: String): Wrap {
        val seal = crypto.seal(key, wrapRecipientRecordId(m.id), m.recipient.toByteArray(Charsets.UTF_8))
        return Wrap(
            m.id, m.kind, crypto.vaultId(key), crypto.wrap(m.recipient, key), m.id, m.name,
            by, now(), spec.test, recipientSeal = seal,
        )
    }

    private fun verifiedApprovedRecipient(oldKey: ByteArray, w: Wrap): String? {
        if (w.recipientSeal.isEmpty()) return null
        val pt = runCatching { crypto.open(oldKey, wrapRecipientRecordId(w.member), w.recipientSeal) }.getOrNull()
            ?: return null
        return pt.toString(Charsets.UTF_8).takeIf { it.isNotEmpty() }
    }

    private fun verifiedRotateTarget(
        oldKey: ByteArray,
        me: String,
        w: Wrap,
        m: Member,
        pinnedRecipients: Map<String, String>,
    ): Member? {
        val localPin = pinnedRecipients[w.member]?.takeIf { it.isNotEmpty() }
        if (localPin != null) {
            if (m.recipient != localPin) {
                return if (w.member == me) m.copy(recipient = localPin) else null
            }
            if (w.recipientSeal.isNotEmpty()) {
                val approved = verifiedApprovedRecipient(oldKey, w)
                if (approved != localPin) {
                    return if (w.member == me) m else null
                }
            }
            return m
        }
        val approved = verifiedApprovedRecipient(oldKey, w) ?: return null
        return if (approved == m.recipient) m else null
    }

    /** Wrap the vault key for [m] (the "Allow <device>?" answer). */
    fun approve(key: ByteArray, m: Member, by: String) = r.set(spec.wraps, m.id, wrapFor(key, m, by).toJson())

    /** Refuse a request: the member record is marked removed (the device shows "No access" and can ask again). */
    fun deny(m: Member) = r.set(spec.members, m.id, JSONObject().put("removed", true))

    /** Unwrap the vault key with this phone's identity. */
    fun unlock(identity: ByteArray, access: Access): ByteArray {
        val w = access.mine ?: error("This phone hasn't been allowed to open the vault yet")
        val key = crypto.unwrap(identity, w.blob)
        check(crypto.vaultId(key) == access.vault) { "Wrap holds the wrong vault key" }
        return key
    }

    /** The vault key if [access] has a wrap for this phone; null while it's still waiting. */
    fun unlockIfAllowed(identity: ByteArray, access: Access): ByteArray? =
        if (access.mine == null) null else unlock(identity, access)

    /**
     * Keys of other vaults this phone also holds a wrap for (two phones each
     * made a vault while apart), by vault id, so the app can re-seal values
     * still sealed under them. Callers zero them after use.
     */
    fun unlockOthers(identity: ByteArray, access: Access): Map<String, ByteArray> =
        access.wraps.filter { it.member == access.me && it.vault != access.vault && it.kind != "yubikey" }
            .mapNotNull { w -> runCatching { crypto.unwrap(identity, w.blob) }.getOrNull()?.takeIf { crypto.vaultId(it) == w.vault }?.let { w.vault to it } }
            .toMap()

    /**
     * Remove a device and rotate, in one batch: a new vault key, the app's
     * values re-sealed by [reseal] (old key, new key → writes), wraps redone
     * for the remaining phones and desktops. YubiKey wraps can't be redone
     * here; they're removed and returned by name.
     */
    fun revokeAndRotate(
        oldKey: ByteArray, revoke: String, access: Access,
        reseal: (ByteArray, ByteArray) -> List<LayerClient.Write>,
    ): Pair<ByteArray, List<String>> = revokeAndRotate(oldKey, revoke, access, emptyMap(), reseal)

    fun revokeAndRotate(
        oldKey: ByteArray, revoke: String, access: Access,
        pinnedRecipients: Map<String, String>,
        reseal: (ByteArray, ByteArray) -> List<LayerClient.Write>,
    ): Pair<ByteArray, List<String>> {
        val key = crypto.newVaultKey()
        val old = crypto.vaultId(oldKey)
        val writes = mutableListOf<LayerClient.Write>()
        writes += LayerClient.Write(spec.wraps, revoke, null)
        writes += LayerClient.Write(spec.members, revoke, JSONObject().put("removed", true))
        writes += reseal(oldKey, key)
        val dropped = mutableListOf<String>()
        val members = access.members.filter { !it.removed }.associateBy { it.id }
        for (w in access.wraps) {
            val m = members[w.member]
            if (w.member == revoke) continue
            val target = if (w.vault == old && m != null && w.kind != "yubikey") {
                verifiedRotateTarget(oldKey, access.me, w, m, pinnedRecipients)
            } else {
                null
            }
            if (target != null) {
                writes += LayerClient.Write(spec.wraps, target.id, wrapFor(key, target, access.me).toJson())
            } else {
                writes += LayerClient.Write(spec.wraps, w.id, null)
                if (w.kind == "yubikey" && w.vault == old) dropped += w.name
            }
        }
        r.batch(writes)
        return key to dropped
    }

    /** Writes that delete every wrap and member record of this vault. */
    fun wipeWrites(access: Access): List<LayerClient.Write> =
        access.wraps.map { LayerClient.Write(spec.wraps, it.id, null) } +
            access.members.map { LayerClient.Write(spec.members, it.id, null) }

    companion object {
        private val rng = SecureRandom()
        fun newId(): String = ByteArray(8).also(rng::nextBytes).joinToString("") { "%02x".format(it) }
    }
}

/** A device asking to open the vault whose records live under [prefix]. */
data class Request(val prefix: String, val member: Member)

/**
 * Requests waiting on the owner across every vault on the layer, for the
 * layer app's "Waiting for you", which reads all collections but holds no
 * vault identity. Vaults are found by [VaultSpec]'s record layout, not by
 * app: a prefix P with both P+"wrap" and P+"member" collections. A request
 * is exactly what the vault app's own card counts ([Access.pending]): a
 * member record, not removed, with no wrap for the current vault; none while
 * no vault key exists yet (nobody could allow it).
 */
object Requests {
    fun prefixes(colls: Collection<String>): List<String> =
        colls.filter { it.endsWith(".member") }.map { it.removeSuffix("member") }.filter { it + "wrap" in colls }.sorted()

    fun pending(r: Records, colls: Collection<String>): List<Request> = prefixes(colls).flatMap { p ->
        val a = Access.load(r, VaultSpec(name = "", prefix = p, test = false), me = "")
        if (a.noVault) emptyList() else a.pending.map { Request(p, it) }
    }
}
