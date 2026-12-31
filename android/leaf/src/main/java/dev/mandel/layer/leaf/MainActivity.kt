package dev.mandel.layer.leaf

import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import dev.mandel.layer.client.LayerSession
import dev.mandel.layer.client.feedback.ShakeFeedback
import dev.mandel.layer.leaf.sync.Mode
import dev.mandel.layer.leaf.db.collections
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import androidx.fragment.app.FragmentActivity
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import dev.mandel.layer.design.LayerTheme
import dev.mandel.layer.leaf.reader.Brightness
import dev.mandel.layer.leaf.ui.Root

class MainActivity : FragmentActivity() {
    val controller get() = (application as LeafApp).controller
    var incoming by mutableStateOf<List<Uri>>(emptyList())
    private var session: LayerSession? = null
    var volume: ((Int) -> Unit)? = null
    internal val brightness by lazy { Brightness(window) }
    private val held = mutableSetOf<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        // Publication-backed fragments cannot be restored before asynchronous file opening.
        super.onCreate(null)
        enableEdgeToEdge()
        ShakeFeedback.attach(
            activity = this,
            appName = "Leaf",
            screenProvider = ::feedbackScreen,
            stateProvider = ::feedbackState,
            includeLogs = false,
        )
        if (savedInstanceState == null) receive(intent)
        setContent {
            val mode by controller.sync.mode.collectAsState()
            DisposableEffect(mode) {
                if (mode == Mode.Connected) {
                    session = LayerSession(this@MainActivity, collections) { controller.sync.refresh() }
                    lifecycle.addObserver(session!!)
                }
                onDispose {
                    session?.let { it.onPause(this@MainActivity); lifecycle.removeObserver(it) }
                    session = null
                }
            }
            val layout by remember { WindowInfoTracker.getOrCreate(this).windowLayoutInfo(this) }
                .collectAsState(null)
            val fold = layout?.displayFeatures?.filterIsInstance<FoldingFeature>()?.firstOrNull {
                it.isSeparating || it.state == FoldingFeature.State.HALF_OPENED ||
                    it.occlusionType == FoldingFeature.OcclusionType.FULL
            }
            LayerTheme { Root(this, controller, fold, savedInstanceState?.getString("book")) }
        }
    }

    private fun feedbackScreen(): String = when {
        controller.opened.value?.parked == false -> "reading"
        // Catalogs owns the non-reader back handler except while opening a book.
        controller.opening.value == null && onBackPressedDispatcher.hasEnabledCallbacks() -> "catalog"
        else -> "library"
    }

    private fun feedbackState(): Map<String, String> = buildMap {
        put("screen", feedbackScreen())
        val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        put("theme", if (dark) "dark" else "light")
        controller.opened.value?.takeUnless { it.parked }?.let { open ->
            when (open.item.format) {
                "EPUB" -> put("format", "epub")
                "PDF" -> put("format", "pdf")
            }
            val palette = controller.readingPreferences.getInt("palette", if (dark) 2 else 0)
            listOf("paper", "sepia", "dark", "amoled").getOrNull(palette)?.let { put("palette", it) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("book", controller.opened.value?.takeUnless { it.parked }?.item?.id)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        brightness.restore()
        super.onPause()
    }

    override fun onStop() {
        // A paused window can still be visible and take touches in split screen.
        brightness.restore()
        controller.flushPlace()
        controller.releaseParked()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        controller.sync.resume()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        super.dispatchTouchEvent(event).also { session?.active() }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    @Suppress("DEPRECATION")
    private fun receive(intent: Intent) {
        if (intent.action !in listOf(Intent.ACTION_SEND, Intent.ACTION_VIEW, Intent.ACTION_SEND_MULTIPLE)) return
        incoming = runCatching {
            buildList {
                intent.data?.let(::add)
                if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
                    addAll(intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty())
                } else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let(::add)
                intent.clipData?.let { clip -> repeat(clip.itemCount) { clip.getItemAt(it).uri?.let(::add) } }
            }.distinct().filter { it.scheme == "content" }
        }.getOrDefault(emptyList())
        if (incoming.isEmpty()) controller.message("Choose an EPUB or PDF from Files.")
    }

    var keyboard: ((Int) -> Unit)? = null

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val action = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_UP -> volume
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN -> keyboard
            else -> null
        }
        if (action == null || !hasWindowFocus()) return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0) {
            session?.active()
            held.add(keyCode)
            action(if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_PAGE_UP) -1 else 1)
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        held.remove(keyCode) || super.onKeyUp(keyCode, event)
}
