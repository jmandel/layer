package dev.mandel.layer

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.core.mobile.Mobile
import dev.mandel.layer.core.mobile.Node
import dev.mandel.layer.vault.Access
import dev.mandel.layer.vault.Member
import dev.mandel.layer.vault.Records
import dev.mandel.layer.vault.Request
import dev.mandel.layer.vault.Requests
import dev.mandel.layer.vault.VaultController
import dev.mandel.layer.vault.VaultSpec
import dev.mandel.layer.vault.Wrap
import org.json.JSONArray
import org.json.JSONObject

/**
 * What's waiting on the owner, for the main screen's "Waiting for you":
 * devices asking to open a vault (any app's: found by the vault record
 * layout, see [Requests]), apps asking for access, and a sync with woodear
 * that has been failing for a day. The layer app is admin, so it reads every
 * collection; it holds no vault identity, so a request is answered in the
 * vault's own app ([allowIntent]).
 */
object Waiting {
    sealed interface Item
    /**
     * [owner]: the package that owns the vault's records (null if no installed app declares them).
     * [isThisPhone]: true when this pending request belongs to this phone itself (so it must be
     * approved from another device that already has access, never via a misleading "Review" CTA here).
     */
    data class Device(
        val request: Request,
        val owner: String?,
        val app: String,
        val code: String,
        val isThisPhone: Boolean = false,
    ) : Item
    data class AppAccess(val principal: String, val app: String, val prefix: String, val write: Boolean) : Item
    data class SyncFailing(val lastOkAt: Long, val error: String) : Item

    const val SYNC_STALE_MS = 24 * 3600_000L

    /** The principal whose declared namespace covers [coll]'s records ([namespaces]: principal → prefixes). */
    fun ownerOf(namespaces: Map<String, List<String>>, coll: String): String? =
        namespaces.entries.firstOrNull { (_, ps) -> ps.any { "$coll/".startsWith(it) } }?.key

    /**
     * True when [member] is this phone's own pending request for the vault described by [wraps] / [currentVault].
     * Matches either the locally recorded vault member ID (exact) or, retroactively for requests created before
     * local member tracking existed, a `phone` member whose name matches this device while this device holds no
     * wrap in [currentVault].
     */
    fun isSelfRequest(
        member: Member,
        wraps: List<Wrap>,
        currentVault: String,
        localMemberId: String?,
        localNames: Set<String>,
    ): Boolean {
        if (!localMemberId.isNullOrBlank() && member.id == localMemberId) return true
        val normNames = localNames.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        if (normNames.isEmpty()) return false
        if (member.kind != "phone") return false
        val memberNorm = member.name.trim().lowercase()
        if (memberNorm !in normNames) return false
        val localAlreadyWrapped = wraps.any { w ->
            w.vault == currentVault &&
                ((!localMemberId.isNullOrBlank() && w.member == localMemberId) || w.name.trim().lowercase() in normNames)
        }
        return !localAlreadyWrapped
    }

    /** Read-only [Records] over the open node (the layer app reads directly, as admin). */
    private class NodeRecords(private val n: Node) : Records {
        override fun list(coll: String): Map<String, JSONObject> {
            val ids = JSONArray(n.iDs(coll))
            return (0 until ids.length()).map { ids.getString(it) }
                .mapNotNull { id -> n.get(coll, id).takeIf { it.isNotEmpty() }?.let { id to JSONObject(it) } }.toMap()
        }
        override fun set(coll: String, id: String, fields: JSONObject) = error("read only")
        override fun delete(coll: String, id: String) = error("read only")
        override fun batch(writes: List<LayerClient.Write>) = error("read only")
    }

    /** Off the main thread. */
    fun load(ctx: Context, now: Long = System.currentTimeMillis()): List<Item> {
        val out = mutableListOf<Item>()
        val pm = ctx.packageManager
        fun label(pkg: String) = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)

        val st = Layer.syncStatus()
        val err = st.optString("error").takeIf { !st.isNull("error") && it.isNotEmpty() }
        // Only once it has worked: before that, the main screen is still walking through setup.
        if (err != null && st.optLong("lastOkAt") > 0 && now - st.optLong("lastOkAt") > SYNC_STALE_MS) out += SyncFailing(st.optLong("lastOkAt"), err)

        // Namespaces of apps that haven't called the provider since they were installed or updated.
        runCatching {
            // Only apps that may call the provider at all; reading every app on the phone takes seconds.
            pm.getPackagesHoldingPermissions(arrayOf("dev.mandel.layer.ACCESS"), PackageManager.GET_META_DATA)
                .filter { it.applicationInfo?.metaData?.containsKey(Layer.NAMESPACES_META) == true }
                .forEach { Layer.declareFrom(it.packageName) }
        }
        val policy = JSONObject(Layer.access.snapshot())
        val ns = policy.optJSONObject("namespaces")?.let { o ->
            o.keys().asSequence().associateWith { k -> o.getJSONArray(k).let { a -> (0 until a.length()).map(a::getString) } }
        }.orEmpty()

        val n = Layer.node()
        val localNames = buildSet {
            runCatching { Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME) }
                .getOrNull()?.takeIf { it.isNotBlank() }?.let(::add)
            Build.MODEL?.takeIf { it.isNotBlank() }?.let(::add)
            runCatching { JSONObject(n.status()).optString("name") }
                .getOrNull()?.takeIf { it.isNotBlank() }?.let(::add)
        }
        val records = NodeRecords(n)
        val colls = JSONArray(n.collections()).let { a -> (0 until a.length()).map(a::getString) }
        for (prefix in Requests.prefixes(colls)) {
            val access = Access.load(records, VaultSpec(name = "", prefix = prefix, test = false), me = "")
            if (access.noVault) continue
            val localMemberId = Layer.localVaultMember(prefix)
            val owner = ownerOf(ns, prefix + "member")
            val appName = owner?.let(::label) ?: prefix.removeSuffix(".")
            for (member in access.pending) {
                val isSelf = isSelfRequest(member, access.wraps, access.vault, localMemberId, localNames)
                out += Device(
                    request = Request(prefix, member),
                    owner = owner,
                    app = appName,
                    code = Mobile.vaultFingerprint(member.recipient),
                    isThisPhone = isSelf,
                )
            }
        }

        val reqs = policy.optJSONArray("requests") ?: JSONArray()
        for (i in 0 until reqs.length()) {
            val q = reqs.getJSONObject(i)
            val who = q.getString("principal")
            out += AppAccess(who, if (who.startsWith("helper:")) "Helper " + who.removePrefix("helper:") else label(who), q.getString("prefix"), q.optBoolean("write"))
        }
        return out
    }

    /** Opens the vault's app straight to [d]'s Allow dialog (it unlocks first, as usual). */
    fun allowIntent(ctx: Context, d: Device): Intent? {
        val pkg = d.owner ?: return null
        // No NEW_TASK (getLaunchIntentForPackage sets it): an existing task would just come forward
        // without this intent; a fresh activity on top of ours gets it, and Back returns here.
        return ctx.packageManager.getLaunchIntentForPackage(pkg)?.setFlags(0)?.putExtra(VaultController.EXTRA_ALLOW, d.request.member.id)
    }
}
