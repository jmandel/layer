package dev.mandel.layer.pass

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import dev.mandel.layer.client.feedback.ShakeFeedback
import dev.mandel.layer.vault.VaultController
import dev.mandel.layer.vault.VaultState
import java.util.concurrent.Executors

/**
 * Pass: a password manager on the layer (prototype, TEST VAULT only). The
 * list and search need no unlock (paths and urls are readable); anything that
 * shows a password unlocks the vault key with a biometric prompt, then keeps
 * it for two minutes. Setup, approvals and devices are the shared vault flow
 * ([VaultController], android/vault), the same as Codes'.
 */
class MainActivity : FragmentActivity(), PassHost {
    private val io get() = st.io
    private val main = Handler(Looper.getMainLooper())
    private lateinit var session: LayerSession
    val client by lazy { LayerClient(this) }
    val vault by lazy { Vault(LayerRecords(client), GoCrypto) }
    override lateinit var access: VaultController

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
        var message by mutableStateOf<String?>(null)
        var undo by mutableStateOf<Entry?>(null)
        val memory = PassMemory()
        val io = Executors.newSingleThreadExecutor()
        override fun onCleared() {
            memory.clear()
            io.shutdown()
        }
        var syncStatus by mutableStateOf<LayerClient.SyncStatus?>(null)
        val vault = VaultState(Session.unlocked)
    }

    private val st: State by viewModels()
    override var snapshot: Vault.Snapshot? get() = st.snapshot; set(v) { st.snapshot = v }
    override var loadError: String? get() = st.loadError; set(v) { st.loadError = v }
    override var screen: Screen get() = st.screen; set(v) { st.screen = v }
    override val unlocked: Boolean get() = st.vault.unlocked
    override var message: String? get() = st.message; set(v) { st.message = v }
    override var undo: Entry? get() = st.undo; set(v) { st.undo = v }
    override val memory get() = st.memory
    override var syncStatus: LayerClient.SyncStatus? get() = st.syncStatus; set(v) { st.syncStatus = v }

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
        access = VaultController(
            this, st.vault, vault.members, passIdentity(this), Session, PassTexts,
            background = ::background, post = { main.post(it) }, message = { m -> main.post { message = m } },
            onLock = {
                memory.clear()
                (screen as? Screen.Edit)?.let { screen = it.id?.let(Screen::View) ?: Screen.List }
            },
        )
        // From the layer app's "Waiting for you": unlock, then that member's Allow dialog.
        if (savedInstanceState == null) access.allowFrom(intent)
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        session = LayerSession(this, listOf(Colls.ENTRY, Colls.WRAP, Colls.MEMBER), onStatus = { syncStatus = it }) { refresh() }
        lifecycle.addObserver(session)
        ShakeFeedback.attach(this, "Pass") { when (screen) { Screen.List -> "List"; is Screen.View -> "View"; is Screen.Edit -> "Edit"; Screen.Devices -> "Devices" } }
        Thread({
            runCatching {
                client.describe(Colls.ENTRY, "Pass L", listOf("path"), listOf("url"))
                client.describe(Colls.WRAP, "Pass L", listOf("name"), listOf("kind"))
                client.describe(Colls.MEMBER, "Pass L", listOf("name"), listOf("kind"))
            }
        }, "pass-describe").start()
        setContent { PassApp(this) }
        tick()
    }

    /** Only this activity’s ticker is cancelled on recreation. Pending writes still reach the ViewModel. */
    private val ticker = Runnable { tick() }
    private fun tick() {
        val now = Session.unlocked
        if (unlocked && !now) lock() else st.vault.unlocked = now
        main.postDelayed(ticker, 1_000)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        access.allowFrom(intent)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onStop() {
        super.onStop()
        access.prompt.cancelIfShowing()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        session.active()
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        unregisterReceiver(screenOff)
        main.removeCallbacks(ticker)
        super.onDestroy()
    }

    override fun lock() = access.lock()

    override var refreshing by mutableStateOf(false)
        private set
    private var again = false

    /** Reload from the local layer copy: on resume and whenever pass.* changes. */
    override fun refresh() {
        if (refreshing) { again = true; return }
        again = false
        refreshing = true
        io.execute {
            runCatching { vault.load(access.identity.memberId) }
                .onSuccess { s -> main.post { snapshot = s; loadError = null; access.afterLoad(s.access) } }
                .onFailure { main.post { loadError = "Couldn’t read entries." } }
            main.post {
                refreshing = false
                if (again && !isDestroyed) refresh()
            }
        }
    }

    private fun background(f: () -> Unit) = io.execute {
        runCatching(f).onFailure { main.post { message = "Couldn’t complete the request. Try again." } }
        runCatching { vault.load(access.identity.memberId) }.onSuccess { s -> main.post { snapshot = s; loadError = null; access.afterLoad(s.access) } }
    }

    /** Run [then] with the vault key, prompting if the window has closed. */
    fun withKey(then: (ByteArray) -> Unit) = access.withKey(then = then)

    override fun revoke(w: Wrap) {
        val s = snapshot ?: return
        access.revoke(w, reseal = { old, new -> vault.resealWrites(old, new, s.entries) }, done = { main.post { memory.clear() } })
    }

    // ---- entries ----

    override fun reveal(e: Entry) {
        val ticket = memory.generation
        withKey { key ->
            // Both the unlock callback and the recomposed pane can request the same body.
            if (!memory.beginReveal(ticket, e.id)) return@withKey
            io.execute {
                val result = runCatching { vault.reveal(key, e) }
                main.post {
                    if (!memory.finishReveal(ticket, e.id) || Session.key() !== key) return@post
                    result.onSuccess { memory.publish(ticket, true, e.id, it) }
                        .onFailure { message = "Couldn’t open this entry. Try again." }
                }
            }
        }
    }

    override fun save(existing: Entry?, path: String, url: String, text: String) {
        if (memory.saving) return
        val ticket = memory.generation
        val draft = memory.draft
        withKey { key ->
            if (memory.generation != ticket || draft !== memory.draft) return@withKey
            val before = snapshot ?: return@withKey
            memory.saving = true
            draft?.error = null
            io.execute {
                val result = runCatching {
                    check(Session.key() === key)
                    val entry = vault.put(key, existing, path, url, text)
                    entry to before.withEntry(entry)
                }
                main.post {
                    if (ticket != memory.generation) return@post
                    memory.saving = false
                    result.onSuccess { (entry, updated) ->
                        // An earlier queued refresh may have delivered other edits during the write.
                        snapshot = if (snapshot === before) updated else snapshot?.withEntry(entry) ?: updated
                        if (memory.publish(ticket, Session.key() === key, entry.id, Body(text)) && memory.draft === draft) {
                            memory.draft = null
                            screen = Screen.View(entry.id)
                        }
                    }.onFailure { draft?.error = "Couldn’t save this entry. Try again." }
                }
            }
        }
    }

    override fun delete(e: Entry) {
        background { vault.delete(e) }
        memory.forget(e.id)
        undo = e
        screen = Screen.List
    }

    override fun restore(e: Entry) = background { vault.restore(e) }

    override fun addSamples() = withKey { k -> background { val n = vault.addSamples(k); main.post { message = "Added $n sample entries" } } }

    override fun wipe() {
        val s = snapshot ?: return
        background {
            val n = vault.wipe(s)
            access.identity.reset()
            main.post {
                lock()
                st.vault.hasIdentity = false
                st.vault.askedAgain = true
                screen = Screen.List
                message = "Wiped the TEST vault ($n entries, every device's access)"
            }
        }
    }

    override fun openTrash() {
        runCatching { LayerClient.openTrash(this, listOf(Colls.ENTRY)) }
            .onFailure { message = "Couldn’t open Trash. Try again." }
    }

    /** Copy as sensitive (hidden from clipboard previews); cleared after 45 s if still ours. */
    override fun copy(label: String, value: String) {
        SensitiveClipboard.copy(this, value)
        if (Build.VERSION.SDK_INT < 33) message = "Copied $label"
    }
}
