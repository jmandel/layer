package dev.mandel.layer.totp

import android.content.Context
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.vault.Access
import dev.mandel.layer.vault.Membership
import org.json.JSONObject
import java.time.ZoneId
import java.util.UUID

/**
 * Accounts and usage, read from and written to the layer. Secrets are sealed
 * with the Codes vault key ([CodesSpec], separate from Pass's); names and
 * logos aren't, so the logo helper, Trash, `layer codes ls` and the
 * waiting-for-access screen work without it.
 */
class Vault(ctx: Context) {
    private val layer = LayerClient(ctx)
    private val prefs = ctx.getSharedPreferences("codes", Context.MODE_PRIVATE)
    val store = LayerAccountStore(layer)
    val members = Membership(CodesSpec, store, GoCrypto)
    val sealer = Sealer(store, GoCrypto)

    /** Tags this phone's usage records, so each device only writes its own. */
    private val deviceTag: String = prefs.getString("tag", null)
        ?: UUID.randomUUID().toString().take(8).also { prefs.edit().putString("tag", it).apply() }

    /**
     * [logos]: issuer key (see [normalizeIssuer]) → base64 image, fetched on woodear into `totp.logo`.
     * [unsealed]: accounts whose secret is still in plaintext in the layer (before the vault, or
     * written by an older Codes).
     */
    data class Snapshot(
        val accounts: List<Account>,
        val usage: Map<String, List<Usage>>,
        val mine: Map<String, Usage>,
        val logos: Map<String, String> = emptyMap(),
        val access: Access? = null,
        val unsealed: Int = 0,
    )

    /** In-memory cache of issuer → base64 image so refreshes don't re-transfer base64 logos over Binder. */
    @Volatile private var cachedLogos: Map<String, String> = emptyMap()

    /**
     * Load membership, accounts, and usage with secrets opened when [key] (the Codes vault key) is given.
     * Reuses [cachedLogos] by default so base64 logos never stall startup or unlock; call [loadLogos]
     * asynchronously to populate/refresh the logo cache.
     */
    fun load(me: String, key: ByteArray?, includeLogos: Boolean = false): Snapshot {
        val access = members.load(me)
        val vid = key?.let { GoCrypto.vaultId(it) }
        val accts = layer.list(ACCOUNTS)
        var unsealed = 0
        val accounts = accts.keys().asSequence().mapNotNull { id ->
            runCatching { Account.fromJson(id, accts.getJSONObject(id)) }.getOrNull()
                ?.takeIf { Otp.valid(it.secret) || it.sealed.isNotEmpty() }
        }.map { a ->
            if (Otp.valid(a.secret)) unsealed++
            // Accounts stored before Names.tidy existed get cleaned once; the rename syncs like any edit.
            val t = Names.tidy(a).also { t -> if (t !== a) runCatching { rename(a, t.issuer, t.label) } }
            open(t, key, vid)
        }.sortedWith(byName).toList()
        val use = layer.list(USAGE)
        val usage = mutableMapOf<String, MutableList<Usage>>()
        val mine = mutableMapOf<String, Usage>()
        for (k in use.keys()) {
            val acct = k.substringBeforeLast('~')
            val u = runCatching { Usage.fromJson(use.getJSONObject(k)) }.getOrNull() ?: continue
            usage.getOrPut(acct) { mutableListOf() } += u
            if (k.substringAfterLast('~') == deviceTag) mine[acct] = u
        }
        val logos = if (includeLogos) loadLogos() else cachedLogos
        return Snapshot(accounts, usage, mine, logos, access, unsealed)
    }

    /** Fetch issuer logos from the layer and update the in-memory cache. */
    fun loadLogos(): Map<String, String> {
        val logoJson = layer.list(LOGOS)
        val logos = logoJson.keys().asSequence().mapNotNull { k ->
            logoJson.optJSONObject(k)?.optString("image")?.takeIf { it.isNotBlank() }?.let { k to it }
        }.toMap()
        cachedLogos = logos
        return logos
    }

    /** [a] with its secret opened (a plaintext one is kept as it is); "" if it can't be. */
    private fun open(a: Account, key: ByteArray?, vid: String?): Account = when {
        Otp.valid(a.secret) -> a
        key != null && a.sealed.isNotEmpty() && GoCrypto.sealedVault(a.sealed) == vid ->
            a.copy(secret = runCatching { String(GoCrypto.open(key, a.id, a.sealed)) }.getOrDefault(""))
        else -> a.copy(secret = "")
    }

    /** Tell the layer app's Trash how to name Codes' records. */
    fun describe() {
        layer.describe(ACCOUNTS, "Codes", listOf("issuer", "label"), listOf("label"))
        layer.describe(CodesSpec.wraps, "Codes", listOf("name"), listOf("kind"))
        layer.describe(CodesSpec.members, "Codes", listOf("name"), listOf("kind"))
    }

    /** Deleted accounts that can be restored, newest first, with when they were deleted. */
    fun deleted(): List<Pair<Account, Long>> = layer.deleted(ACCOUNTS).mapNotNull { r ->
        runCatching { Account.fromJson(r.id, r.fields) }.getOrNull()
            ?.takeIf { Otp.valid(it.secret) || it.sealed.isNotEmpty() }?.let { it to r.deletedAt }
    }

    /**
     * Write [a] with its secret sealed with [key] (never in plaintext): new
     * accounts from every import path, and Undo after a delete.
     */
    fun add(a: Account, key: ByteArray) {
        require(Otp.valid(a.secret)) { "That key isn't valid" }
        val sealed = GoCrypto.seal(key, a.id, a.secret.toByteArray())
        check(String(GoCrypto.open(key, a.id, sealed)) == a.secret) { "Sealing ${a.title} failed" }
        layer.set(ACCOUNTS, a.id, a.plainJson().put("sealed", sealed).put("secret", ""))
    }

    fun addAll(accounts: List<Account>, key: ByteArray) = layer.batch(accounts.map { a ->
        require(Otp.valid(a.secret)) { "${a.title}: that key isn't valid" }
        val sealed = GoCrypto.seal(key, a.id, a.secret.toByteArray())
        check(String(GoCrypto.open(key, a.id, sealed)) == a.secret) { "Sealing ${a.title} failed" }
        LayerClient.Write(ACCOUNTS, a.id, a.plainJson().put("sealed", sealed).put("secret", ""))
    })

    fun rename(a: Account, issuer: String, label: String) =
        layer.set(ACCOUNTS, a.id, JSONObject().put("issuer", issuer.trim()).put("label", label.trim()))

    fun delete(a: Account) = layer.delete(ACCOUNTS, a.id)

    fun recordUse(id: String, current: Usage?, now: Long): Usage =
        Suggest.record(current, now, ZoneId.systemDefault()).also { layer.set(USAGE, "$id~$deviceTag", it.toJson()) }

    /**
     * After plaintext was cleared: sync, then write a checkpoint so the
     * segments that held it leave this phone now and woodear and the other
     * phone once they adopt it. Returns what happened, for the message.
     */
    fun compact(): String {
        runCatching { layer.syncNow() }
        return runCatching { layer.compact() }.fold(
            { n -> "checkpoint written ($n segments folded)" },
            { e -> "no checkpoint (${e.message}); run `layer compact` on woodear" },
        )
    }

    /** Before creating the vault: make sure we've seen the other phone's vault if it made one. */
    fun syncBeforeCreate() {
        try {
            layer.syncNow(8000)
        } catch (e: Exception) {
            error("Couldn't sync with woodear (${e.message}). Connect first, so two phones don't each make a vault.")
        }
    }

    companion object {
        const val ACCOUNTS = "totp.account"
        const val USAGE = "totp.usage"
        const val LOGOS = "totp.logo"
    }
}
