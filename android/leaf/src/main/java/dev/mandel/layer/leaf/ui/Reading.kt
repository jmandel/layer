@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.window.layout.FoldingFeature
import androidx.core.view.WindowCompat
import dev.mandel.layer.design.*
import dev.mandel.layer.leaf.*
import dev.mandel.layer.leaf.R
import dev.mandel.layer.leaf.core.*
import dev.mandel.layer.leaf.db.*
import dev.mandel.layer.leaf.reader.*
import dev.mandel.layer.leaf.reader.Target
import dev.mandel.layer.leaf.margin.boundary
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.*
import org.json.JSONObject
import org.readium.r2.navigator.DecorableNavigator
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.preferences.*
import org.readium.r2.navigator.preferences.Color as InkColor
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.epub.EpubLayout
import org.readium.r2.shared.publication.presentation.presentation

private const val publisherLine = 1.4f

internal data class Look(val palette: Int, val font: String = "Publisher", val size: Float = 1f,
    val margins: Float = 1f, val line: Float = publisherLine, val single: Boolean = false,
    val width: Boolean = false, val hyphens: Boolean = false,
    val alignment: String = "Default") {
    val paper get() = listOf(0xfffdfbf6, 0xfff4e6cb, 0xff1b1d20, 0xff000000)[palette].toInt()
    fun preferences(paired: Boolean): EpubPreferences {
        val family = when (font) {
            "Serif" -> FontFamily.SERIF
            "Sans" -> FontFamily.SANS_SERIF
            else -> null
        }
        val align = when (alignment) {
            "Start" -> TextAlign.START
            "Justify" -> TextAlign.JUSTIFY
            else -> null
        }
        val height = line.takeUnless { it == publisherLine }?.toDouble()
        return EpubPreferences(
            columnCount = if (paired) ColumnCount.TWO else ColumnCount.ONE,
            spread = if (paired) Spread.ALWAYS else Spread.NEVER,
            publisherStyles = family == null && align == null && height == null && !hyphens,
            fontFamily = family, textAlign = align, lineHeight = height, hyphens = hyphens.takeIf { it },
            fontSize = size.toDouble(), pageMargins = margins.toDouble(), scroll = false,
            theme = when (palette) { 0 -> Theme.LIGHT; 1 -> Theme.SEPIA; else -> Theme.DARK },
            backgroundColor = InkColor(paper),
            textColor = InkColor(if (palette >= 2) 0xffdddcd9.toInt() else 0xff28251f.toInt()),
        )
    }
}

@Composable
private fun rememberLook(c: LeafController): MutableState<Look> {
    val initial = Look(if (isSystemInDarkTheme()) 2 else 0)
    val prefs = c.readingPreferences
    val state = remember {
        mutableStateOf(Look(prefs.getInt("palette", initial.palette), prefs.getString("font", null) ?: "Publisher",
            prefs.getFloat("size", 1f), prefs.getFloat("margin", 1f), prefs.getFloat("line", publisherLine),
            prefs.getBoolean("single", false), prefs.getBoolean("width", false),
            prefs.getBoolean("hyphens", false), prefs.getString("alignment", null) ?: "Default"))
    }
    LaunchedEffect(Unit) {
        snapshotFlow { state.value }.collect { look ->
            prefs.edit().putInt("palette", look.palette).putString("font", look.font).putFloat("size", look.size)
                .putFloat("margin", look.margins).putFloat("line", look.line).putBoolean("single", look.single)
                .putBoolean("width", look.width).putBoolean("hyphens", look.hyphens).putString("alignment", look.alignment).apply()
        }
    }
    return state
}

private enum class Panel { Contents, Search, Appearance, Mark, Margin }

@Composable
fun Reading(activity: MainActivity, c: LeafController, current: Open, fold: FoldingFeature?) {
    var look by rememberLook(c)
    val hit = current.reader.image
    val paper = Color(look.paper)
    val dark = look.palette >= 2
    val darkBars = dark || hit != null
    if (!current.parked) DisposableEffect(darkBars) {
        val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        val status = bars.isAppearanceLightStatusBars
        val navigation = bars.isAppearanceLightNavigationBars
        bars.isAppearanceLightStatusBars = !darkBars
        bars.isAppearanceLightNavigationBars = !darkBars
        onDispose {
            bars.isAppearanceLightStatusBars = status
            bars.isAppearanceLightNavigationBars = navigation
        }
    }
    Box(Modifier.fillMaxSize().layout { child, constraints ->
        val page = child.measure(constraints)
        layout(page.width, page.height) { if (!current.parked) page.place(0, 0) }
    }) {
        LayerTheme(dark = dark) {
            Surface(Modifier.fillMaxSize(), color = paper) {
                Box(Modifier.windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))) {
                    ReadingSurface(activity, c, current, fold, look) { look = it }
                }
            }
        }
        if (hit != null) key(hit) {
            Lightbox(hit.alt, paper, dark, { current.reader.image = null }) { current.reader.pub.image(hit) }
        }
    }
}

@Composable
private fun ReadingSurface(activity: MainActivity, c: LeafController, current: Open, fold: FoldingFeature?,
                           look: Look, updateLook: (Look) -> Unit) {
    val r = current.reader
    val scope = rememberCoroutineScope()
    val marks by c.marks.collectAsState()
    var panel by remember { mutableStateOf<Panel?>(null) }
    var cut by remember { mutableStateOf<Boundary?>(null) }
    var chosen by remember { mutableStateOf<Target?>(null) }
    var origin by remember { mutableStateOf<Locator?>(null) }
    var preview by remember { mutableStateOf<Target?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var hits by remember { mutableStateOf(listOf<Target>()) }
    var external by remember { mutableStateOf<String?>(null) }

    val touch = rememberTouchExploration()
    val entries by produceState<List<Target>>(emptyList(), marks) {
        value = withContext(Dispatchers.Default) { marks.mapNotNull(r::target) }
    }
    val nav = r.navigator
    val loc = r.location
    val all by c.books.collectAsState()
    val places = remember(all) { all?.find { it.id == current.item.id }?.places.orEmpty() }
    val others = places.filter { it.writer != c.db.writer && !current.clock.dominates(it.vector) &&
        current.clock != it.vector && it.value != loc.toJSON().toString() }
    var dismissed by remember { mutableStateOf<List<Branch>>(emptyList()) }
    if (!current.parked && others.isNotEmpty() && dismissed != others && nav != null && origin == null && panel == null) {
        Sheet("Another reading place", { dismissed = others }) {
            Text("Choose a place to continue across devices.")
            for (other in others) {
                val target = runCatching { Locator.fromJSON(JSONObject(other.value)) }.getOrNull() ?: continue
                if (r.positions.none { it.href == target.href }) continue
                Text("${target.title ?: "Position ${target.locations.position ?: 1}"} · ${(other.progress * 100).toInt()}%")
                Text("${other.writer.take(6)} · ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(other.time))}")
                Button({
                    r.place = target
                    r.relocate(target)
                    dismissed = others
                    c.save(current, target, places)
                }) { Text("Use other place") }
            }
            TextButton({ dismissed = others; c.save(current, r.place, places) }) { Text("Continue here") }
        }
    }
    val page = (loc.locations.position ?: 1) - 1
    fun show(next: Panel?, target: Target? = null) {
        chosen = target
        panel = next
        r.chrome = false
    }
    fun tool(next: Panel) {
        if (next != Panel.Margin) { show(next); return }
        if (origin != null) return
        scope.launch {
            val boundary = runCatching { r.boundary() }.getOrNull()
            if (boundary == null || r.location != loc || origin != null) {
                c.message("Couldn’t verify this place. Select text to ask.")
            } else {
                cut = boundary
                show(Panel.Margin, Target(loc))
            }
        }
    }
    fun jump(to: Target) {
        origin = origin ?: r.place
        preview = to
        show(null)
        r.relocate(to.locator)
    }
    fun finishPreview(stay: Boolean) {
        if (stay) {
            val accepted = if (r.userNavigation) loc else preview?.locator ?: loc
            r.place = accepted
            c.save(current, accepted)
        } else origin?.let(r::relocate)
        r.userNavigation = false
        preview = null
        origin = null
    }
    fun back() {
        when {
            panel != null -> show(null)
            origin != null -> finishPreview(false)
            r.chrome -> r.chrome = false
            else -> c.close(keepPage = true)
        }
    }
    BackHandler(enabled = !current.parked && r.image == null) { back() }
    SideEffect {
        r.moved = {
            if (!current.parked && origin == null && panel == null && r.userNavigation) {
                r.place = it
                c.save(current, it)
            }
        }
        r.external = { if (it.startsWith("https://") || it.startsWith("http://")) external = it }
        r.markTapped = { id -> entries.find { it.mark?.id == id }?.let { show(Panel.Mark, it) } }
        r.selected = { action, target, boundary ->
            when (action) {
                SelectionAction.Copy -> copyPassage(activity, c, target.quote)
                SelectionAction.Highlight -> show(Panel.Mark, target)
                SelectionAction.Ask -> when {
                    origin != null -> c.message("Choose Read here before asking about a preview.")
                    boundary == null || boundary.selection.isBlank() || boundary.selection.trim() != target.quote.trim() ->
                        c.message("Couldn’t verify the passage. Select it again to ask.")
                    else -> {
                        cut = boundary
                        show(Panel.Margin, target)
                    }
                }
            }
        }
    }
    val volume = !current.parked && c.volumeTurns && !touch && panel == null && origin == null && !r.chrome
    if (!current.parked) DisposableEffect(panel, volume, origin) {
        activity.volume = if (volume) r::turn else null
        activity.keyboard = if (panel == null && origin == null) r::turn else null
        onDispose { activity.volume = null; activity.keyboard = null }
    }
    val marked = remember<List<Target>>(entries) { entries.filter { it.mark?.ink in inks.indices && it.quote.isNotBlank() } }
    LaunchedEffect(marked, nav) {
        (nav as? DecorableNavigator)?.applyDecorations(marked.map {
            it.decoration(it.mark!!.id, inks[it.mark.ink].second)
        }, "marks")
    }
    LaunchedEffect(preview, nav, chosen, marked) {
        val temporary = listOfNotNull(preview?.takeIf { it.quote.isNotBlank() }, chosen?.takeIf { it.mark == null && it.quote.isNotBlank() })
        (nav as? DecorableNavigator)?.applyDecorations(temporary.mapIndexed { i, target ->
            target.decoration("hit$i", inks[0].second)
        }, "search")
        r.pdf?.marks = (marked + temporary).mapNotNull { entry ->
            entry.passage?.let { Ink(it, inks[entry.mark?.ink ?: 0].second, entry.mark?.id) }
        }
    }
    val toc by produceState(listOf<Target>(), r) { value = withContext(Dispatchers.Default) { r.contents() } }
    val density = LocalDensity.current
    var offset by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(look.paper))
        .onGloballyPositioned { offset = it.boundsInWindow().topLeft }) {
        val hinge = fold?.let { feature ->
            val vertical = feature.orientation == FoldingFeature.Orientation.VERTICAL
            val bounds = feature.bounds
            val start = if (vertical) bounds.left - offset.x else bounds.top - offset.y
            val end = if (vertical) bounds.right - offset.x else bounds.bottom - offset.y
            Hinge(vertical, (start / density.density).toInt(), (end / density.density).toInt())
        }
        val plan = layout(maxWidth.value.toInt(), maxHeight.value.toInt(), density.fontScale, hinge, look.single)
        val split = plan.split.dp
        val half = plan.gap.dp / 2
        val tools = panel != null || plan.table || (hinge != null && !plan.spread)
        val side = tools && plan.side
        val bottom = tools && !side
        val right = side && hinge != null && split < maxWidth / 2
        val pageWidth = if (side) ((if (right) maxWidth - split else split) - half).coerceAtLeast(1.dp) else maxWidth
        val pageX = if (right) split + half else 0.dp
        val overlay = bottom && !plan.table && panel != Panel.Mark && panel != Panel.Margin
        val pageHeight = when {
            plan.table -> (split - half).coerceAtLeast(1.dp)
            bottom && !overlay -> maxHeight * .43f
            else -> maxHeight
        }
        val paired = plan.spread && !tools
        val arrangement = PdfLayout(paired, look.width, plan.gap)
        // Folded navigation and appearance sheets float above the page.
        LaunchedEffect(arrangement, pageWidth, pageHeight, look) {
            r.userNavigation = false
        }
        val anchor = preview?.locator ?: chosen?.takeIf { it.mark == null }?.locator ?: r.place
        val viewport = if (tools && !overlay) Viewport.Panel else Viewport.Full
        r.PageHost(activity, arrangement, look.preferences(paired), anchor, viewport,
            Modifier.absoluteOffset(x = pageX).size(pageWidth, pageHeight).background(Color(look.paper))
            .pointerInput(panel, origin) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                        if (event.changes.any { it.pressed && !it.previousPressed })
                            r.userNavigation = panel == null
                    }
                }
            })
        if (overlay || panel == Panel.Margin || panel == Panel.Mark) {
            // Freeze the live anchor while reviewing excerpts or editing the selected passage.
            Box(Modifier.absoluteOffset(x = pageX).size(pageWidth, pageHeight).pointerInput(Unit) {
                awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
            })
        }
        // Draw the controls once behind the opaque page during book opening. This
        // primes HWUI's glyph and shader caches before the first center tap.
        var opening by remember { mutableStateOf(true) }
        LaunchedEffect(Unit) { withFrameNanos { opening = false } }
        if (panel == null) {
            // Read visibility only during placement. Hidden bars stay measured but
            // unplaced, so a tap neither recomposes nor resizes the navigator.
            Box(Modifier.absoluteOffset(x = pageX).size(pageWidth, pageHeight).layout { child, constraints ->
                val bars = child.measure(constraints)
                layout(bars.width, bars.height) {
                    if (r.chrome || touch || preview != null) bars.place(0, 0)
                    else if (opening) bars.place(0, 0, zIndex = -1f)
                }
            }) {
                Surface(Modifier.align(Alignment.TopCenter).statusBarsPadding()) {
                    LayerTopBar(current.item.title, 16.dp, leadingIcon = LayerIcons.Back, leadingDescription = "Library", onLeadingClick = { c.close(keepPage = origin == null) }, trailing = {
                        val place = if (preview != null && r.userNavigation) loc else preview?.locator ?: r.place
                        val saved = entries.any { it.bookmarks(place) }
                        LayerIconButton(
                            if (saved) R.drawable.ic_leaf_bookmark_filled else R.drawable.ic_leaf_bookmark,
                            if (saved) "Remove bookmark" else "Add bookmark",
                            { c.toggleBookmark(current, place) },
                            tint = if (saved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    })
                }
                Surface(Modifier.align(Alignment.BottomCenter).navigationBarsPadding()) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        if (origin != null) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                TextButton({ finishPreview(false) }) { Text("Return") }
                                TextButton({ finishPreview(true) }) { Text("Read here") }
                                val i = hits.indexOf(preview)
                                if (i >= 0) {
                                    TextButton({ jump(hits[i - 1]) }, enabled = i > 0) { Text("Prev") }
                                    TextButton({ jump(hits[i + 1]) }, enabled = i < hits.lastIndex) { Text("Next") }
                                }
                            }
                        } else {
                            var scrub by remember { mutableStateOf<Float?>(null) }
                            val index = scrub?.toInt() ?: page
                            val progress = ((loc.locations.totalProgression ?: 0.0) * 100).toInt()
                            Text(if (r.pdf != null) "Page ${index + 1} of ${r.positions.size}"
                                else "${loc.title ?: "Position ${index + 1}"} · $progress%",
                                style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            if (r.positions.size > 1) PositionSlider(scrub ?: page.toFloat(),
                                r.positions.lastIndex, { scrub = it }) {
                                scrub?.let { jump(Target(r.positions[it.toInt()])) }
                                scrub = null
                            }
                            if (!tools) Tools(::tool)
                            if (touch) Row {
                                TextButton({ r.turn(-1) }) { Text("Previous") }
                                TextButton({ r.turn(1) }) { Text("Next") }
                            }
                        }
                    }
                }
            }
        }
        if (tools) {
            val x = if (side && !right) split + half else 0.dp
            // The keyboard moves only the tools. It must never reflow the WebView.
            val keyboard = WindowInsets.ime.exclude(WindowInsets.systemBars).getBottom(density)
            val available = (maxHeight - with(density) { keyboard.toDp() }).coerceAtLeast(1.dp)
            val y = if (plan.table) split + half else if (bottom) available * .43f else 0.dp
            Surface(Modifier.absoluteOffset(x, y).size((if (right) split - half else maxWidth - x).coerceAtLeast(1.dp),
                (available - y).coerceAtLeast(1.dp)), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    val active = panel
                    if (active != null) LayerTopBar(active.name, 0.dp, trailing = {
                        LayerIconButton(LayerIcons.Close, "Close", { show(null) })
                    })
                    when (active) {
                        null -> Tools(::tool)
                        Panel.Appearance -> Appearance(c, look, r, updateLook)
                        Panel.Contents -> Contents(toc, entries, ::jump, { show(Panel.Mark, it) })
                        Panel.Search -> Search(r, query, { query = it }, hits, { hits = it }, ::jump)
                        Panel.Mark -> chosen?.let { target ->
                            EditMark(activity, c, current, target, { show(null) }, { jump(target) })
                        }
                        Panel.Margin -> cut?.let { boundary ->
                            Margin(activity, c, current, boundary, chosen!!) { show(null) }
                        }
                    }
                }
            }
        }
    }
    external?.let { link ->
        AlertDialog({ external = null }, title = { Text("Open in browser?") }, text = { Text(link, maxLines = 4) },
            confirmButton = { TextButton({
                runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link))) }
                external = null
            }) { Text("Open") } })
    }
}

// Keep Material's input and accessibility behavior. Flat fills avoid compiling
// a rounded track shader on the first tap over a hardware-accelerated WebView.
@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun PositionSlider(value: Float, last: Int, change: (Float) -> Unit, finish: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Slider(value, change, valueRange = 0f..last.toFloat(), onValueChangeFinished = finish,
        thumb = { Box(Modifier.size(4.dp, 28.dp).background(colors.primary)) },
        track = {
            Box(Modifier.fillMaxWidth().height(4.dp).background(colors.secondaryContainer)) {
                Box(Modifier.fillMaxWidth(value / last).fillMaxHeight().background(colors.primary))
            }
        })
}

@Composable private fun Tools(show: (Panel) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.SpaceEvenly) {
        for (panel in Panel.entries.filter { it != Panel.Mark }) {
            TextButton({ show(panel) }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text(if (panel == Panel.Appearance) "Aa" else panel.name)
            }
        }
    }
}

@Composable private fun Appearance(c: LeafController, look: Look, reader: Reader, update: (Look) -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        val palettes = listOf("Paper", "Sepia", "Dark", "AMOLED")
        Text("Page", style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            palettes.forEachIndexed { index, label ->
                val selected = index == look.palette
                val pair = look.copy(palette = index)
                Surface(onClick = { update(pair) }, modifier = Modifier.weight(if (index == 3) 1.25f else 1f),
                    shape = MaterialTheme.shapes.small, color = Color(pair.paper),
                    contentColor = if (index < 2) Color(0xff28251f) else Color(0xffdddcd9),
                    border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outlineVariant)) {
                    Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                        Text(label, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        if (reader.pdf != null) Toggle("Fit width", look.width) { update(look.copy(width = it)) }
        else if (reader.pub.metadata.presentation.layout != EpubLayout.FIXED) {
            Options("Typeface", listOf("Publisher", "Serif", "Sans"), look.font) { update(look.copy(font = it)) }
            Text("Size · ${(look.size * 100).toInt()}%")
            Slider(look.size, { update(look.copy(size = it)) }, valueRange = .75f..2.25f)
            Text(if (look.line == publisherLine) "Line height · Publisher" else "Line height · %.1f".format(look.line))
            Slider(look.line, { update(look.copy(line = it)) }, valueRange = 1f..2f, steps = 9)
            Text("Margins · %.1f".format(look.margins))
            Slider(look.margins, { update(look.copy(margins = it)) }, valueRange = .5f..2f)
            Options("Alignment", listOf("Default", "Start", "Justify"), look.alignment.replace("Auto", "Default")) { update(look.copy(alignment = it)) }
            Toggle("Hyphenation", look.hyphens) { update(look.copy(hyphens = it)) }
        }
        Toggle("Always one page", look.single) { update(look.copy(single = it)) }
        VolumePreference(c)
        TextButton({ update(Look(look.palette)) }) { Text("Reset layout") }
    }
}

@Composable private fun Contents(toc: List<Target>, marks: List<Target>, jump: (Target) -> Unit, edit: (Target) -> Unit) {
    var tab by remember { mutableStateOf("Chapters") }
    var ink by remember { mutableStateOf("") }
    Options("Go to", listOf("Chapters", "Bookmarks", "Highlights"), tab) { tab = it }
    if (tab == "Highlights") Options("Color", listOf("") + inks.map { it.first }, ink) { ink = it }
    val list = if (tab == "Chapters") toc else marks.filter {
        if (tab == "Bookmarks") it.mark!!.ink == -1
        else it.mark!!.ink >= 0 && (ink.isEmpty() || inks.getOrNull(it.mark.ink)?.first == ink)
    }
    LazyColumn {
        if (list.isEmpty()) item { Text("Nothing here yet.", Modifier.padding(vertical = 16.dp)) }
        items(list) { item ->
            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                if (item.mark == null) jump(item) else edit(item)
            }.padding(start = (item.depth * 12).dp, top = 12.dp, bottom = 12.dp)) {
                Text(item.label.ifEmpty { item.locator.href.toString() })
                if (item.quote.isNotEmpty()) Text(item.quote, maxLines = 3, style = MaterialTheme.typography.bodySmall)
                item.mark?.notes?.firstOrNull()?.let { Text(it.value, color = MaterialTheme.colorScheme.primary) }
            }
        }
    }
}

@Composable private fun Search(reader: Reader, query: String, change: (String) -> Unit, hits: List<Target>,
                               found: (List<Target>) -> Unit, jump: (Target) -> Unit) {
    var info by remember { mutableStateOf("") }
    PillSearch(query, change, "Search this book")
    LaunchedEffect(query) {
        found(emptyList())
        info = ""
        if (query.isBlank()) return@LaunchedEffect
        delay(220)
        info = "Searching…"
        try {
            withContext(Dispatchers.IO) {
                reader.find(query.trim()) { values, count ->
                    found(values)
                    info = if (count == 0) "${values.size} matches" else "Searching… ${values.size} matches"
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { info = "Couldn’t search this book." }
    }
    Text(info, Modifier.padding(vertical = 8.dp))
    LazyColumn {
        items(hits) { target ->
            Column(Modifier.fillMaxWidth().heightIn(min = TouchMin).clickable { jump(target) }.padding(vertical = 12.dp)) {
                val heading = target.passage?.let { "Page ${it.page + 1}" } ?: target.locator.title
                if (heading != null) Text(heading, style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val emphasis = MaterialTheme.colorScheme.primary
                val snippet = buildAnnotatedString {
                    append(target.label)
                    val start = target.label.indexOf(target.quote, ignoreCase = true)
                    if (start >= 0 && target.quote.isNotEmpty())
                        addStyle(SpanStyle(color = emphasis, fontWeight = FontWeight.Bold), start, start + target.quote.length)
                }
                Text(snippet, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            HorizontalDivider()
        }
    }
}

private fun copyPassage(activity: MainActivity, c: LeafController, quote: String) {
    activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Passage", quote))
    c.message("Copied")
}

@Composable private fun EditMark(activity: MainActivity, c: LeafController, open: Open, target: Target,
                                  dismiss: () -> Unit, jump: () -> Unit) {
    val old = target.mark
    val draftKey = old?.id ?: target.locator.toJSON().toString() + target.passage?.start
    var note by rememberSaveable(target) {
        mutableStateOf(open.drafts[draftKey] ?: old?.notes?.firstOrNull()?.value.orEmpty())
    }
    var ink by remember(target) { mutableIntStateOf(old?.ink ?: 0) }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        if (old != null) TextButton(jump) { Text("Go to ${old.label}") }
        if (target.quote.isNotEmpty()) {
            Text(target.quote, maxLines = 5)
            Row {
                TextButton({ copyPassage(activity, c, target.quote) }) { Text("Copy") }
                val lookup = remember(target) { Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")
                    .putExtra(Intent.EXTRA_PROCESS_TEXT, target.quote).putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true) }
                val available by produceState(false, target) {
                    value = withContext(Dispatchers.IO) { lookup.resolveActivity(activity.packageManager) != null }
                }
                if (available) TextButton({ activity.startActivity(Intent.createChooser(lookup, "Look up")) }) { Text("Look up") }
            }
            Options("Highlight", inks.map { it.first }, inks.getOrNull(ink)?.first.orEmpty()) { name ->
                ink = inks.indexOfFirst { it.first == name }
            }
        }
        if (old != null && old.notes.size > 1) {
            Text("Edited on another device. Combine both versions before saving.")
            old.notes.drop(1).forEach { choice ->
                Text(choice.value)
                TextButton({ note += "\n" + choice.value }) { Text("Append") }
            }
        }
        OutlinedTextField(note, { note = it; open.drafts[draftKey] = it }, Modifier.fillMaxWidth(), label = { Text("Margin note") }, minLines = 2)
        Row(Modifier.padding(top = 8.dp)) {
            Button({
                open.drafts.remove(draftKey)
                if (old == null) c.mark(open, target.locator, target.passage, ink, note)
                else c.edit { saveMark(old.copy(ink = ink), note, old.notes.size > 1, old.ink) }
                dismiss()
            }) { Text(if (old == null) "Save highlight" else "Save") }
            if (old != null) TextButton({ c.remove(Key(MARK, old.id)); dismiss() }) { Text("Delete") }
        }
    }
}
