package dev.mandel.layer.pass

import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.vault.Identity
import dev.mandel.layer.vault.KeySession
import dev.mandel.layer.vault.Membership
import dev.mandel.layer.vault.VaultController
import dev.mandel.layer.vault.VaultState
import org.json.JSONObject

/**
 * Debug-only: the real Pass screens over made-up entries, for screenshots.
 * It never reads the layer, the vault or this phone's key.
 *
 *   adb shell am start -S -n dev.mandel.layer.pass/.PassPreviewActivity \
 *       --es state list|large|view|locked|edit|empty|waiting|asking|devices --ez dark true|false
 */
class PassPreviewActivity : FragmentActivity(), PassHost {
    override lateinit var access: VaultController
    class PreviewState : ViewModel() {
        val memory = PassMemory()
        var screen by mutableStateOf<MainActivity.Screen>(MainActivity.Screen.List)
        var snapshot by mutableStateOf<Vault.Snapshot?>(null)
        var unlocked by mutableStateOf(true)
    }

    private val model by viewModels<PreviewState>()
    override var snapshot: Vault.Snapshot? get() = model.snapshot; set(value) { model.snapshot = value }
    override val loadError: String? = null
    override var unlocked: Boolean get() = model.unlocked; set(value) { model.unlocked = value }
    override val memory get() = model.memory
    override val syncStatus: LayerClient.SyncStatus? = null
    override var screen: MainActivity.Screen get() = model.screen; set(value) { model.screen = value }
    override var message by mutableStateOf<String?>(null)
    override var undo by mutableStateOf<Entry?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val dark = intent.getBooleanExtra("dark", night)
        val bars = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        super.onCreate(savedInstanceState)
        val state = intent.getStringExtra("state") ?: "list"
        val vaultAccess = sampleAccess(state)
        access = VaultController(
            this, VaultState(unlocked = true), Membership(PassSpec, NoRecords, SampleCrypto),
            Identity(this, SampleCrypto, prefs = "pass-preview", file = "pass-preview.none", alias = "pass-preview"),
            object : KeySession(0L) {}, PassTexts,
            background = {}, post = { runOnUiThread(it) }, message = { message = it },
        )
        access.state.hasIdentity = true
        access.state.access = vaultAccess
        if (snapshot == null) {
            unlocked = state != "locked" && state != "waiting"
            val entries = when (state) {
                "empty" -> emptyList()
                "large" -> List(512) { i -> Entry("demo-$i", "examples/item-$i", "site$i.example.org") }
                else -> samples.keys.sortedBy { it.path.lowercase() }
            }
            snapshot = Vault.Snapshot(entries, vaultAccess)
            if (state == "view" || state == "edit") reveal(entries.first { it.id == SHOWN })
            screen = when (state) {
                "view", "locked" -> MainActivity.Screen.View(SHOWN)
                "edit" -> MainActivity.Screen.Edit(SHOWN)
                "devices" -> MainActivity.Screen.Devices
                else -> MainActivity.Screen.List
            }
        }
        access.state.unlocked = unlocked
        setContent { PassApp(this, dark) }
    }

    private val samples: Map<Entry, Body> = listOf(
        Triple("personal/bank", "bank.example.com", "sample-Password-1\nlogin: casey"),
        // RFC 6238's test secret.
        Triple("personal/mail", "mail.example.com", "sample-Password-2\nlogin: casey@example.com\nrecovery: sample note\notpauth://totp/Example:casey?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&issuer=Example"),
        Triple("personal/shop", "shop.example.org", "sample-Password-3\nlogin: casey"),
        Triple("social/chat", "chat.example.net", "sample-Password-4\nusername: casey"),
        Triple("social/photos", "photos.example.net", "sample-Password-5\nemail: casey@example.net"),
        Triple("travel/airline", "air.example.com", "sample-Password-6\nlogin: casey"),
        Triple("wifi/home", "", "sample-Password-7\nssid: EXAMPLE-NET"),
        Triple("work/vpn", "vpn.example.com", "sample-Password-8\nlogin: casey"),
        Triple("work/wiki", "wiki.example.com", "sample-Password-9\nlogin: casey"),
    ).associate { (path, url, text) -> Entry(path.substringAfterLast('/'), path, url, changed = 1_750_000_000_000L) to Body(text) }

    private fun sampleAccess(state: String): Access {
        val me = Member("me", "Sample Fold", "phone", "sample-me", 1)
        val laptop = Member("laptop", "Sample Laptop", "desktop", "sample-laptop", 2)
        val tablet = Member("tablet", "Sample Tablet", "tablet", "sample-tablet", 3)
        fun wrap(m: Member, by: Member) = Wrap(m.id, m.kind, "7c4d2f00c0de", "", m.id, m.name, by.id)
        val wraps = if (state == "waiting") listOf(wrap(laptop, laptop)) else listOf(wrap(me, me), wrap(laptop, me))
        val members = if (state == "asking" || state == "devices") listOf(me, laptop, tablet) else listOf(me, laptop)
        return Access("7c4d2f00c0de", wraps, members, me.id)
    }

    override fun lock() {
        unlocked = false
        memory.clear()
        if (screen is MainActivity.Screen.Edit) screen = MainActivity.Screen.List
    }
    override fun refresh() = Unit
    override fun revoke(w: Wrap) = Unit
    override fun reveal(e: Entry) {
        unlocked = true
        val body = samples.entries.firstOrNull { it.key.id == e.id }?.value ?: Body("sample")
        memory.publish(memory.generation, true, e.id, body)
    }
    override fun save(existing: Entry?, path: String, url: String, text: String) {
        val e = Entry(existing?.id ?: "new-${System.currentTimeMillis()}", path, url, changed = System.currentTimeMillis())
        edit { l -> (l.filter { it.id != e.id } + e) }
        memory.publish(memory.generation, true, e.id, Body(text))
        memory.draft = null
        screen = MainActivity.Screen.View(e.id)
    }
    override fun delete(e: Entry) { edit { l -> l.filter { it.id != e.id } }; undo = e; screen = MainActivity.Screen.List }
    override fun restore(e: Entry) = edit { it + e }
    override fun addSamples() = Unit
    override fun wipe() = Unit
    override fun openTrash() = Unit
    override fun copy(label: String, value: String) { message = "Copied $label" }

    private fun edit(f: (List<Entry>) -> List<Entry>) {
        snapshot = snapshot?.let { s -> s.copy(entries = f(s.entries).sortedBy { it.path.lowercase() }) }
    }

    private object NoRecords : Records {
        override fun list(coll: String): Map<String, JSONObject> = emptyMap()
        override fun set(coll: String, id: String, fields: JSONObject) = Unit
        override fun delete(coll: String, id: String) = Unit
        override fun batch(writes: List<LayerClient.Write>) = Unit
    }

    /** Only key codes, derived from the sample names; nothing can be opened. */
    private object SampleCrypto : PassCrypto {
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

    private companion object {
        const val SHOWN = "mail"
    }
}
