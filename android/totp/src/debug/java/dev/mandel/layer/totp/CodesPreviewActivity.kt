package dev.mandel.layer.totp

import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.vault.Access
import dev.mandel.layer.vault.Identity
import dev.mandel.layer.vault.KeySession
import dev.mandel.layer.vault.Member
import dev.mandel.layer.vault.Membership
import dev.mandel.layer.vault.Records
import dev.mandel.layer.vault.VaultController
import dev.mandel.layer.vault.VaultCrypto
import dev.mandel.layer.vault.VaultState
import dev.mandel.layer.vault.Wrap
import org.json.JSONObject
import java.time.ZoneId

/**
 * Debug-only: the real Codes screens over made-up accounts, for screenshots.
 * It never reads the layer, the vault or this phone's key.
 *
 *   adb shell am start -S -n dev.mandel.layer.totp/.CodesPreviewActivity \
 *       --es state list|locked|empty|waiting|asking|devices --ez dark true|false
 */
class CodesPreviewActivity : FragmentActivity(), CodesHost {
    override lateinit var access: VaultController
    override var locked by mutableStateOf(false)
    override var declined by mutableStateOf(false)
    override var unlockError by mutableStateOf<String?>(null)
    override var snapshot by mutableStateOf<Vault.Snapshot?>(null)
    override val loadError: String? = null
    override val syncStatus: LayerClient.SyncStatus? = null
    override var deleted by mutableStateOf<List<Pair<Account, Long>>>(emptyList())
    override var undo by mutableStateOf<Account?>(null)
    override var pendingAdd by mutableStateOf<MainActivity.PendingAdd?>(null)
    override var askPassword by mutableStateOf<String?>(null)
    override var message by mutableStateOf<String?>(null)
    override var screen by mutableStateOf(MainActivity.Screen.List)

    override fun onCreate(savedInstanceState: Bundle?) {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val dark = intent.getBooleanExtra("dark", night)
        val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        super.onCreate(savedInstanceState)
        val state = intent.getStringExtra("state") ?: "list"
        val now = System.currentTimeMillis()
        val vaultAccess = sampleAccess(state)
        access = VaultController(
            this, VaultState(unlocked = true), Membership(CodesSpec, NoRecords, SampleCrypto),
            Identity(this, SampleCrypto, prefs = "codes-preview", file = "codes-preview.none", alias = "codes-preview"),
            object : KeySession(0L) {}, CodesTexts,
            background = {}, post = { runOnUiThread(it) }, message = { message = it },
        )
        access.state.hasIdentity = true
        access.state.access = vaultAccess
        val accounts = when (state) {
            "empty" -> emptyList()
            "waiting" -> sampleAccounts().map { it.copy(secret = "") }
            else -> sampleAccounts()
        }
        val used = accounts.filter { it.id in setOf("github", "google", "cloudflare") }
            .associate { it.id to Suggest.record(null, now, ZoneId.systemDefault()) }
        snapshot = Vault.Snapshot(accounts, used.mapValues { listOf(it.value) }, used, access = vaultAccess)
        if (accounts.isNotEmpty()) deleted = listOf(sample("old", "Example Forum", "casey", 9) to now - 86_400_000L)
        locked = state == "locked" || state == "unlocking"
        declined = state == "locked"
        if (state == "devices") screen = MainActivity.Screen.Devices
        setContent { CodesApp(this, dark) }
    }

    private fun sample(id: String, issuer: String, label: String, n: Int, digits: Int = 6, period: Int = 30) =
        Account(id, issuer, label, Otp.base32Encode("codes-preview-sample-$n".toByteArray()), digits = digits, period = period)

    private fun sampleAccounts() = listOf(
        sample("github", "GitHub", "casey-example", 1),
        sample("google", "Google", "casey@example.com", 2),
        sample("google-work", "Google", "Example Team · casey@example.org", 3),
        sample("fastmail", "Fastmail", "casey@example.net", 4),
        sample("tailscale", "Tailscale", "casey@example.com", 5),
        sample("cloudflare", "Cloudflare", "ops@example.com", 6),
        sample("discord", "Discord", "casey", 7),
        sample("bank", "Example Bank", "Customer 0000", 8, digits = 8, period = 60),
        sample("slack", "Slack", "Example Workspace · casey", 10),
        sample("npm", "npm", "casey-example", 11),
    ).sortedWith(byName)

    private fun sampleAccess(state: String): Access {
        val me = Member("me", "Sample Fold", "phone", "sample-me", 1, test = true)
        val laptop = Member("laptop", "Sample Laptop", "desktop", "sample-laptop", 2, test = true)
        val tablet = Member("tablet", "Sample Tablet", "tablet", "sample-tablet", 3, test = true)
        fun wrap(m: Member, by: Member) = Wrap(m.id, m.kind, "5a3b1e00c0de", "", m.id, m.name, by.id)
        val wraps = if (state == "waiting") listOf(wrap(laptop, laptop)) else listOf(wrap(me, me), wrap(laptop, me))
        val members = if (state == "asking" || state == "devices") listOf(me, laptop, tablet) else listOf(me, laptop)
        return Access("5a3b1e00c0de", wraps, members, me.id)
    }

    override fun unlock() { locked = false }
    override fun refresh() = Unit
    override fun createVault() = Unit
    override fun revoke(w: Wrap) = Unit
    override fun copy(a: Account, now: Long) { message = "Copied ${a.title}" }
    override fun rename(a: Account, issuer: String, label: String) = edit { l -> l.map { if (it.id == a.id) it.copy(issuer = issuer, label = label) else it } }
    override fun delete(a: Account) { edit { l -> l.filter { it.id != a.id } }; undo = a }
    override fun restore(a: Account) = edit { it + a }
    override fun openTrash() = Unit
    override fun confirmAdd() { pendingAdd = null }
    override fun addManual(issuer: String, label: String, secret: String) = Unit
    override fun importAegis(json: String, password: CharArray?) = Unit
    override fun startScan() = Unit
    override fun startImage() = Unit
    override fun startAegis() = Unit
    override fun pasteLink() = Unit

    private fun edit(f: (List<Account>) -> List<Account>) {
        snapshot = snapshot?.let { it.copy(accounts = f(it.accounts).sortedWith(byName)) }
    }

    private object NoRecords : Records {
        override fun list(coll: String): Map<String, JSONObject> = emptyMap()
        override fun set(coll: String, id: String, fields: JSONObject) = Unit
        override fun delete(coll: String, id: String) = Unit
        override fun batch(writes: List<LayerClient.Write>) = Unit
    }

    /** Only key codes, derived from the sample names; nothing can be opened. */
    private object SampleCrypto : VaultCrypto {
        private fun no(): Nothing = error("The preview has no vault")
        override fun fingerprint(recipient: String) = "%012X".format(recipient.hashCode() * 2654435761L and 0xffffffffffffL).chunked(4).joinToString("-")
        override fun newIdentity(): ByteArray = no()
        override fun recipientOf(identity: ByteArray): String = no()
        override fun newVaultKey(): ByteArray = no()
        override fun vaultId(key: ByteArray): String = no()
        override fun sealedVault(sealed: String): String = no()
        override fun wrap(recipient: String, key: ByteArray): String = no()
        override fun unwrap(identity: ByteArray, blob: String): ByteArray = no()
        override fun seal(key: ByteArray, id: String, text: ByteArray): String = no()
        override fun open(key: ByteArray, id: String, sealed: String): ByteArray = no()
    }
}
