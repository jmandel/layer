package dev.mandel.layer.totp

import android.content.Context
import dev.mandel.layer.client.LayerClient
import org.json.JSONObject
import java.time.ZoneId
import java.util.UUID

/** Accounts and usage, read from and written to the layer. */
class Vault(ctx: Context) {
    private val layer = LayerClient(ctx)
    private val prefs = ctx.getSharedPreferences("codes", Context.MODE_PRIVATE)

    /** Tags this phone's usage records, so each device only writes its own. */
    private val deviceTag: String = prefs.getString("tag", null)
        ?: UUID.randomUUID().toString().take(8).also { prefs.edit().putString("tag", it).apply() }

    /** [logos]: issuer key (see [normalizeIssuer]) → base64 image, fetched on woodear into `totp.logo`. */
    data class Snapshot(
        val accounts: List<Account>,
        val usage: Map<String, List<Usage>>,
        val mine: Map<String, Usage>,
        val logos: Map<String, String> = emptyMap(),
    )

    fun load(): Snapshot {
        val accts = layer.list(ACCOUNTS)
        val accounts = accts.keys().asSequence().mapNotNull { id ->
            runCatching { Account.fromJson(id, accts.getJSONObject(id)) }.getOrNull()?.takeIf { Otp.valid(it.secret) }
        }.map { a ->
            // Accounts stored before Names.tidy existed get cleaned once; the rename syncs like any edit.
            Names.tidy(a).also { t -> if (t !== a) runCatching { rename(a, t.issuer, t.label) } }
        }.sortedWith(byName).toList()
        val logoJson = layer.list(LOGOS)
        val logos = logoJson.keys().asSequence().mapNotNull { k ->
            logoJson.optJSONObject(k)?.optString("image")?.takeIf { it.isNotBlank() }?.let { k to it }
        }.toMap()
        val use = layer.list(USAGE)
        val usage = mutableMapOf<String, MutableList<Usage>>()
        val mine = mutableMapOf<String, Usage>()
        for (key in use.keys()) {
            val acct = key.substringBeforeLast('~')
            val u = runCatching { Usage.fromJson(use.getJSONObject(key)) }.getOrNull() ?: continue
            usage.getOrPut(acct) { mutableListOf() } += u
            if (key.substringAfterLast('~') == deviceTag) mine[acct] = u
        }
        return Snapshot(accounts, usage, mine, logos)
    }

    /** Tell the layer app's Trash how to name Codes' accounts. */
    fun describe() = layer.describe(ACCOUNTS, "Codes", listOf("issuer", "label"), listOf("label"))

    /** Deleted accounts that can be restored, newest first, with when they were deleted. */
    fun deleted(): List<Pair<Account, Long>> = layer.deleted(ACCOUNTS).mapNotNull { r ->
        runCatching { Account.fromJson(r.id, r.fields) }.getOrNull()?.takeIf { Otp.valid(it.secret) }?.let { it to r.deletedAt }
    }

    /** Undo a delete: write the account's fields again. */
    fun restore(a: Account) = add(a)

    fun add(a: Account) = layer.set(ACCOUNTS, a.id, a.toJson())

    fun rename(a: Account, issuer: String, label: String) =
        layer.set(ACCOUNTS, a.id, JSONObject().put("issuer", issuer.trim()).put("label", label.trim()))

    fun delete(a: Account) = layer.delete(ACCOUNTS, a.id)

    fun recordUse(id: String, current: Usage?, now: Long): Usage =
        Suggest.record(current, now, ZoneId.systemDefault()).also { layer.set(USAGE, "$id~$deviceTag", it.toJson()) }

    companion object {
        const val ACCOUNTS = "totp.account"
        const val USAGE = "totp.usage"
        const val LOGOS = "totp.logo"
    }
}
