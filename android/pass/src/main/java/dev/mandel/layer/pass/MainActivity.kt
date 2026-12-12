package dev.mandel.layer.pass

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.LayerSession
import java.util.concurrent.Executors

/**
 * Pass: a password manager on the layer (prototype, TEST VAULT only). The
 * list and search need no unlock (paths and urls are readable); anything that
 * shows a password unlocks the vault key with a biometric prompt, then keeps
 * it for two minutes.
 */
class MainActivity : FragmentActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    lateinit var identity: Identity
    private lateinit var prompt: Prompt
    private lateinit var session: LayerSession
    val client by lazy { LayerClient(this) }
    val vault by lazy { Vault(LayerRecords(client), GoCrypto) }

    sealed interface Screen {
        data object List : Screen
        data class View(val id: String) : Screen
        data class Edit(val id: String?) : Screen
        data object Devices : Screen
    }

    /**
     * UI state, read by Compose. It lives in a ViewModel so a font-size
     * change, fold/unfold or rotation (which recreate the activity) keeps the
     * open entry, dialogs and decrypted bodies; the unlock window itself is
     * process-scoped ([Session]), like Codes'.
     */
    class State : ViewModel() {
        var snapshot by mutableStateOf<Vault.Snapshot?>(null)
        var loadError by mutableStateOf<String?>(null)
        var screen by mutableStateOf<Screen>(Screen.List)
        var unlocked by mutableStateOf(Session.unlocked)
        var hasIdentity by mutableStateOf(false)
        var message by mutableStateOf<String?>(null)
        var undo by mutableStateOf<Entry?>(null)
        var revealed by mutableStateOf<Map<String, Body>>(emptyMap()) // decrypted bodies, cleared on lock
        var asking by mutableStateOf<Member?>(null) // the device whose "Allow?" dialog is up
        var syncStatus by mutableStateOf<LayerClient.SyncStatus?>(null)
        val later = mutableSetOf<String>() // requests the user put off this session
        var askedAgain = false
    }

    private val st: State by viewModels()
    var snapshot: Vault.Snapshot? get() = st.snapshot; set(v) { st.snapshot = v }
    var loadError: String? get() = st.loadError; set(v) { st.loadError = v }
    var screen: Screen get() = st.screen; set(v) { st.screen = v }
    var unlocked: Boolean get() = st.unlocked; set(v) { st.unlocked = v }
    var hasIdentity: Boolean get() = st.hasIdentity; set(v) { st.hasIdentity = v }
    var message: String? get() = st.message; set(v) { st.message = v }
    var undo: Entry? get() = st.undo; set(v) { st.undo = v }
    var revealed: Map<String, Body> get() = st.revealed; set(v) { st.revealed = v }
    var asking: Member? get() = st.asking; set(v) { st.asking = v }
    var syncStatus: LayerClient.SyncStatus? get() = st.syncStatus; set(v) { st.syncStatus = v }
    private val later: MutableSet<String> get() = st.later
    private var askedAgain: Boolean get() = st.askedAgain; set(v) { st.askedAgain = v }

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = lock()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // No screenshots or recents preview. Debug builds can opt out for UI review:
        // adb shell run-as dev.mandel.layer.pass touch files/allow-screenshots
        val review = BuildConfig.DEBUG && java.io.File(filesDir, "allow-screenshots").exists()
        if (!review) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        identity = Identity(this)
        prompt = Prompt(this, identity)
        hasIdentity = identity.exists
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        session = LayerSession(this, listOf(Colls.ENTRY, Colls.WRAP, Colls.MEMBER), onStatus = { syncStatus = it }) { refresh() }
        lifecycle.addObserver(session)
        io.execute {
            runCatching {
                client.describe(Colls.ENTRY, "Pass (test)", listOf("path"), listOf("url"))
                client.describe(Colls.WRAP, "Pass (test)", listOf("name"), listOf("kind"))
                client.describe(Colls.MEMBER, "Pass (test)", listOf("name"), listOf("kind"))
            }
        }
        setContent { PassApp(this) }
        tick()
    }

    /** Re-checks the unlock window every few seconds so the UI locks on time. */
    private fun tick() {
        val now = Session.unlocked
        if (unlocked && !now) lock() else unlocked = now
        main.postDelayed(::tick, 5_000)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        session.active()
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        unregisterReceiver(screenOff)
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    fun lock() {
        Session.lock()
        unlocked = false
        revealed = emptyMap()
        asking = null
    }

    @Volatile private var refreshing = false
    @Volatile private var again = false

    /** Reload from the local layer copy: on resume and whenever pass.* changes. */
    fun refresh() {
        if (refreshing) { again = true; return }
        refreshing = true
        io.execute {
            do {
                again = false
                runCatching { vault.load(identity.memberId) }
                    .onSuccess { s -> main.post { snapshot = s; loadError = null; afterLoad(s) } }
                    .onFailure { e -> main.post { loadError = e.message } }
            } while (again)
            refreshing = false
        }
    }

    private fun afterLoad(s: Vault.Snapshot) {
        hasIdentity = identity.exists
        // Our member record is gone entirely (a wipe), and a vault exists again: ask again
        // automatically. A removed or denied phone keeps its record (removed = true) and
        // waits for the person to tap "Ask for access".
        if (hasIdentity && !s.access.noVault && s.access.mine == null && s.access.myRecord == null && !askedAgain) {
            askedAgain = true
            requestAccess()
        }
        if (unlocked && asking == null) asking = s.access.pending.firstOrNull { it.id !in later }
        if (Session.key() != null && s.access.mine == null) lock() // revoked or rotated away
    }


    private fun deviceName(): String =
        Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL

    private fun me() = Member(identity.memberId, deviceName(), "phone", identity.recipient)

    private fun background(f: () -> Unit) = io.execute {
        runCatching(f).onFailure { e -> main.post { message = e.message ?: e.toString() } }
        runCatching { vault.load(identity.memberId) }.onSuccess { s -> main.post { snapshot = s; afterLoad(s) } }
    }

    // ---- setup and access ----

    fun setUp() = prompt.setup(onDone = { hasIdentity = true; requestAccess() }, onFail = { message = it })

    fun requestAccess() = background { vault.join(me()) }

    fun createVault() {
        val access = snapshot?.access ?: return
        background {
            val key = vault.create(me(), access)
            Session.open(key)
            main.post { unlocked = true; message = "Created the TEST vault" }
        }
    }

    /** Run [then] with the vault key, prompting if the window has closed. */
    fun withKey(then: (ByteArray) -> Unit) {
        val access = snapshot?.access ?: return
        Session.key()?.let { return then(it) }
        if (access.mine == null) {
            message = if (access.noVault) "Create the vault first" else "This phone isn't allowed to open the vault yet"
            return
        }
        prompt.unlock(vault, access, onDone = { k ->
            unlocked = true
            snapshot?.let { s -> if (asking == null) asking = s.access.pending.firstOrNull { it.id !in later } }
            then(k)
        }, onFail = { message = it })
    }

    fun unlock() = withKey { }

    fun approve(m: Member) = withKey { k -> asking = null; background { vault.approve(k, m, identity.memberId) }; message = "Allowed ${m.name}" }
    fun deny(m: Member) { asking = null; background { vault.deny(m) } }
    fun later(m: Member) { later += m.id; asking = null }
    /** "Review" on the asking card: reopen the dialog, even for requests put off with Later. */
    fun review() = withKey { asking = snapshot?.access?.pending?.firstOrNull() }

    fun revoke(w: Wrap) = withKey { k ->
        val s = snapshot ?: return@withKey
        background {
            val (newKey, dropped) = vault.revokeAndRotate(k, w.member, s)
            Session.open(newKey)
            main.post {
                revealed = emptyMap()
                message = "Removed ${w.name}; vault key rotated" + if (dropped.isNotEmpty()) " (YubiKey wraps removed: ${dropped.joinToString()})" else ""
            }
        }
    }

    // ---- entries ----

    fun reveal(e: Entry) = withKey { k ->
        background {
            val b = vault.reveal(k, e)
            main.post { revealed = revealed + (e.id to b) }
        }
    }

    fun save(existing: Entry?, path: String, url: String, text: String) = withKey { k ->
        background {
            val e = vault.put(k, existing, path, url, text)
            main.post { revealed = revealed + (e.id to Body(text)); screen = Screen.View(e.id) }
        }
    }

    fun delete(e: Entry) {
        background { vault.delete(e) }
        undo = e
        screen = Screen.List
    }

    fun restore(e: Entry) = background { vault.restore(e) }

    fun addSamples() = withKey { k -> background { val n = vault.addSamples(k); main.post { message = "Added $n sample entries" } } }

    fun wipe() {
        val s = snapshot ?: return
        background {
            val n = vault.wipe(s)
            identity.reset()
            main.post {
                lock()
                hasIdentity = false
                askedAgain = true
                screen = Screen.List
                message = "Wiped the TEST vault ($n entries, every device's access)"
            }
        }
    }

    fun openTrash() = runCatching { LayerClient.openTrash(this, listOf(Colls.ENTRY)) }
        .onFailure { message = "Couldn't open Trash: ${it.message}" }

    /** Copy as sensitive (hidden from clipboard previews); cleared after 45 s if still ours. */
    fun copy(label: String, value: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        val clip = ClipData.newPlainText("Pass", value)
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        cm.setPrimaryClip(clip)
        if (Build.VERSION.SDK_INT < 33) message = "Copied $label"
        main.postDelayed({
            runCatching {
                if (cm.primaryClip?.getItemAt(0)?.text?.toString() == value) cm.clearPrimaryClip()
            }
        }, 45_000)
    }

    fun fingerprint(recipient: String): String = runCatching { GoCrypto.fingerprint(recipient) }.getOrDefault("?")
}
