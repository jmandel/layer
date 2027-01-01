@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, org.readium.r2.shared.ExperimentalReadiumApi::class, org.readium.r2.shared.InternalReadiumApi::class)

package dev.mandel.layer.leaf.reader

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.LruCache
import android.os.Bundle
import android.view.ActionMode
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerTheme
import dev.mandel.layer.leaf.core.Boundary
import dev.mandel.layer.leaf.core.Passage
import dev.mandel.layer.leaf.core.inks
import dev.mandel.layer.leaf.core.Spreads
import dev.mandel.layer.leaf.core.pageTurn
import dev.mandel.layer.leaf.core.selectWords
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.readium.r2.navigator.SimpleOverflow
import org.readium.r2.navigator.pdf.*
import org.readium.r2.navigator.preferences.*
import org.readium.r2.navigator.util.SingleFragmentFactory
import org.readium.r2.shared.publication.Metadata
import org.readium.r2.shared.publication.Publication

data class PdfLayout(val paired: Boolean = false, val fitWidth: Boolean = false, val gap: Int = 16) :
    Configurable.Settings, Configurable.Preferences<PdfLayout> {
    override fun plus(other: PdfLayout) = other
}

class PdfEditor(override var preferences: PdfLayout) : PreferencesEditor<PdfLayout> {
    override fun clear() { preferences = PdfLayout() }
}

data class Ink(val range: Passage, val color: Int, val id: String?)

// Charge at least a sixth of the budget for small pages, and actual bytes
// for large ones. Evicted bitmaps may still be on screen, so never recycle them.
internal class PdfBitmaps(
    private val limit: Int = minOf(Runtime.getRuntime().maxMemory() / 4, 64L * 1024 * 1024).toInt(),
    private val render: (Int, Int) -> Bitmap,
) {
    private val pages = object : LruCache<Pair<Int, Int>, Bitmap>(limit) {
        override fun sizeOf(key: Pair<Int, Int>, value: Bitmap) =
            maxOf(value.allocationByteCount, limit / 6)
    }

    fun cached(index: Int, size: Int) = pages[index to size]

    // Single-flight on IO only. A visible page can join an in-flight prefetch.
    @Synchronized fun load(index: Int, size: Int) = cached(index, size)
        ?: render(index, size).also { pages.put(index to size, it) }
}

class PdfEngine(val file: PdfFile) : PdfEngineProvider<PdfLayout, PdfLayout, PdfEditor> {
    internal val bitmaps = PdfBitmaps(render = file::render)
    var marks by mutableStateOf(listOf<Ink>())
    internal var select: suspend (SelectionAction, Passage, Boundary?) -> Unit = { _, _, _ -> }
    var activate: (String) -> Unit = {}
    var tap: (Float) -> Unit = {}
    override fun createEmptyPreferences() = PdfLayout()
    override fun createPreferenceEditor(publication: Publication, initialPreferences: PdfLayout) = PdfEditor(initialPreferences)
    override fun computeSettings(metadata: Metadata, preferences: PdfLayout) = preferences
    override fun computeOverflow(settings: PdfLayout) = SimpleOverflow(ReadingProgression.LTR, false, Axis.HORIZONTAL)
    override fun createDocumentFragmentFactory(input: PdfDocumentFragmentInput<PdfLayout>) =
        SingleFragmentFactory(PdfPages::class.java) { PdfPages(this, input.pageIndex, input.settings) }
}

class PdfPages(private val engine: PdfEngine, initial: Int, layout: PdfLayout) : PdfDocumentFragment<PdfLayout>() {
    private var settings by mutableStateOf(layout)
    override val pageIndex = MutableStateFlow(initial.coerceIn(0, engine.file.pageCount - 1))
    override fun applySettings(settings: PdfLayout) { this.settings = settings }
    override fun goToPageIndex(index: Int, animated: Boolean): Boolean {
        if (index !in 0 until engine.file.pageCount) return false
        pageIndex.value = index
        return true
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?) =
        ComposeView(requireContext()).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { LayerTheme { key(settings) { Pages() } } }
        }

    @Composable private fun Pages() {
        val groups = Spreads(engine.file.pageCount, settings.paired)
        val current by pageIndex.collectAsState()
        val pager = rememberPagerState(groups.group(current)) { groups.count }
        LaunchedEffect(current) {
            if (pager.currentPage != groups.group(current)) pager.scrollToPage(groups.group(current))
        }
        LaunchedEffect(pager) {
            snapshotFlow { pager.settledPage }.collect { number ->
                if (pageIndex.value !in groups.indices(number)) pageIndex.value = number * groups.step
            }
        }
        HorizontalPager(pager, Modifier.fillMaxSize()) { group ->
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(settings.gap.dp)) {
                groups.indices(group).forEach { index ->
                    Box(Modifier.weight(1f).fillMaxHeight().clipToBounds(), contentAlignment = Alignment.Center) {
                        Page(engine, index, settings, group == pager.settledPage) { pageIndex.value = index }
                    }
                }
                if (settings.paired && groups.indices(group).count() == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

// Edge turns and menu taps act on release. A second center tap restores the
// previous chrome state and toggles zoom without delaying the first tap.
internal suspend fun PointerInputScope.pdfTaps(
    tap: (Offset) -> Boolean,
    doubleTap: () -> Unit,
) {
    var previous: PointerInputChange? = null
    awaitEachGesture {
        val down = awaitFirstDown()
        down.consume()
        val last = previous
        previous = null
        val up = waitForUpOrCancellation() ?: return@awaitEachGesture
        up.consume()
        if (!tap(up.position)) return@awaitEachGesture
        if (last != null && down.uptimeMillis - last.uptimeMillis in
            viewConfiguration.doubleTapMinTimeMillis..viewConfiguration.doubleTapTimeoutMillis &&
            (up.position - last.position).getDistance() <= 4 * viewConfiguration.touchSlop) {
            doubleTap()
        } else previous = up
    }
}

// Capture the range and verify it against the same PDFium text read, even on the right leaf.
internal class PdfSelection(val passage: Passage, raw: String, private val bounds: Rect) {
    private val cut = Boundary.pdf(passage.page, raw, passage)

    fun menu(scope: CoroutineScope, select: suspend (SelectionAction, Passage, Boundary?) -> Unit, dismiss: () -> Unit) =
        SelectionMenu(scope, bounds, dismiss) { action ->
            select(action, passage, if (action == SelectionAction.Ask) cut else null)
        }
}

private suspend fun <T> background(block: () -> T) = withContext(Dispatchers.IO) { runCatching(block).getOrNull() }

@Composable private fun Page(engine: PdfEngine, index: Int, layout: PdfLayout, active: Boolean, focus: () -> Unit) {
    val file = engine.file
    val scope = rememberCoroutineScope()
    val pixels = if (layout.paired) 1600 else 2400
    val cache = engine.bitmaps
    var failed by remember(index, pixels) { mutableStateOf(false) }
    val image by produceState(remember(index, pixels) { cache.cached(index, pixels) }, index, pixels) {
        if (value == null) value = background { cache.load(index, pixels) }
        failed = value == null
    }
    if (failed) { Text("Couldn’t display page ${index + 1}"); return }
    val bitmap = image ?: return
    LaunchedEffect(bitmap, active) {
        if (!active) return@LaunchedEffect
        val step = if (layout.paired) 2 else 1
        for (next in listOf(index + step, index - step)) {
            if (next in 0 until file.pageCount && cache.cached(next, pixels) == null)
                background { cache.load(next, pixels) }
        }
    }
    val view = LocalView.current
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var selection by remember(index, active, bitmap) { mutableStateOf<PdfSelection?>(null) }
    selection?.let { hit ->
        DisposableEffect(hit, view) {
            val menu = hit.menu(scope, engine.select) { if (selection === hit) selection = null }
            val mode = view.startActionMode(menu, ActionMode.TYPE_FLOATING)
            if (mode == null) selection = null
            onDispose { mode?.finish() }
        }
    }
    val marks = remember(engine.marks, index, selection) {
        val saved = engine.marks.filter { it.range.page == index }
        selection?.let { saved + Ink(it.passage, inks[0].second, null) } ?: saved
    }
    val boxes by produceState(emptyList<Pair<Rect, Ink>>(), marks, bitmap) {
        if (marks.isEmpty()) {
            value = emptyList()
            return@produceState
        }
        value = background {
            file.page(index) { page ->
                page.openTextPage().use { text ->
                    val raw = text.textPageGetText(0, text.textPageCountChars()).orEmpty()
                    marks.filter { it.range.matches(raw) }.flatMap { ink ->
                        val range = ink.range
                        List(text.textPageCountRects(range.start, range.end - range.start)) { i ->
                            text.textPageGetRect(i)?.let {
                                page.mapRectToDevice(0, 0, bitmap.width, bitmap.height, 0, it).apply { sort() } to ink
                            }
                        }.filterNotNull()
                    }
                }
            }
        }.orEmpty()
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val ratio = bitmap.width.toFloat() / bitmap.height
        val fit = (constraints.maxWidth.toFloat() / constraints.maxHeight / ratio).coerceAtLeast(1f)
        val base = if (layout.fitWidth) fit else 1f
        var zoom by remember(base, active) { mutableFloatStateOf(base) }
        var pan by remember(base, active) { mutableStateOf(Offset.Zero) }
        val transform = rememberTransformableState { factor, offset, _ ->
            selection = null
            zoom = (zoom * factor).coerceIn(1f, maxOf(base, 5f))
            val x = constraints.maxWidth * (zoom / fit - 1).coerceAtLeast(0f) / 2
            val y = constraints.maxHeight * (zoom * minOf(1f, constraints.maxWidth.toFloat() / constraints.maxHeight / ratio) - 1).coerceAtLeast(0f) / 2
            pan = Offset((pan.x + offset.x).coerceIn(-x, x), (pan.y + offset.y).coerceIn(-y, y))
        }
        Image(remember(bitmap) { bitmap.asImageBitmap() }, "Page ${index + 1}", Modifier.aspectRatio(ratio)
            .graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y }
            .onGloballyPositioned { coordinates = it }
            .transformable(transform, canPan = { zoom > 1f })
            .pointerInput(active, boxes, base, bitmap, layout.paired, index) {
                pdfTaps(tap = { point ->
                    if (selection != null) {
                        selection = null
                        return@pdfTaps false
                    }
                    focus()
                    val x = (point.x * bitmap.width / size.width).toInt()
                    val y = (point.y * bitmap.height / size.height).toInt()
                    val hit = boxes.firstOrNull { (rect, ink) -> ink.id != null && rect.contains(x,y) }
                    if (hit != null) {
                        engine.activate(hit.second.id!!)
                        return@pdfTaps false
                    }
                    val count = if (layout.paired) 2 else 1
                    val fraction = if (zoom > 1f) .5f else (point.x / size.width + index % count) / count
                    engine.tap(fraction)
                    pageTurn(fraction, rtl = false) == 0
                }, doubleTap = {
                    zoom = if (zoom > 1f) 1f else 2f
                    pan = Offset.Zero
                })
            }
            .pointerInput(active, index) {
                var first = Offset.Zero
                var last = Offset.Zero
                detectDragGesturesAfterLongPress(
                    onDragStart = {
                        selection = null
                        first = it
                        last = it
                        focus()
                    },
                    onDragEnd = {
                        val w = size.width
                        val h = size.height
                        val start = first
                        val end = last
                        val coords = coordinates?.takeIf { it.isAttached } ?: return@detectDragGesturesAfterLongPress
                        val a = coords.localToRoot(start)
                        val b = coords.localToRoot(end)
                        val bounds = Rect(a.x.toInt(), a.y.toInt(), b.x.toInt(), b.y.toInt()).apply {
                            sort()
                            inset(-1, -1)
                        }
                        scope.launch {
                            selection = background {
                                file.page(index) { p ->
                                    p.openTextPage().use { t ->
                                        fun at(pos: Offset): Int {
                                            val pt = p.mapDeviceCoordsToPage(0, 0, w, h, 0, pos.x.toInt(), pos.y.toInt())
                                            return t.textPageGetCharIndexAtPos(pt.x.toDouble(), pt.y.toDouble(), 8.0, 8.0)
                                        }
                                        val count = t.textPageCountChars()
                                        val raw = t.textPageGetText(0, count).orEmpty()
                                        if (count != raw.length) null else selectWords(index, raw, at(start), at(end))?.let {
                                            PdfSelection(it, raw, bounds)
                                        }
                                    }
                                }
                            }
                        }
                    }) { change, _ -> last = change.position; change.consume() }
            }
            .drawWithContent {
                drawContent()
                val dx = size.width / bitmap.width
                val dy = size.height / bitmap.height
                for ((rect, ink) in boxes) drawRect(Color(ink.color).copy(alpha = .4f),
                    Offset(rect.left * dx, rect.top * dy), Size(rect.width() * dx, rect.height() * dy))
            })
    }
}
