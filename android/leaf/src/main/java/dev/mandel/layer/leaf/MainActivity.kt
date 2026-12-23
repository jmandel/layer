package dev.mandel.layer.leaf

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import dev.mandel.layer.client.LayerSession
import dev.mandel.layer.leaf.sync.Mode
import dev.mandel.layer.leaf.db.collections
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import androidx.fragment.app.FragmentActivity
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import dev.mandel.layer.design.LayerTheme
import dev.mandel.layer.leaf.ui.Root

class MainActivity : FragmentActivity() {
    val controller get() = (application as LeafApp).controller
    var incoming by mutableStateOf<List<Uri>>(emptyList())
    private var session: LayerSession? = null
    var volume: ((Int) -> Unit)? = null
    private val held = mutableSetOf<Int>()

    override fun onCreate(savedInstanceState: Bundle?) {
        // Publication-backed fragments cannot be restored before asynchronous file opening.
        super.onCreate(null)
        enableEdgeToEdge()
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

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("book", controller.opened.value?.item?.id)
        super.onSaveInstanceState(outState)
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

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = event.keyCode
        if (event.action == KeyEvent.ACTION_UP && held.remove(key)) return true
        if (event.action == KeyEvent.ACTION_DOWN && hasWindowFocus() &&
            (key == KeyEvent.KEYCODE_VOLUME_DOWN || key == KeyEvent.KEYCODE_VOLUME_UP)) {
            volume?.let {
                if (event.repeatCount == 0) {
                    session?.active()
                    held.add(key)
                    it(if (key == KeyEvent.KEYCODE_VOLUME_DOWN) 1 else -1)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
