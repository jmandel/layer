package dev.mandel.layer.pods.ui

import android.app.SearchManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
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
import dev.mandel.layer.client.LayerSession
import dev.mandel.layer.pods.BuildConfig
import dev.mandel.layer.pods.model.PlayTarget
import dev.mandel.layer.pods.model.PodsController
import dev.mandel.layer.pods.widget.PodsShortcuts
import java.io.File
import java.util.concurrent.Executors

/**
 * The one activity. Opens to Home; launcher shortcuts and widgets arrive here
 * with [PlayTarget.ACTION_PLAY_TARGET] (play at once, stay on Home with the
 * mini-player), and podcast:// links subscribe.
 */
class MainActivity : ComponentActivity() {
    val vm: UiModel by viewModels()
    lateinit var controller: PodsController
        private set
    private var session: LayerSession? = null
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private val pickOpml = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importFile(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        controller = PodsController.from(this)
        session = runCatching { controller.attachSession(this) }.getOrNull()?.also { lifecycle.addObserver(it) }
        if (savedInstanceState == null) handle(intent)
        debugImport()
        setContent { PodsTheme { PodsRoot(this) } }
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
            Intent.ACTION_VIEW -> intent.data?.let { subscribeLink(it) }
        }
    }

    /** podcast://host/feed, pcast://…, itpc://… → https://host/feed. */
    private fun subscribeLink(uri: Uri) {
        val raw = uri.toString()
        val rest = raw.substringAfter("://", "")
        val url = when {
            rest.startsWith("http://") || rest.startsWith("https://") -> rest
            rest.isNotBlank() -> "https://$rest"
            else -> return
        }
        subscribe(url)
    }

    fun subscribe(url: String) {
        vm.snack = Snack("Adding $url…")
        controller.subscribeUrl(url.trim()) { r ->
            main.post { vm.snack = Snack(r.fold({ "Added ${it.title}" }, { "Couldn't add: ${it.message}" })) }
        }
    }

    fun startOpmlImport() = runCatching {
        pickOpml.launch(arrayOf("text/x-opml", "text/xml", "application/xml", "text/plain", "text/tab-separated-values", "*/*"))
    }.onFailure { vm.snack = Snack("No file picker available") }

    private fun importFile(uri: Uri) = io.execute {
        val text = runCatching { contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() } }
            .getOrElse { e -> main.post { vm.snack = Snack("Couldn't read that file: ${e.message}") }; return@execute }
        importText(text)
    }

    private fun importText(text: String) {
        val done: (Result<Int>) -> Unit = { r ->
            main.post { vm.snack = Snack(r.fold({ n -> if (n == 1) "Added 1 show" else "Added $n shows" }, { "Import failed: ${it.message}" })) }
        }
        // OPML is XML; a feeds.tsv (title<TAB>url…) is the other accepted shape.
        if (text.trimStart().startsWith("<")) controller.importOpml(text, done) else controller.importFeedsTsv(text, done)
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
     * Debug builds: a feeds file pushed to `files/import-feeds.{tsv,opml}`
     * (adb push + run-as cp) is imported once, for emulator testing without Layer.
     */
    private fun debugImport() {
        if (!BuildConfig.DEBUG) return
        io.execute {
            for (name in listOf("import-feeds.tsv", "import-feeds.opml")) {
                val f = File(filesDir, name)
                if (!f.exists()) continue
                val text = runCatching { f.readText() }.getOrNull() ?: continue
                f.delete()
                importText(text)
            }
        }
    }
}
