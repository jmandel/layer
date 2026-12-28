package dev.mandel.layer.helm

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import dev.mandel.layer.client.LayerSession
import dev.mandel.layer.design.LayerTheme
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Shared by the app and the power-button sheet: permissions, dictation, phone control. */
abstract class HelmActivity : ComponentActivity() {
    private var afterMic: (() -> Unit)? = null
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) afterMic?.invoke()
        afterMic = null
    }
    private val askNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
    private val voice by lazy { Voice(this) }

    /** Which draft the files being picked are for, and where the camera was told to put its photo. */
    private var pickingFor: String? = null
    private var photo: Uri? = null
    private val pickPhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(Drafts.FILES_MAX)) { attach(pickingFor, it) }
    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { attach(pickingFor, it) }
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok -> if (ok) photo?.let { attach(pickingFor, listOf(it)) } }

    protected fun attach(to: String?, uris: List<Uri>) {
        val app = applicationContext // the copying may outlast this window
        val taken = photo
        agent.drafts.attach(
            to, uris.map { u ->
                {
                    try { Attached.take(app, app.agent.chats, u) }
                    finally { if (u == taken) runCatching { app.contentResolver.delete(u, null, null) } } // the camera's copy
                }
            },
        ) { ContextCompat.getMainExecutor(app).execute { Toast.makeText(app, it, Toast.LENGTH_SHORT).show() } }
    }

    private fun pick(to: String?, what: Pick) {
        pickingFor = to
        runCatching {
            when (what) {
                Pick.PHOTOS -> pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                Pick.FILES -> pickFiles.launch(arrayOf("*/*"))
                Pick.CAMERA -> {
                    val f = File(cacheDir, "camera").apply { mkdirs() }.resolve("photo-${System.currentTimeMillis()}.jpg")
                    photo = FileProvider.getUriForFile(this, "$packageName.files", f).also(takePhoto::launch)
                }
            }
        }.onFailure { toast("No app here can do that") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        photo = savedInstanceState?.getString("photo")?.let(Uri::parse)
        pickingFor = savedInstanceState?.getString("pickingFor")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("photo", photo?.toString())
        outState.putString("pickingFor", pickingFor)
    }

    protected val host by lazy {
        Host(
            startControl = {
                lifecycleScope.launch {
                    if (!Phone.connect(this@HelmActivity)) runCatching { startActivity(LayerShell.settingsIntent()) }
                }
            },
            allowModels = { runCatching { startActivity(agent.accessIntent()) } },
            allowLinux = { runCatching { startActivity(LayerShell.settingsIntent()) } },
            usePowerButton = ::takePowerButton,
            openApp = { app -> packageManager.getLaunchIntentForPackage(app)?.let { runCatching { startActivity(it) } } },
            dictate = { onText ->
                val go = { voice.start(onText) }
                if (granted(Manifest.permission.RECORD_AUDIO)) go() else {
                    afterMic = go
                    askMic.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            copy = { getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("Helm", it)) },
            voice = voice,
            pick = ::pick,
        )
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    protected fun askToNotify() {
        if (!granted(Manifest.permission.POST_NOTIFICATIONS)) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun takePowerButton() {
        val s = Phone.server.value
        lifecycleScope.launch {
            val out = withContext(Dispatchers.IO) {
                runCatching { s?.shell("setup", "cmd role add-role-holder android.app.role.ASSISTANT $packageName", 10_000) }.getOrNull()
            }
            if (out != null && !out.contains("rror") && !out.contains("exit")) toast("Hold the power button to open Helm")
            else runCatching { startActivity(Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS)) }
        }
    }

    protected fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onStop() {
        voice.stop()
        super.onStop()
    }
}

class MainActivity : HelmActivity() {
    private val boardDrafts by lazy { androidx.lifecycle.ViewModelProvider(this)[BoardDrafts::class.java] }
    private var workspace by mutableStateOf<Workspace?>(null)
    private val chat get() = workspace?.chatId
    private var scheduled by mutableStateOf<String?>(null)
    private var posture by mutableStateOf<Posture?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        scheduled = savedInstanceState?.getString("scheduled")
        workspace = savedInstanceState?.getSerializable("workspace", Workspace::class.java)
        if (savedInstanceState == null) take(intent)
        session = LayerSession(this, listOf(Sync.CHAT, Sync.NOTE, Sync.SKILL)) { agent.syncNow() }
        lifecycle.addObserver(session)
        askToNotify()
        lifecycleScope.launch {
            WindowInfoTracker.getOrCreate(this@MainActivity).windowLayoutInfo(this@MainActivity).collect { info ->
                val fold = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull()
                posture = fold?.let {
                    val bounds = it.bounds
                    Posture(bounds.left, bounds.top, bounds.right, bounds.bottom,
                        horizontal = it.orientation == FoldingFeature.Orientation.HORIZONTAL,
                        halfOpen = it.state == FoldingFeature.State.HALF_OPENED,
                        separating = it.isSeparating, occluding = it.occlusionType == FoldingFeature.OcclusionType.FULL)
                }
            }
        }
        setContent {
            val fullScreen by agent.fullScreen.collectAsState()
            androidx.compose.runtime.LaunchedEffect(fullScreen) { applySystemBars(fullScreen) }
            LayerTheme {
                androidx.compose.runtime.CompositionLocalProvider(LocalFullScreen provides fullScreen) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                        HelmUi(host, boardDrafts, posture, workspace, ::navigate, scheduled) { scheduled = it }
                    }
                }
            }
        }
    }

    private var lastAppliedFullScreen: Boolean? = null
    private var immersiveOverlays = 0

    internal fun enterImmersive(): () -> Unit {
        immersiveOverlays++
        applySystemBars(agent.fullScreen.value)
        return {
            immersiveOverlays--
            applySystemBars(agent.fullScreen.value)
        }
    }

    private fun applySystemBars(preference: Boolean) {
        val fullScreen = preference || immersiveOverlays > 0
        if (lastAppliedFullScreen == fullScreen) return
        lastAppliedFullScreen = fullScreen
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (fullScreen) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.statusBars())
        } else {
            controller.show(WindowInsetsCompat.Type.statusBars())
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applySystemBars(agent.fullScreen.value)
    }

    // This activity handles uiMode itself, so the system icons need their contrast updated too.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enableEdgeToEdge()
        applySystemBars(agent.fullScreen.value)
    }

    private lateinit var session: LayerSession

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean = super.dispatchTouchEvent(ev).also { session.active() }

    private fun navigate(next: Workspace?) {
        val id = next?.chatId
        val changed = chat != id
        workspace = next
        if (!changed) return
        showing = id
        if (id != null) RunService.clear(this, id)
        agent.prewarm(id?.let { agent.chat(it)?.model } ?: agent.model.value)
    }

    private fun take(i: Intent) {
        if (i.getBooleanExtra("reclaim", false)) {
            i.removeExtra("reclaim")
            if (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
            val id = i.getStringExtra("chatId") ?: return
            val token = i.getStringExtra("handoffToken") ?: return
            if (agent.runs.value[id]?.ownership?.requestReturn(token) == null) return
            agent.reclaimFromOwner(id, token)
            scheduled = null
            navigate(Workspace(id).openStage())
            return
        }
        i.getStringExtra(RunService.JOB)?.let { navigate(null); scheduled = it }
        i.getStringExtra(CHAT)?.let {
            scheduled = null
            navigate(if (i.getBooleanExtra(OPEN_BOARD, false)) Workspace(it).openBoard() else Workspace(it))
        }
        if (i.hasExtra("screen")) Phone.openedByOwner.value = i.getIntExtra("screen", -1)
        // Reopened from recents with the share that first started it, which was taken then.
        if (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (i.action == Intent.ACTION_SEND) {
            navigate(null)
            agent.drafts.add(null, listOfNotNull(i.getStringExtra(Intent.EXTRA_SUBJECT), i.getStringExtra(Intent.EXTRA_TEXT)).joinToString("\n"))
            IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)?.let { attach(null, listOf(it)) }
        }
        if (i.action == Intent.ACTION_SEND_MULTIPLE) {
            navigate(null)
            IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java)?.let { attach(null, it) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        take(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putSerializable("workspace", workspace)
        outState.putString("scheduled", scheduled)
    }

    override fun onResume() {
        super.onResume()
        showing = chat
        agent.foreground(true)
        jobs.repair()
        agent.refreshModels()
        agent.prewarm(chat?.let { agent.chat(it)?.model } ?: agent.model.value)
        agent.syncNow()
        lifecycleScope.launch { Phone.connect(this@MainActivity) }
        lifecycleScope.launch { agent.linux.refresh() }
    }

    override fun onStop() {
        agent.handBack()
        super.onStop()
    }

    override fun onPause() {
        showing = null
        agent.foreground(false)
        super.onPause()
    }

    companion object {
        internal const val OPEN_BOARD = "open-board"
        private const val CHAT = "chat"
        /** The chat on screen now, which needs no notification. */
        @Volatile var showing: String? = null

        fun intent(ctx: Context, chat: String?): Intent = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(CHAT, chat)
    }
}

/** The sheet the power button opens over any app. It has already read what's on screen. */
class AssistActivity : HelmActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        agent.refreshModels()
        agent.prewarm(agent.effectiveAssistModel())
        if (savedInstanceState == null) agent.drafts.drop(Drafts.SHEET) // left if the last one was killed
        val screen: Deferred<String?> = lifecycleScope.async(Dispatchers.IO) {
            if (!Phone.connect(this@AssistActivity)) null
            else runCatching { Phone.server.value?.seeOwner() }.getOrNull()?.takeIf { !it.startsWith("error") }?.take(8_000)
        }
        setContent {
            LayerTheme {
                var app by remember { mutableStateOf<String?>(null) }
                val defaultChatModel by agent.model.collectAsState()
                val defaultAssistModel by agent.assistModel.collectAsState()
                var pickedModel by remember { mutableStateOf<ModelChoice?>(null) }
                var pickingModel by remember { mutableStateOf(false) }
                val activeModel = pickedModel ?: defaultAssistModel ?: defaultChatModel
                androidx.compose.runtime.LaunchedEffect(Unit) {
                    val pkg = screen.await()?.lineSequence()?.firstOrNull()?.removePrefix("App: ") ?: return@LaunchedEffect
                    app = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrNull()
                }
                if (pickingModel) {
                    ModelSheet(activeModel, "Assistant model", { pickingModel = false }) {
                        pickingModel = false
                        pickedModel = it
                        agent.prewarm(it)
                    }
                }
                Box(
                    Modifier.fillMaxSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
                        .clickable(remember { MutableInteractionSource() }, null, onClick = ::finish),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Surface(
                        Modifier.widthIn(max = 600.dp).fillMaxWidth().clickable(remember { MutableInteractionSource() }, null) {},
                        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Column(Modifier.navigationBarsPadding().imePadding().padding(horizontal = 24.dp, vertical = 16.dp)) {
                            Text(
                                app?.let { "Viewing $it" } ?: "Helm", style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.tertiary, modifier = Modifier.padding(bottom = 12.dp),
                            )
                            Composer(
                                host,
                                Drafts.SHEET,
                                "What do you want done?",
                                listenAtOnce = true,
                                model = activeModel.label,
                                onModel = { pickingModel = true },
                            ) { d, _ ->
                                lifecycleScope.launch {
                                    val id = agent.send(null, d.text.trim(), screen.await(), d.files, model = activeModel)
                                    startActivity(MainActivity.intent(this@AssistActivity, id))
                                    finish()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        if (isFinishing) agent.drafts.drop(Drafts.SHEET)
        super.onDestroy()
    }
}
