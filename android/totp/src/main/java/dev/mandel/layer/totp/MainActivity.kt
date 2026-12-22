package dev.mandel.layer.totp

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.LayerSession
import dev.mandel.layer.client.feedback.ShakeFeedback
import dev.mandel.layer.vault.VaultController
import dev.mandel.layer.vault.VaultState
import dev.mandel.layer.vault.Wrap
import java.util.concurrent.Executors

/**
 * Codes: TOTP accounts kept in the layer, their secrets sealed with Codes'
 * own vault key (android/vault, the same flow as Pass's, a separate vault).
 * Opens to one fingerprint prompt that is the vault unlock (BiometricPrompt
 * with a CryptoObject): it decrypts this phone's identity, unwraps the vault
 * key and opens every secret, then suggestions and the full list. A phone
 * still waiting for access gets the same prompt (it opens the vault if the
 * approval landed while it was up); a phone not set up gets the plain one.
 * Either way, until it's in the vault it sees the access card and account
 * names, without codes (plus any account not sealed yet).
 */
class MainActivity : FragmentActivity(), CodesHost {
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "codes-io") }
    private val auxIo = Executors.newSingleThreadExecutor { r -> Thread(r, "codes-aux") }
    private val main = Handler(Looper.getMainLooper())
    private lateinit var vault: Vault
    override lateinit var access: VaultController

    enum class Screen { List, Devices }

    /** Vault UI state across recreation (rotation, fold, text size); the key is in [CodesSession]. */
    class Holder : ViewModel() {
        val vault = VaultState(CodesSession.key() != null)
        var screen by mutableStateOf(Screen.List)
    }

    private val holder: Holder by viewModels()

    // UI state, read by Compose.
    override var locked by mutableStateOf(!unlockedNow())
    override var declined by mutableStateOf(false)
    override var unlockError by mutableStateOf<String?>(null)
    override var snapshot by mutableStateOf<Vault.Snapshot?>(null)
    override var loadError by mutableStateOf<String?>(null)
    override var syncStatus by mutableStateOf<LayerClient.SyncStatus?>(null)
    override var deleted by mutableStateOf<List<Pair<Account, Long>>>(emptyList())
    override var undo by mutableStateOf<Account?>(null) // just deleted; the snackbar offers to bring it back
    override var pendingAdd by mutableStateOf<PendingAdd?>(null)
    override var askPassword by mutableStateOf<String?>(null) // Aegis export JSON awaiting its password
    override var message by mutableStateOf<String?>(null)
    var sealing by mutableStateOf(false)
    override var screen: Screen get() = holder.screen; set(v) { holder.screen = v }

    data class PendingAdd(val accounts: List<Account>, val duplicates: Int, val skipped: Int, val source: String)

    private fun unlockedNow() = CodesSession.key() != null || CodesSession.legacy

    /** Keys of other vaults this phone holds (two phones made one apart), until the next sweep re-seals under the current one. */
    private var otherKeys: Map<String, ByteArray> = emptyMap()
    private var promptOnLoad = false
    private var sweptThisUnlock = false
    private var sealFailed = false // a run failed: don't retry (and write again) until the next unlock

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = lock()
    }

    fun lock() = access.lock()

    val scan = registerForActivityResult(ScanContract()) { r -> r.contents?.let { handleText(it, "QR code") } }
    val pickImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { readQrImage(it) }
    }
    val pickAegis = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { readAegis(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // No screenshots or recents preview. Debug builds can opt out for UI review:
        // adb shell run-as dev.mandel.layer.totp touch files/allow-screenshots
        val review = BuildConfig.DEBUG && java.io.File(filesDir, "allow-screenshots").exists()
        if (!review) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        vault = Vault(this)
        access = VaultController(
            this, holder.vault, vault.members, codesIdentity(this), CodesSession, CodesTexts,
            background = ::write, post = { main.post(it) }, message = { m -> main.post { message = m } },
            onLock = {
                locked = true
                sweptThisUnlock = false
                sealFailed = false
                otherKeys.values.forEach { it.fill(0) }
                otherKeys = emptyMap()
                snapshot = snapshot?.let { s -> s.copy(accounts = s.accounts.map { if (it.sealed.isNotEmpty()) it.copy(secret = "") else it }) }
            },
            requestUnlock = { maybeAutoUnlock() },
        )
        // From the layer app's "Waiting for you": that member's Allow dialog once unlocked.
        if (savedInstanceState == null) access.allowFrom(intent)
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        intent?.dataString?.let { if (it.startsWith("otpauth")) handleText(it, "link") }
        session = LayerSession(this, listOf(Vault.ACCOUNTS, Vault.USAGE, Vault.LOGOS, CodesSpec.wraps, CodesSpec.members), onStatus = { syncStatus = it }) { refresh(refreshLogos = true) }
        lifecycle.addObserver(session)
        ShakeFeedback.attach(this, "Codes") { if (locked) "Locked" else when (screen) { Screen.List -> "List"; Screen.Devices -> "Devices" } }
        setContent { CodesApp(this) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.dataString?.let { if (it.startsWith("otpauth")) handleText(it, "link") }
        access.allowFrom(intent)
    }

    override fun onStart() {
        super.onStart()
        if (CodesSession.stoppedAt > 0 && System.currentTimeMillis() - CodesSession.stoppedAt > LOCK_AFTER_MS) lock()
    }

    override fun onResume() {
        super.onResume()
        locked = !unlockedNow()
        declined = false
        unlockError = null
        // The startup prompt opens as soon as the window has focus (and immediately
        // when this phone already has a local identity, without waiting for Layer IPC).
        if (locked) promptOnLoad = true
        maybeAutoUnlock()
        refresh()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) maybeAutoUnlock()
    }

    /** Layer syncs while Codes is on screen (see LayerSession); touches keep that going. */
    private lateinit var session: LayerSession

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        session.active()
        return super.dispatchTouchEvent(ev)
    }

    override fun onStop() {
        super.onStop()
        access.prompt.cancelIfShowing()
        CodesSession.stoppedAt = System.currentTimeMillis()
    }

    override fun onDestroy() {
        unregisterReceiver(screenOff)
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /**
     * Trigger automatic biometric unlock as soon as the activity window has focus
     * (preventing Android 14–17 from dropping pre-focus prompts during cold start
     * or fold/unfold transitions). When this phone already has a local identity,
     * launch immediately without waiting for Layer IPC; only wait for vault access
     * metadata on a brand-new phone with no identity yet.
     */
    private fun maybeAutoUnlock() {
        val hasIdentity = access.identity.exists
        val a = access.access
        if (CodesLockPolicy.shouldAutoUnlock(
                locked = locked,
                promptOnLoad = promptOnLoad,
                declined = declined,
                hasIdentity = hasIdentity,
                hasAccess = a != null,
                hasWindowFocus = hasWindowFocus(),
                promptShowing = access.prompt.isShowing,
                loadError = loadError,
                unlockError = unlockError,
            )
        ) {
            promptOnLoad = false
            launchUnlockPrompt()
            return
        }
        val member = hasIdentity && a?.mine != null
        // Allowed into the vault while the waiting screen was up: one prompt opens the codes.
        if (!locked && member && CodesSession.key() == null && !declined && hasWindowFocus() && !access.prompt.isShowing) {
            launchUnlockPrompt()
        }
    }

    /**
     * Explicit user tap on the lock screen's Unlock button (or a hidden code).
     * Clears declined/error state immediately so the UI shows "Unlocking…", then
     * launches the biometric prompt immediately when a local identity exists
     * (or reloads first on a brand-new phone whose access hasn't loaded yet).
     */
    override fun unlock() {
        declined = false
        unlockError = null
        loadError = null
        if (!access.identity.exists && access.access == null) {
            promptOnLoad = true
            refresh()
            return
        }
        promptOnLoad = false
        launchUnlockPrompt()
    }

    /**
     * A phone with an identity always gets the identity prompt, in the vault or
     * still waiting: an approval can land while it's up (the sync that brings the
     * wrap runs once Codes is back on screen, often after this prompt has
     * opened), and what it opens is decided when it succeeds
     * (VaultController.open). Only a phone not set up gets the plain prompt.
     */
    private fun launchUnlockPrompt() {
        if (access.identity.exists) {
            access.open(
                others = { keys -> otherKeys = keys },
                onCancel = { declined = true },
                onFail = { m -> unlockError = m; message = m },
            ) { key ->
                // No key: still waiting for access, so this was the plain unlock.
                CodesSession.legacy = key == null
                unlockError = null
                declined = false
                locked = false
                refresh()
            }
        } else access.prompt.plain(
            onOk = {
                CodesSession.legacy = true
                unlockError = null
                declined = false
                locked = false
                refresh()
            },
            onFail = { m -> unlockError = m; message = m },
            onCancel = { declined = true },
        )
    }

    /** Reload from the local layer copy: on resume, and whenever Codes' collections change. */
    override fun refresh() = refresh(refreshLogos = false)

    private fun refresh(refreshLogos: Boolean) {
        if (refreshLogos) auxRefreshLogos = true
        if (refreshing) { again = true; return }
        refreshing = true
        io.execute {
            do {
                again = false
                runCatching { vault.load(access.identity.memberId, CodesSession.key()) }
                    .onSuccess { s ->
                        main.post { loaded(s) }
                        scheduleAux(refreshLogos = !logosLoaded || auxRefreshLogos)
                    }
                    .onFailure { e -> main.post { loadError = e.message ?: "Couldn't reach Layer" } }
            } while (again)
            refreshing = false
        }
    }

    private fun scheduleAux(refreshLogos: Boolean) {
        if (refreshLogos) auxRefreshLogos = true
        if (auxRunning) { auxAgain = true; return }
        auxRunning = true
        auxIo.execute {
            do {
                auxAgain = false
                if (!described) {
                    if (runCatching { vault.describe() }.isSuccess) described = true
                }
                val wantLogos = auxRefreshLogos || !logosLoaded
                auxRefreshLogos = false
                if (wantLogos) {
                    runCatching { vault.loadLogos() }.onSuccess { logos ->
                        logosLoaded = true
                        main.post { snapshot = snapshot?.copy(logos = logos) }
                    }
                }
                runCatching { vault.deleted() }.onSuccess { d -> main.post { deleted = d } }
            } while (auxAgain)
            auxRunning = false
        }
    }

    @Volatile private var refreshing = false
    @Volatile private var again = false
    @Volatile private var described = false
    @Volatile private var logosLoaded = false
    @Volatile private var auxRefreshLogos = false
    @Volatile private var auxRunning = false
    @Volatile private var auxAgain = false

    private fun loaded(s: Vault.Snapshot) {
        val merged = if (s.logos.isEmpty() && !snapshot?.logos.isNullOrEmpty()) s.copy(logos = snapshot!!.logos) else s
        snapshot = merged
        loadError = null
        merged.access?.let { access.afterLoad(it) }
        locked = !unlockedNow()
        if (merged.access == null) return
        maybeAutoUnlock()
        val key = CodesSession.key() ?: return
        if (!sealFailed && (!sweptThisUnlock || merged.unsealed > 0)) {
            sweptThisUnlock = true
            sweep(key)
        }
    }

    // ---- sealing (migration and sweep) ----

    /** Create the Codes vault here and seal every account (Access card → Create). */
    override fun createVault() = access.createVault(prepare = { vault.syncBeforeCreate() }, after = { key ->
        main.post { locked = false; CodesSession.legacy = false; sweptThisUnlock = true }
        sealNow(key)
    })

    private fun sweep(key: ByteArray) {
        val others = otherKeys
        if (sealing) return
        io.execute {
            val needed = runCatching { vault.sealer.needed(key, others.keys) }.getOrDefault(false)
            if (needed) sealNow(key, others)
        }
    }

    /** On the io thread: seal, verify, clear plaintext, checkpoint; say what happened. */
    private fun sealNow(key: ByteArray, others: Map<String, ByteArray> = emptyMap()) {
        val own = key.copyOf()
        main.post { sealing = true }
        val msg = try {
            // A copy: locking (screen off) zeroes the session's key, and must not change it mid-run.
            val r = own.let { vault.sealer.run(it, others) }
            if (!r.ok) main.post { sealFailed = true }
            when {
                !r.ok && r.cleared == 0 -> "Couldn't seal ${r.failed.size} account(s) (${r.failed.joinToString()}). Nothing was removed: their secrets stay unsealed."
                !r.ok -> "Sealed ${r.sealed}; ${r.failed.size} still unsealed (${r.failed.joinToString()})."
                r.cleared > 0 -> "Sealed ${r.sealed} account(s) and removed their unsealed secrets; " + vault.compact()
                r.sealed > 0 -> "Re-sealed ${r.sealed} account(s) under this vault key"
                else -> null
            }
        } catch (e: Exception) {
            main.post { sealFailed = true }
            "Sealing stopped (${e.message}). Nothing was lost: unsealed secrets are removed only after every sealed copy checks out. It tries again at the next unlock."
        } finally {
            own.fill(0)
            if (others.isNotEmpty()) main.post { otherKeys.values.forEach { it.fill(0) }; otherKeys = emptyMap() }
        }
        main.post { sealing = false; msg?.let { message = it } }
        refresh()
    }

    override fun revoke(w: Wrap) = access.revoke(w, reseal = { old, new -> vault.sealer.resealWrites(old, new) })

    // ---- codes ----

    override fun copy(a: Account, now: Long) {
        if (!a.readable) {
            val member = access.identity.exists && snapshot?.access?.mine != null
            when {
                member && CodesSession.key() == null -> unlock() // allowed in, prompt was dismissed: tap opens it
                member -> message = "${a.title} is sealed with another vault key; open Codes on the phone that made it"
                else -> message = "This phone can't show codes until it's allowed into the Codes vault"
            }
            return
        }
        val code = Otp.code(a, now)
        val clip = ClipData.newPlainText("Codes", code)
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        if (Build.VERSION.SDK_INT < 33) message = "Copied ${a.title}" // 13+ shows its own copy confirmation
        val current = snapshot?.mine?.get(a.id)
        io.execute {
            runCatching { vault.recordUse(a.id, current, now) }.onSuccess { u ->
                main.post {
                    snapshot = snapshot?.let { s ->
                        val others = s.usage[a.id].orEmpty().filter { it !== current }
                        s.copy(usage = s.usage + (a.id to others + u), mine = s.mine + (a.id to u))
                    }
                }
            }
        }
    }

    override fun rename(a: Account, issuer: String, label: String) = write { vault.rename(a, issuer, label) }
    /** Delete at once; the snackbar's Undo writes it back. */
    override fun delete(a: Account) {
        write { vault.delete(a) }
        undo = a
    }

    /** Undo a delete: write back exactly what Trash holds for it (sealed). */
    override fun restore(a: Account) = write {
        val r = LayerClient(this).deleted(Vault.ACCOUNTS).firstOrNull { it.id == a.id } ?: error("${a.title} is no longer in Trash")
        LayerClient(this).restore(Vault.ACCOUNTS, r)
    }

    /** Recently deleted lives in the layer app's Trash, shared by every app. */
    override fun openTrash() {
        runCatching { LayerClient.openTrash(this, listOf(Vault.ACCOUNTS)) }
            .onFailure { message = "Couldn't open Trash: ${it.message}" }
    }

    /** New accounts are sealed with the vault key as they're written. */
    override fun confirmAdd() {
        val p = pendingAdd ?: return
        pendingAdd = null
        access.withKey { k ->
            write {
                vault.addAll(p.accounts, k)
                main.post { message = if (p.accounts.size == 1) "Added ${p.accounts[0].title}" else "Added ${p.accounts.size} accounts" }
            }
        }
    }

    private fun write(f: () -> Unit) = io.execute {
        runCatching(f).onFailure { e -> main.post { message = e.message } }
        runCatching { vault.load(access.identity.memberId, CodesSession.key()) }.onSuccess { s -> main.post { loaded(s) } }
        scheduleAux(refreshLogos = false)
    }

    // ---- adding accounts ----

    fun handleText(text: String, source: String) {
        val now = System.currentTimeMillis()
        val t = text.trim()
        runCatching {
            when {
                t.startsWith("otpauth-migration://", true) -> Import.migration(t, now)
                t.startsWith("otpauth://", true) -> listOf(Import.otpauth(t, now))
                else -> error("That's not a 2FA code (expected an otpauth:// link)")
            }
        }.onSuccess { stage(it, 0, source) }.onFailure { message = it.message }
    }

    override fun addManual(issuer: String, label: String, secret: String) {
        val s = secret.uppercase().replace(" ", "")
        if (!Otp.valid(s)) {
            message = "That key isn't valid (expected letters A–Z and digits 2–7)"
            return
        }
        stage(listOf(Account(Import.newId(), issuer.trim(), label.trim(), s, added = System.currentTimeMillis())), 0, "manual entry")
    }

    private fun stage(found: List<Account>, skipped: Int, source: String) {
        val existing = snapshot?.accounts.orEmpty()
        val secrets = existing.filter { it.readable }.map { it.secret }.toSet()
        val ids = existing.map { it.id }.toSet()
        val fresh = found.filter { it.secret !in secrets && it.id !in ids }
        if (fresh.isEmpty()) {
            message = if (found.isEmpty()) "No time-based codes found in $source" else "Already added"
            return
        }
        pendingAdd = PendingAdd(fresh, found.size - fresh.size, skipped, source)
    }

    private fun readQrImage(uri: Uri) = io.execute {
        val text = runCatching {
            val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { d, _, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            Qr.decode(bmp)
        }.getOrNull()
        main.post { if (text == null) message = "No QR code found in that image" else handleText(text, "image") }
    }

    private fun readAegis(uri: Uri) = io.execute {
        val json = runCatching { contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() } }
            .getOrElse { e -> main.post { message = e.message }; return@execute }
        importAegis(json, null)
    }

    override fun importAegis(json: String, password: CharArray?) = io.execute {
        try {
            val (accts, skipped) = Import.aegis(json, password, System.currentTimeMillis())
            main.post { askPassword = null; stage(accts, skipped, "Aegis export") }
        } catch (e: Import.NeedsPassword) {
            main.post { askPassword = json }
        } catch (e: Exception) {
            main.post { message = e.message ?: "Couldn't read that file" }
        } finally {
            password?.fill(' ')
        }
    }

    override fun startScan() = scan.launch(
        ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("Point at the 2FA QR code")
            .setBeepEnabled(false).setOrientationLocked(false)
    )

    override fun startImage() = pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    override fun startAegis() = pickAegis.launch(arrayOf("application/json", "application/octet-stream", "*/*"))
    override fun pasteLink() {
        val t = getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
        if (t.isNullOrBlank()) message = "Clipboard is empty" else handleText(t, "clipboard")
    }

    companion object {
        const val LOCK_AFTER_MS = 2 * 60_000L
    }
}
