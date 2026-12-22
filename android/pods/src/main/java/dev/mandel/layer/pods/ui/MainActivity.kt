package dev.mandel.layer.pods.ui

import android.Manifest
import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import dev.mandel.layer.client.LayerSession
import dev.mandel.layer.client.feedback.ShakeFeedback
import dev.mandel.layer.pods.BuildConfig
import dev.mandel.layer.pods.model.LibraryExportFormat
import dev.mandel.layer.pods.model.LibraryExportOptions
import dev.mandel.layer.pods.model.PlayTarget
import dev.mandel.layer.pods.model.PodsController
import dev.mandel.layer.pods.widget.PodsShortcuts
import java.io.File
import java.util.concurrent.Executors

/**
 * The one activity. Opens to Home; launcher shortcuts and widgets arrive here
 * with [PlayTarget.ACTION_PLAY_TARGET] (play at once, stay on Home with the
 * mini-player), and podcast:// links open Add show with the address filled in.
 */
class MainActivity : ComponentActivity() {
    val vm: UiModel by viewModels()
    lateinit var controller: PodsController
        private set
    private var session: LayerSession? = null
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private val pickLibrary = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importFile(it) }
    }
    private val saveOpml = registerForActivityResult(ActivityResultContracts.CreateDocument("text/x-opml")) { saveExport(it) }
    private val saveBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { saveExport(it) }
    private val requestNotificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        controller = PodsController.from(this)
        session = runCatching { controller.attachSession(this) }.getOrNull()?.also { lifecycle.addObserver(it) }
        ShakeFeedback.attach(
            activity = this,
            appName = "Pods",
            screenProvider = { vm.currentScreenName },
            stateProvider = { podsDebugState() },
        )
        if (savedInstanceState == null) {
            handle(intent)
            requestNotificationsOnceIfNeeded()
        }
        debugImport()
        setContent { PodsTheme { PodsRoot(this) } }
    }

    /** Ask once on Android 13+ so lock-screen & shade media controls appear cleanly. */
    private fun requestNotificationsOnceIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            return
        }
        val prefs = getSharedPreferences("pods_ui_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("notif_permission_requested", false)) return
        prefs.edit().putBoolean("notif_permission_requested", true).apply()
        runCatching { requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    override fun onResume() {
        super.onResume()
        controller.refreshLayerAvailability()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        session?.active()
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        io.shutdown()
        super.onDestroy()
    }

    private fun handle(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            PlayTarget.ACTION_PLAY_TARGET -> PlayTarget.decode(intent.getStringExtra(PlayTarget.EXTRA_TARGET))?.let {
                controller.play(it)
                if (it is PlayTarget.Latest) PodsShortcuts.reportUsed(this, it.feedId)
            }
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> {
                val query = intent.getStringExtra(SearchManager.QUERY)?.trim().orEmpty()
                controller.play(if (query.isEmpty()) PlayTarget.Resume else PlayTarget.Search(query))
            }
            ACTION_OPEN_EPISODE -> {
                val feedId = intent.getStringExtra(EXTRA_FEED_ID)?.takeIf { it.isNotBlank() }
                val episodeId = intent.getStringExtra(EXTRA_EPISODE_ID)?.takeIf { it.isNotBlank() }
                if (feedId != null && episodeId != null) {
                    vm.overlay = null
                    vm.openEpisode(feedId, episodeId)
                }
            }
            Intent.ACTION_VIEW -> intent.data?.let { openShowLink(it) }
        }
    }

    /** podcast://host/feed, pcast://…, itpc://… → https://host/feed. Any web page can send one, so adding it stays a tap. */
    private fun openShowLink(uri: Uri) {
        val raw = uri.toString()
        val rest = raw.substringAfter("://", "")
        val url = when {
            rest.startsWith("http://") || rest.startsWith("https://") -> rest
            rest.isNotBlank() -> "https://$rest"
            else -> return
        }
        vm.openOverlay(Overlay.AddShow(url))
    }

    /** A Pods backup, OPML or feeds.tsv. Which one is read from the content, since files are rarely labelled right. */
    fun startLibraryImport() = runCatching {
        pickLibrary.launch(arrayOf("application/json", "text/x-opml", "text/xml", "application/xml", "text/plain", "text/tab-separated-values", "*/*"))
    }.onFailure { vm.snack = Snack("No file picker available") }

    private fun importFile(uri: Uri) = io.execute {
        val text = runCatching { contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() } }
            .getOrElse { e -> main.post { vm.snack = Snack("Couldn't read that file: ${e.message}") }; return@execute }
        importText(text)
    }

    private fun importText(text: String) = controller.importLibrary(text) { r ->
        runOnUiThread { vm.snack = Snack(r.fold({ Fmt.importResultMessage(it) }, { "Import failed: ${it.message}" })) }
    }

    /** Prepares the export, then asks where to save it ([saveExport]). The sheet stays up, so cancelling returns to it. */
    fun exportLibrary(options: LibraryExportOptions) {
        if (vm.exporting) return
        vm.exporting = true
        controller.exportLibrary(options) { r ->
            runOnUiThread {
                vm.exporting = false
                r.onSuccess { export ->
                    vm.pendingExport = export
                    val picker = if (export.format == LibraryExportFormat.OPML) saveOpml else saveBackup
                    runCatching { picker.launch(export.suggestedFileName) }.onFailure {
                        vm.pendingExport = null
                        exportDone("No file picker available")
                    }
                }.onFailure { exportDone("Export failed: ${it.message}") }
            }
        }
    }

    private fun saveExport(uri: Uri?) {
        val export = vm.pendingExport
        vm.pendingExport = null
        if (uri == null) return
        // The system closed Pods while the picker was open.
        if (export == null) { exportDone("Export didn't finish · Try again"); return }
        io.execute {
            val r = runCatching { contentResolver.openOutputStream(uri, "wt")!!.use { it.write(export.content.encodeToByteArray()) } }
            runOnUiThread { exportDone(r.fold({ Fmt.exportResultMessage(export) }, { "Couldn't save that file: ${it.message}" })) }
        }
    }

    /** The sheet would cover the snackbar, so it closes first. */
    private fun exportDone(message: String) {
        vm.dismissOverlays()
        vm.snack = Snack(message)
    }

    /** Layer: ask for the shared antennapod.* namespace, then take the user to approve it. */
    fun requestLayer() {
        io.execute {
            if (runCatching { controller.hasLayerAccessNow() }.getOrDefault(false)) {
                controller.triggerLayerSync()
                return@execute
            }
            val r = runCatching { controller.requestLayerAccess() }
            main.post {
                r.onFailure { vm.snack = Snack("Couldn't open Layer") }
                r.onSuccess {
                    try {
                        startActivity(controller.openLayerAccessIntent())
                    } catch (_: ActivityNotFoundException) {
                        vm.snack = Snack("Layer isn't on this phone")
                    } catch (_: Exception) {
                        vm.snack = Snack("Couldn't open Layer")
                    }
                }
            }
        }
    }

    fun openTrash() = runCatching { controller.openLayerTrash(this) }
        .onFailure { vm.snack = Snack("Couldn't open Trash") }

    /**
     * Debug builds: a file pushed to `files/import-feeds.{tsv,opml}` or
     * `files/import-backup.pods.json` (adb push + run-as cp) is imported once, for emulator testing without Layer.
     */
    private fun debugImport() {
        if (!BuildConfig.DEBUG) return
        io.execute {
            for (name in listOf("import-feeds.tsv", "import-feeds.opml", "import-backup.pods.json")) {
                val f = File(filesDir, name)
                if (!f.exists()) continue
                val text = runCatching { f.readText() }.getOrNull() ?: continue
                f.delete()
                importText(text)
            }
        }
    }

    private fun podsDebugState(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out["tab"] = vm.tab.label
        out["split"] = vm.split.toString()
        when (val top = vm.top) {
            is Screen.Show -> out["feed_id"] = top.feedId
            is Screen.EpisodeDetail -> {
                out["feed_id"] = top.feedId
                out["episode_id"] = top.episodeId
            }
            Screen.Home, Screen.Archived -> Unit
        }
        val pb = controller.playbackState.value
        pb.episode?.let { out["play_id"] = it.id }
        out["playing"] = pb.isPlaying.toString()
        out["buffering"] = pb.isBuffering.toString()
        out["loading"] = pb.isLoading.toString()
        if (pb.episode != null) {
            out["pos_ms"] = pb.positionMs.toString()
            out["dur_ms"] = pb.durationMs.toString()
            out["speed"] = pb.speed.toString()
        }
        pb.error?.takeIf { it.isNotBlank() }?.let { out["play_error"] = it }

        val home = controller.homeState.value
        out["layer_mode"] = home.sync.mode.name.lowercase()
        home.sync.error?.takeIf { it.isNotBlank() }?.let { out["layer_error"] = it }
        val ref = home.refresh
        out["refresh"] = if (ref.active) "${ref.completed}/${ref.total}" else "idle(ok=${ref.succeededCount},err=${ref.failedCount})"

        val dl = controller.downloadsState.value
        out["downloads"] = "act=${dl.active.size},q=${dl.queued.size},err=${dl.failed.size}"

        vm.transcriptStatus?.takeIf { it.isNotBlank() }?.let { out["transcript"] = it }
        controller.autoTranscribeBlockedReason.value?.takeIf { it.isNotBlank() }?.let {
            out["auto_transcribe_blocked"] = it
        }
        controller.tasteProfileState.value.lastError?.takeIf { it.isNotBlank() }?.let {
            out["ai_error"] = it
        }
        return out
    }

    companion object {
        const val ACTION_OPEN_EPISODE = "dev.mandel.layer.pods.ACTION_OPEN_EPISODE"
        const val EXTRA_FEED_ID = "feed_id"
        const val EXTRA_EPISODE_ID = "episode_id"
    }
}
