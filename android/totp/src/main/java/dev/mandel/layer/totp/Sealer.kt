package dev.mandel.layer.totp

import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.vault.LayerRecords
import dev.mandel.layer.vault.Records
import dev.mandel.layer.vault.VaultCrypto
import org.json.JSONObject

/** Records plus the layer's Trash (deleted records with their last fields). */
interface AccountStore : Records {
    fun deleted(coll: String): Map<String, JSONObject>
}

class LayerAccountStore(client: LayerClient) : LayerRecords(client), AccountStore {
    override fun deleted(coll: String): Map<String, JSONObject> = c.deleted(coll).associate { it.id to it.fields }
}

/**
 * Seals account secrets with the Codes vault key, live accounts and those in
 * Trash alike: the migration from plaintext secrets (the first phone to
 * create the vault runs it over every account), and afterwards a sweep on
 * each unlock for any secret still in plaintext (written by an older Codes)
 * or sealed under another vault this phone also holds a key for.
 *
 * Never loses a secret:
 *  1. seal each one in memory and open it again; mismatches are left alone;
 *  2. one batch writes the sealed values (a trashed account is re-deleted in
 *     the same batch, so it stays in Trash);
 *  3. read everything back from the layer and open each sealed value; if any
 *     doesn't match its plaintext, stop: no plaintext is removed;
 *  4. a second batch clears the plaintext `secret` fields (to "");
 *  5. read back once more and report anything still in plaintext.
 */
class Sealer(private val store: AccountStore, private val crypto: VaultCrypto) {
    data class Report(val sealed: Int, val cleared: Int, val failed: List<String>) {
        val ok get() = failed.isEmpty()
    }

    private class Rec(val id: String, val o: JSONObject, val trashed: Boolean) {
        val plain get() = o.optString("secret")
        val sealed get() = o.optString("sealed")
        val name get() = listOf(o.optString("issuer"), o.optString("label")).filter { it.isNotBlank() }.joinToString(" / ").ifEmpty { id }
    }

    private fun scan(): Map<String, Rec> {
        val out = mutableMapOf<String, Rec>()
        for ((id, o) in store.deleted(Vault.ACCOUNTS)) out[id] = Rec(id, o, true)
        for ((id, o) in store.list(Vault.ACCOUNTS)) out[id] = Rec(id, o, false) // live wins
        return out
    }

    /** Is there anything for [run] to do with [key] (and keys of vaults in [others])? */
    fun needed(key: ByteArray, others: Set<String> = emptySet()): Boolean {
        val vid = crypto.vaultId(key)
        return scan().values.any { r ->
            Otp.valid(r.plain) || (r.sealed.isNotEmpty() && crypto.sealedVault(r.sealed).let { it != vid && it in others })
        }
    }

    fun run(key: ByteArray, others: Map<String, ByteArray> = emptyMap()): Report {
        val vid = crypto.vaultId(key)
        class Target(val r: Rec, val secret: String, val sealed: String)
        val failed = mutableListOf<String>()
        val targets = mutableListOf<Target>()
        for (r in scan().values) {
            val secret = when {
                Otp.valid(r.plain) -> r.plain
                r.sealed.isNotEmpty() && crypto.sealedVault(r.sealed) != vid ->
                    others[crypto.sealedVault(r.sealed)]?.let { k -> runCatching { String(crypto.open(k, r.id, r.sealed)) }.getOrNull() } ?: continue
                else -> continue
            }
            val s = runCatching { crypto.seal(key, r.id, secret.toByteArray()) }.getOrNull()
            if (s == null || runCatching { String(crypto.open(key, r.id, s)) }.getOrNull() != secret) {
                failed += r.name
                continue
            }
            targets += Target(r, secret, s)
        }
        if (targets.isEmpty()) return Report(0, 0, failed)

        store.batch(targets.flatMap { t ->
            listOf(LayerClient.Write(Vault.ACCOUNTS, t.r.id, JSONObject().put("sealed", t.sealed))) +
                if (t.r.trashed) listOf(LayerClient.Write(Vault.ACCOUNTS, t.r.id, null)) else emptyList()
        })

        val back = scan()
        val verified = targets.filter { t ->
            val got = back[t.r.id]?.sealed ?: return@filter false
            runCatching { String(crypto.open(key, t.r.id, got)) }.getOrNull() == t.secret
        }
        failed += targets.filter { it !in verified }.map { it.r.name }
        if (failed.isNotEmpty()) return Report(verified.size, 0, failed)

        val clear = verified.filter { Otp.valid(it.r.plain) }
        store.batch(clear.flatMap { t ->
            val trashed = back[t.r.id]?.trashed ?: t.r.trashed
            listOf(LayerClient.Write(Vault.ACCOUNTS, t.r.id, JSONObject().put("secret", ""))) +
                if (trashed) listOf(LayerClient.Write(Vault.ACCOUNTS, t.r.id, null)) else emptyList()
        })
        val after = scan()
        val left = clear.filter { Otp.valid(after[it.r.id]?.plain.orEmpty()) }.map { it.r.name }
        return Report(verified.size, clear.size - left.size, left)
    }

    /**
     * Writes that re-seal every secret sealed with [oldKey] under [newKey]
     * (live and in Trash), for a rotation. Refuses while any secret is sealed
     * under a third vault key: rotation drops that vault's wraps.
     */
    fun resealWrites(oldKey: ByteArray, newKey: ByteArray): List<LayerClient.Write> {
        val old = crypto.vaultId(oldKey)
        val out = mutableListOf<LayerClient.Write>()
        for (r in scan().values) {
            if (r.sealed.isEmpty()) continue
            val v = crypto.sealedVault(r.sealed)
            check(v == old) { "${r.name} is sealed with another vault key; open Codes on the phone that made it, then try again" }
            val pt = crypto.open(oldKey, r.id, r.sealed)
            out += LayerClient.Write(Vault.ACCOUNTS, r.id, JSONObject().put("sealed", crypto.seal(newKey, r.id, pt)))
            pt.fill(0)
            if (r.trashed) out += LayerClient.Write(Vault.ACCOUNTS, r.id, null)
        }
        return out
    }
}
