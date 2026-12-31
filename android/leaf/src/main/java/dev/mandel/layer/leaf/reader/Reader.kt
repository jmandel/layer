@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf.reader

import android.graphics.Rect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentContainerView
import dev.mandel.layer.leaf.R
import dev.mandel.layer.leaf.core.pageTurn
import dev.mandel.layer.leaf.core.Boundary
import dev.mandel.layer.leaf.margin.boundary
import dev.mandel.layer.leaf.core.Spreads
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import org.readium.r2.navigator.*
import org.readium.r2.navigator.epub.*
import org.readium.r2.navigator.epub.css.Length
import org.readium.r2.navigator.epub.css.RsProperties
import org.readium.r2.navigator.input.InputListener
import org.readium.r2.navigator.input.TapEvent
import org.readium.r2.navigator.pdf.PdfNavigatorFactory
import org.readium.r2.navigator.pdf.PdfNavigatorFragment
import org.readium.r2.navigator.preferences.*
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.services.positions
import org.readium.r2.shared.util.AbsoluteUrl

class Reader(val book: OpenBook, val positions: List<Locator>, initial: Locator?) {
    val pub = book.publication
    val pdf = book.pdf?.let(::PdfEngine)
    var location by mutableStateOf(initial ?: positions.first())
    // Only accepted turns and jumps replace the anchor used after physical layout changes.
    var place by mutableStateOf(location)
    var navigator by mutableStateOf<OverflowableNavigator?>(null)
    var paired = false
    internal var viewport = Viewport.Full
    var chrome by mutableStateOf(false)
    internal var image by mutableStateOf<ImageHit?>(null)
    internal var selected: suspend (SelectionAction, Target, suspend () -> Boundary?) -> Unit = { _, _, _ -> }
    var moved: (Locator) -> Unit = {}
    var external: (String) -> Unit = {}
    var markTapped: (String) -> Unit = {}
    internal var slides: () -> Boolean = { false }

    // Only navigation after a real gesture can publish a new place. Loading and reflow
    // can emit arbitrarily late locator events, including on slow WebView starts.
    var userNavigation = false
    var jumpId by mutableIntStateOf(0)
        private set

    fun relocate(target: Locator) {
        userNavigation = false
        location = target
        val nav = navigator ?: return
        // Readium 3.1.1 can access a detached child viewLifecycleOwner during
        // a cover-to-chapter jump. Only replace the pager if it rejected the jump.
        val moved = try {
            nav.go(target)
        } catch (e: IllegalStateException) {
            if (nav !is EpubNavigatorFragment) throw e
            false
        }
        if (!moved) jumpId++
    }

    fun turn(delta: Int) {
        if (image != null) return
        userNavigation = true
        val nav = navigator ?: return
        if (pdf != null) {
            val page = (location.locations.position ?: 1) - 1
            Spreads(positions.size, paired).turn(page, delta)?.let { nav.go(positions[it]) }
        } else if (delta > 0) nav.goForward() else nav.goBackward()
    }

    fun tap(fraction: Float) {
        if (image != null) return
        val delta = pageTurn(fraction, navigator?.overflow?.value?.readingProgression == ReadingProgression.RTL)
        if (delta == 0) chrome = !chrome else turn(delta)
    }
}

suspend fun OpenBook.reader(initial: Locator? = null): Reader {
    val positions = publication.positions()
    require(positions.isNotEmpty())
    return Reader(this, positions, initial?.takeIf { loc -> positions.any { it.href == loc.href } })
}

internal enum class SelectionAction(val label: String) { Copy("Copy"), Highlight("Highlight"), Ask("Ask") }

internal class SelectionMenu(
    private val scope: CoroutineScope,
    private val bounds: Rect? = null,
    private val dismiss: () -> Unit = {},
    private val choose: suspend (SelectionAction) -> Unit,
) : ActionMode.Callback2() {
    private var pending: Job? = null

    override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
        menu.clear()
        for (action in SelectionAction.entries) {
            menu.add(Menu.NONE, action.ordinal + 1, action.ordinal, action.label)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        return true
    }

    override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
        if (bounds != null) outRect.set(bounds) else super.onGetContentRect(mode, view, outRect)
    }

    override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
        val action = SelectionAction.entries.getOrNull(item.itemId - 1) ?: return false
        if (pending?.isActive == true) return true
        // Readium must finish reading the live range before Android closes the toolbar.
        pending = scope.launch {
            try { choose(action) } finally { mode.finish() }
        }
        return true
    }

    override fun onDestroyActionMode(mode: ActionMode) {
        pending?.cancel()
        dismiss()
    }
}

internal fun Reader.epubMenu(
    scope: CoroutineScope,
    read: suspend (EpubNavigatorFragment) -> Locator?,
    verify: suspend (Locator) -> Boundary?,
) = SelectionMenu(scope) { action ->
    val epub = navigator as? EpubNavigatorFragment ?: return@SelectionMenu
    val locator = read(epub) ?: return@SelectionMenu
    if (!currentCoroutineContext().isActive || navigator !== epub) return@SelectionMenu
    try {
        selected(action, Target(locator)) { verify(locator) }
    } finally {
        if (currentCoroutineContext().isActive && navigator === epub) epub.clearSelection()
    }
}

internal fun PdfLayout.epubCss(vertical: Boolean) = RsProperties(
    // Readium scrolls in exact viewport widths. A CSS column gap adds
    // that many pixels of drift per turn. Pad each column instead.
    pageGutter = Length.Px(if (paired) maxOf(22.0, gap / 2.0) else 20.0),
    // The stock CSS user-setting media query excludes portrait at 673 dp.
    overrides = if (paired && !vertical) mapOf(
        "column-count" to "2", "--RS__colWidth" to "auto",
    ) else emptyMap(),
)

enum class Viewport { Full, Tabletop }

@Composable
internal fun Reader.PageHost(activity: FragmentActivity, brightness: Brightness, layout: PdfLayout, prefs: EpubPreferences,
                             start: Locator, viewport: Viewport, modifier: Modifier) {
    val manager = activity.supportFragmentManager
    val scope = rememberCoroutineScope()
    val reader = this
    val frame = remember(activity) {
        val container = FragmentContainerView(activity)
        container.id = R.id.navigator
        container
    }
    AndroidView({ context ->
        val page = if (pdf != null) frame else ImagePress(context).apply {
            addView(frame)
            onImage = { userNavigation = false; image = it }
        }
        BrightnessSlide(context, brightness).apply {
            addView(page)
            enabled = { slides() }
            onSlide = { userNavigation = false }
        }
    }, modifier)
    // Resizing a loaded multi-chapter XHTML resource can jump many columns. Restore
    // the anchor once per mode change, never on intermediate keyboard animation frames.
    DisposableEffect(reader, layout.paired, layout.gap, jumpId, viewport) {
        paired = layout.paired
        reader.viewport = viewport
        val fragment = if (pdf != null) {
            pdf.tap = ::tap
            pdf.activate = { markTapped(it) }
            pdf.select = { action, passage, cut ->
                selected(action, Target(positions[passage.page], passage)) { cut }
            }
            PdfNavigatorFactory(pub, pdf).createFragmentFactory(start, layout)
                .instantiate(activity.classLoader, PdfNavigatorFragment::class.java.name)
        } else {
            val config = EpubNavigatorFragment.Configuration(
                shouldApplyInsetsPadding = false,
                readiumCssRsProperties = layout.epubCss(prefs.verticalText == true),
                selectionActionModeCallback = epubMenu(scope, { it.currentSelection()?.locator }, { boundary(it) }),
            )
            EpubNavigatorFactory(pub).createFragmentFactory(start, initialPreferences = prefs,
                configuration = config, listener = object : EpubNavigatorFragment.Listener {
                    override fun onExternalLinkActivated(url: AbsoluteUrl) = external(url.toString())
                }).instantiate(activity.classLoader, EpubNavigatorFragment::class.java.name)
        }
        if (!manager.isDestroyed) {
            manager.beginTransaction().add(frame, fragment, "reader").commitNowAllowingStateLoss()
            val nav = fragment as OverflowableNavigator
            navigator = nav
            nav.addInputListener(object : InputListener {
                override fun onTap(event: TapEvent): Boolean {
                    tap(event.point.x / frame.width.coerceAtLeast(1))
                    return true
                }
            })
            (nav as? DecorableNavigator)?.addDecorationListener("marks", object : DecorableNavigator.Listener {
                override fun onDecorationActivated(event: DecorableNavigator.OnActivatedEvent): Boolean {
                    markTapped(event.decoration.id)
                    return true
                }
            })
        }
        onDispose {
            navigator = null
            if (!manager.isDestroyed && fragment.isAdded) {
                manager.beginTransaction().remove(fragment).commitNowAllowingStateLoss()
            }
        }
    }
    val nav = navigator
    // Both factories already receive the initial settings.
    var applied by remember(nav) { mutableStateOf(prefs to layout) }
    LaunchedEffect(nav, prefs, layout) {
        if (applied == (prefs to layout)) return@LaunchedEffect
        applied = prefs to layout
        userNavigation = false
        (nav as? EpubNavigatorFragment)?.submitPreferences(prefs)
        @Suppress("UNCHECKED_CAST")
        (nav as? PdfNavigatorFragment<PdfLayout, PdfLayout>)?.submitPreferences(layout)
    }
    LaunchedEffect(nav) {
        nav?.currentLocator?.collect { locator ->
            if (locator != location) {
                location = locator
                moved(locator)
            }
        }
    }
}
