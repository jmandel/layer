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
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.client.LayerSession
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.util.concurrent.Executors

/**
 * Codes: TOTP accounts kept in the layer. Opens to a face/fingerprint prompt,
 * then suggestions and the full list. All state lives in the layer; this app
 * stores nothing but a per-phone tag for its usage records.
 */
class MainActivity : FragmentActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var vault: Vault

    /**
     * Unlock lives with the process, not the activity, so unfolding, rotating
     * or a text-size change (which recreate the activity) don't ask again.
     * Screen-off or two minutes away still lock.
     */
    private object Session {
        var unlocked = false
        var stoppedAt = 0L
    }

    // UI state, read by Compose.
    var locked by mutableStateOf(!Session.unlocked)
    var snapshot by mutableStateOf<Vault.Snapshot?>(null)
    var loadError by mutableStateOf<String?>(null)
    var syncStatus by mutableStateOf<LayerClient.SyncStatus?>(null)
    var deleted by mutableStateOf<List<Pair<Account, Long>>>(emptyList())
    var undo by mutableStateOf<Account?>(null) // just deleted; the snackbar offers to bring it back
    var pendingAdd by mutableStateOf<PendingAdd?>(null)
    var askPassword by mutableStateOf<String?>(null) // Aegis export JSON awaiting its password
    var message by mutableStateOf<String?>(null)

    data class PendingAdd(val accounts: List<Account>, val duplicates: Int, val skipped: Int, val source: String)

    private var prompting = false

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            lock()
        }
    }

    private fun lock() {
        Session.unlocked = false
        locked = true
    }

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
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        intent?.dataString?.let { if (it.startsWith("otpauth")) handleText(it, "link") }
        session = LayerSession(this, listOf(Vault.ACCOUNTS, Vault.USAGE, Vault.LOGOS), onStatus = { syncStatus = it }) { refresh() }
        lifecycle.addObserver(session)
        io.execute { runCatching { vault.describe() } }
        setContent { CodesApp(this) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.dataString?.let { if (it.startsWith("otpauth")) handleText(it, "link") }
    }

    override fun onStart() {
        super.onStart()
        if (Session.stoppedAt > 0 && System.currentTimeMillis() - Session.stoppedAt > LOCK_AFTER_MS) lock()
    }

    override fun onResume() {
        super.onResume()
        if (locked) unlock() else refresh()
    }

    /** Layer syncs while Codes is on screen (see LayerSession); touches keep that going. */
    private lateinit var session: LayerSession

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        session.active()
        return super.dispatchTouchEvent(ev)
    }

    override fun onStop() {
        super.onStop()
        Session.stoppedAt = System.currentTimeMillis()
    }

    override fun onDestroy() {
        unregisterReceiver(screenOff)
        super.onDestroy()
    }

    fun unlock() {
        if (prompting) return
        prompting = true
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Codes")
            .setAllowedAuthenticators(BIOMETRIC_WEAK or DEVICE_CREDENTIAL)
            .setConfirmationRequired(false)
            .build()
        BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                prompting = false
                Session.unlocked = true
                locked = false
                refresh()
            }

            override fun onAuthenticationError(code: Int, msg: CharSequence) {
                prompting = false
            }
        }).authenticate(info)
        // Load in the background meanwhile, so the list is ready the moment it unlocks.
        refresh()
    }

    /** Reload from the local layer copy: on resume, and whenever Codes' collections change. */
    fun refresh() {
        if (refreshing) { again = true; return }
        refreshing = true
        io.execute {
            do {
                again = false
                runCatching { vault.load() }
                    .onSuccess { s -> main.post { snapshot = s; loadError = null } }
                    .onFailure { e -> main.post { loadError = e.message } }
                runCatching { vault.deleted() }.onSuccess { d -> main.post { deleted = d } }
            } while (again)
            refreshing = false
        }
    }

    @Volatile private var refreshing = false
    @Volatile private var again = false

    fun copy(a: Account, now: Long) {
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

    fun rename(a: Account, issuer: String, label: String) = write { vault.rename(a, issuer, label) }
    /** Delete at once; the snackbar's Undo writes it back. */
    fun delete(a: Account) {
        write { vault.delete(a) }
        undo = a
    }

    fun restore(a: Account) = write { vault.restore(a) }

    /** Recently deleted lives in the layer app's Trash, shared by every app. */
    fun openTrash() = runCatching { startActivity(LayerClient.trashIntent(listOf(Vault.ACCOUNTS))) }
        .onFailure { message = "Couldn't open Trash: ${it.message}" }

    fun confirmAdd() {
        val p = pendingAdd ?: return
        pendingAdd = null
        write {
            p.accounts.forEach { vault.add(it) }
            main.post { message = if (p.accounts.size == 1) "Added ${p.accounts[0].title}" else "Added ${p.accounts.size} accounts" }
        }
    }

    private fun write(f: () -> Unit) = io.execute {
        runCatching(f).onFailure { e -> main.post { message = e.message } }
        runCatching { vault.load() }.onSuccess { s -> main.post { snapshot = s } }
        runCatching { vault.deleted() }.onSuccess { d -> main.post { deleted = d } }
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

    fun addManual(issuer: String, label: String, secret: String) {
        val s = secret.uppercase().replace(" ", "")
        if (!Otp.valid(s)) {
            message = "That key isn't valid (expected letters A–Z and digits 2–7)"
            return
        }
        stage(listOf(Account(Import.newId(), issuer.trim(), label.trim(), s, added = System.currentTimeMillis())), 0, "manual entry")
    }

    private fun stage(found: List<Account>, skipped: Int, source: String) {
        val existing = snapshot?.accounts.orEmpty()
        val secrets = existing.map { it.secret }.toSet()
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

    fun importAegis(json: String, password: CharArray?) = io.execute {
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

    fun startScan() = scan.launch(
        ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("Point at the 2FA QR code")
            .setBeepEnabled(false).setOrientationLocked(false)
    )

    fun startImage() = pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    fun startAegis() = pickAegis.launch(arrayOf("application/json", "application/octet-stream", "*/*"))
    fun pasteLink() {
        val t = getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
        if (t.isNullOrBlank()) message = "Clipboard is empty" else handleText(t, "clipboard")
    }

    companion object {
        const val LOCK_AFTER_MS = 2 * 60_000L
    }
}
