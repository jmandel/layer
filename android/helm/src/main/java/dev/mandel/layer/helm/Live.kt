package dev.mandel.layer.helm

import android.annotation.SuppressLint
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.ParcelFileDescriptor
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.mandel.layer.design.BusyLine
import dev.mandel.layer.design.SearchShape
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LayerMotion
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

private val mirrorIo = Executors.newSingleThreadExecutor()

/**
 * A hidden screen, live, at whatever size it's given. With [onTouch] the
 * owner's fingers go through to it, in its own coordinates.
 */
@SuppressLint("ClickableViewAccessibility")
@Composable
fun LiveScreen(screen: Int, shape: Shape, modifier: Modifier = Modifier, onTouch: ((MotionEvent) -> Unit)? = null) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).apply {
                isOpaque = true
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var token = 0
                    private var surface: Surface? = null

                    private fun attach(t: SurfaceTexture, w: Int, h: Int) {
                        t.setDefaultBufferSize(w, h)
                        mirrorIo.execute {
                            val s = Phone.server.value ?: return@execute
                            if (token != 0) runCatching { s.unmirror(token) }
                            surface?.release()
                            val out = Surface(t)
                            surface = out
                            token = runCatching { s.mirror(screen, out, w, h) }.getOrDefault(0)
                        }
                    }

                    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) = attach(t, w, h)
                    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) = attach(t, w, h)
                    override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
                    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
                        mirrorIo.execute {
                            if (token != 0) runCatching { Phone.server.value?.unmirror(token) }
                            surface?.release()
                            t.release()
                        }
                        return false // released above, once nothing draws on it
                    }
                }
            }
        },
        update = { v ->
            v.setOnTouchListener(
                if (onTouch == null) null else { view, e ->
                    val copy = MotionEvent.obtain(e)
                    copy.transform(Matrix().apply { setScale(shape.width.toFloat() / view.width, shape.height.toFloat() / view.height) })
                    onTouch(copy)
                    copy.recycle()
                    true
                },
            )
        },
    )
}

/** The live screen under the owner's control: touching it takes over. Helm carries on when they touch anything else, or after a few seconds. */
@Composable
fun DrivenScreen(
    screen: Int,
    shape: Shape,
    modifier: Modifier,
    use: MutableLongState,
    preview: PreviewAvailability,
    manageLifetime: Boolean = true,
) {
    val agent = LocalContext.current.agent
    var touchedAt by use
    fun interact() {
        agent.preview(screen, true)
        touchedAt = System.currentTimeMillis()
    }
    when (preview) {
        PreviewAvailability.Visible -> LiveScreen(screen, shape, modifier) { e ->
            interact()
            runCatching { Phone.server.value?.touch(screen, e) }
        }
        PreviewAvailability.Unknown -> Placeholder(modifier, preview)
        PreviewAvailability.Unavailable -> SemanticControls(screen, modifier) { interact() }
    }
    if (manageLifetime) PreviewLifetime(screen, use)
}

/** The workspace keeps this timer alive when Side Chat temporarily covers the screen. */
@Composable
internal fun PreviewLifetime(screen: Int, use: MutableLongState) {
    val agent = LocalContext.current.agent
    val touchedAt by use
    LaunchedEffect(screen, touchedAt) {
        if (touchedAt == 0L) return@LaunchedEffect
        agent.preview(screen, true)
        delay(HAND_BACK_MS)
        agent.preview(screen, false)
    }
    DisposableEffect(screen) {
        onDispose {
            use.longValue = 0L
            agent.preview(screen, false)
        }
    }
}

@Composable
private fun Placeholder(modifier: Modifier, preview: PreviewAvailability) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.background(colors.surfaceContainerLow), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)) {
        if (preview == PreviewAvailability.Unavailable) {
            Icon(painterResource(LayerIcons.Lock), null, Modifier.size(24.dp), tint = colors.onSurfaceVariant)
        }
        Text(if (preview == PreviewAvailability.Unavailable) "Preview unavailable" else "Loading preview…",
            style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable
private fun SemanticControls(screen: Int, modifier: Modifier, interact: () -> Unit) {
    val agent = LocalContext.current.agent
    var controls by remember(screen) { mutableStateOf(emptyList<SemanticControl>()) }
    var refresh by remember(screen) { mutableIntStateOf(0) }
    var busy by remember(screen) { mutableStateOf(true) }
    var problem by remember(screen) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(screen, refresh) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val pipe = checkNotNull(Phone.server.value).nodes(screen)
                ParcelFileDescriptor.AutoCloseInputStream(pipe).bufferedReader().use { semanticControls(it.readText()) }
            }
        }
        controls = result.getOrDefault(emptyList())
        if (result.isFailure) problem = "Couldn’t read controls. Try refreshing."
        busy = false
    }
    Column(modifier.background(MaterialTheme.colorScheme.surfaceContainerLow).padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Controls", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            LayerIconButton(LayerIcons.Refresh, "Refresh controls", onClick = {
                if (!busy) { busy = true; problem = null; refresh++ }
            })
        }
        BusyLine(busy)
        problem?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
        if (!busy && controls.isEmpty() && problem == null) Text(
            "No controls available. Move to phone to continue.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LazyColumn(Modifier.weight(1f)) {
            items(controls.size) { index ->
                val item = controls[index]
                val state = listOfNotNull(
                    if (item.field) "Text field" else null,
                    item.checked?.let { if (it) "Checked" else "Unchecked" },
                    if (item.focused) "Focused" else null,
                    if (item.selected) "Selected" else null,
                    if (!item.enabled) "Disabled" else null,
                ).filter { it != item.label }.joinToString(" · ")
                Column(Modifier.fillMaxWidth().clickable(enabled = item.enabled && !busy, role = Role.Button) {
                    interact()
                    busy = true
                    problem = null
                    scope.launch {
                        val accepted = withContext(Dispatchers.IO) {
                            var ok = false
                            runCatching { agent.ownerInput(screen) { ok = it.act(screen, item.ref, "click", "") == "ok" } }
                            ok
                        }
                        if (!accepted) problem = "Couldn’t activate this control."
                        refresh++
                    }
                }.heightIn(min = 48.dp).padding(vertical = 8.dp), verticalArrangement = Arrangement.Center) {
                    Text(item.label, style = MaterialTheme.typography.bodyLarge,
                        color = if (item.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                    if (state.isNotEmpty()) Text(state, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

private const val HAND_BACK_MS = 6_000L

/**
 * Types into the field the owner tapped on a driven screen. That screen never
 * has the keyboard, so that it can't take it from what they're doing; this box
 * has it, and every change goes straight in. [use] is when they last did
 * anything there. [onField] hears whether there's one, and where on its screen once that's known.
 */
@Composable
fun FieldBox(screen: Int, use: MutableLongState, modifier: Modifier = Modifier, colors: TextFieldColors = TextFieldDefaults.colors(), onField: ((Boolean, android.graphics.Rect?) -> Unit)? = null) {
    val agent = LocalContext.current.agent
    var text by remember(screen) { mutableStateOf<TextFieldValue?>(null) }
    var typedAt by remember(screen) { mutableLongStateOf(0L) }
    val focus = remember { FocusRequester() }
    val live = LocalPaneLive.current
    // One at a time, newest last, so the field always ends up with what's in the box.
    val puts = remember(screen) { Channel<Pair<String, Boolean>>(Channel.CONFLATED) }
    LaunchedEffect(screen) {
        withContext(Dispatchers.IO) { for ((t, enter) in puts) runCatching { agent.ownerInput(screen) { it.type(screen, t, enter) } } }
    }
    fun put(t: String, enter: Boolean) {
        agent.preview(screen, true)
        puts.trySend(t to enter)
    }
    // Each touch may have moved the cursor into a field, or out of one.
    // A pane on its way out stops asking, so that it can't take the keyboard from where the owner went.
    LaunchedEffect(use.longValue, live) {
        if (!live || use.longValue == 0L || use.longValue == typedAt) return@LaunchedEffect
        var now: String? = null
        for (i in 1..6) {
            delay(500)
            now = withContext(Dispatchers.IO) { runCatching { Phone.server.value?.field(screen) }.getOrNull() }
            if (now != null) break
        }
        text = now?.let { TextFieldValue(it, TextRange(0, it.length)) }
        if (now != null && onField != null) onField(true, withContext(Dispatchers.IO) { fieldAt(screen) })
    }
    if (onField != null) LaunchedEffect(text == null) { onField(text != null, null) }
    val t = text ?: return
    LaunchedEffect(live) { if (live) focus.requestFocus() }
    TextField(
        t, { v ->
            val changed = v.text != t.text
            text = v
            typedAt = System.currentTimeMillis()
            use.longValue = typedAt
            if (changed) put(v.text, false)
        },
        modifier.fillMaxWidth().focusRequester(focus), singleLine = true, placeholder = { Text("Type here") },
        shape = SearchShape, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onAny = { put(t.text, true); text = null }),
        colors = colors.copy(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
    )
}

/** A small live picture of a run's screen. Tapping it reports where it is, so the big one can grow from there. */
@Composable
fun Miniature(
    screen: Int,
    shape: Shape,
    modifier: Modifier = Modifier,
    preview: PreviewAvailability,
    onOpen: (Rect) -> Unit,
) {
    var at by remember { mutableStateOf(Rect.Zero) }
    Surface(
        onClick = { onOpen(at) },
        modifier = modifier.aspectRatio(shape.ratio).onGloballyPositioned { at = it.boundsInRoot() },
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        if (preview == PreviewAvailability.Visible) LiveScreen(screen, shape, Modifier.fillMaxSize())
        else Placeholder(Modifier.fillMaxSize(), preview)
    }
}

/** Where the text field with the cursor is, in the screen's own pixels. */
private fun fieldAt(screen: Int): android.graphics.Rect? = runCatching {
    val all = JSONArray(ParcelFileDescriptor.AutoCloseInputStream(Phone.server.value!!.nodes(screen)).use { String(it.readAllBytes()) })
    val e = (0 until all.length()).map(all::getJSONObject).last { it.optBoolean("edit") && it.optBoolean("focused") }
    e.getJSONArray("at").let { android.graphics.Rect(it.getInt(0), it.getInt(1), it.getInt(2), it.getInt(3)) }
}.getOrNull()

/** Keep the status bar hidden for the lifetime of each edge-to-edge overlay. */
@Composable
internal fun Immersive() {
    val activity = LocalContext.current as? MainActivity
    DisposableEffect(activity) {
        val release = activity?.enterImmersive()
        onDispose { release?.invoke() }
    }
}

/** How far a pull down shrinks the screen all the way. */
private val PULL = 340.dp
/** The controls sit just above where apps put their own bottom bar. */
private val APP_BAR = 80.dp
/** Next to the picture, there's room for the controls from here. */
private val BESIDE = 200.dp

/**
 * Where the picture can grow from, or null when it should fade in instead. One that wasn't measured, is out of the
 * window, or was cut off by a pane's edge would send it off in the wrong shape.
 */
internal fun growthOrigin(from: Rect, width: Int, height: Int, ratio: Float): Rect? = from.takeIf {
    it.isFinite && it.width > 0f && it.height > 0f && it.overlaps(Rect(0f, 0f, width.toFloat(), height.toFloat())) &&
        abs(it.width / it.height / ratio - 1f) <= 0.05f
}

/**
 * The screen grown from [from] to fill the window, edge to edge. Its controls
 * float over it, or beside it where its shape leaves room. Pull them down, or
 * go back, to shrink it; push them up to see what's under them.
 */
@Composable
fun Expanded(run: Run, from: Rect, onClosed: () -> Unit) {
    val screen = run.screen ?: return
    val agent = LocalContext.current.agent
    if (run.preview != PreviewAvailability.Visible) {
        BackHandler { onClosed() }
        val use = remember(screen) { mutableLongStateOf(0L) }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                DrivenScreen(screen, run.shape, Modifier.fillMaxWidth().weight(1f), use, run.preview)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly) {
                    MoveToPhone(run)
                    LayerIconButton(R.drawable.ic_helm_stop, "Stop", onClick = { agent.stop(run.chatId) })
                    LayerIconButton(R.drawable.ic_helm_down, "Minimize preview", onClick = onClosed)
                }
            }
        }
        return
    }
    Immersive()
    // One line of travel. At 0 the screen fills the window. Above it the controls are pushed up, and [pull] below it, it's back where it came from.
    val pull = with(LocalDensity.current) { PULL.toPx() }
    val fling = with(LocalDensity.current) { LayerMotion.Fling.toPx() }
    val travel = remember(screen, pull) { DragTravel(pull) }
    fun open() = 1 - maxOf(travel.at, 0f) / pull
    val scope = rememberCoroutineScope()
    val use = remember(screen) { mutableLongStateOf(0L) }
    var field by remember(screen) { mutableStateOf<android.graphics.Rect?>(null) }
    var typing by remember(screen) { mutableStateOf(false) }
    val grow = tween<Float>(LayerMotion.Spatial, easing = LayerMotion.Easing)
    fun close() {
        agent.handBack()
        travel.settle(scope, pull, spec = grow, then = onClosed)
    }
    // Closing belongs to the one that was asked to. Whatever replaces it starts open.
    DisposableEffect(travel) { onDispose { travel.stop() } }
    LaunchedEffect(travel) { travel.settle(scope, 0f, spec = grow) }
    BackHandler { close() }

    BoxWithConstraints(
        // Black in either theme, so what's lit is the app. A touch there isn't for the app: Helm can carry on.
        Modifier.fillMaxSize().drawBehind { drawRect(Color.Black, alpha = open()) }.pointerInput(agent) { detectTapGestures { agent.handBack() } },
    ) {
        val density = LocalDensity.current
        val dir = LocalLayoutDirection.current
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val fit = minOf(w.toFloat() / run.shape.width, h.toFloat() / run.shape.height)
        val across = (run.shape.width * fit).roundToInt()
        val down = (run.shape.height * fit).roundToInt()
        val origin = remember(from, w, h, run.shape) { growthOrigin(from, w, h, run.shape.ratio) }
        val beside = with(density) { (w - across).toDp() } >= BESIDE
        // What its shape leaves over keeps it clear of the camera; the rest is for the controls.
        val left = if (beside) minOf(w - across, WindowInsets.displayCutout.getLeft(density, dir)) else (w - across) / 2
        val top = minOf(h - down, WindowInsets.displayCutout.getTop(density))
        val keyboard = WindowInsets.ime.getBottom(density)
        val edge = WindowInsets.navigationBars.union(WindowInsets.displayCutout).getBottom(density)
        val below = with(density) { h - top - down - edge >= 64.dp.roundToPx() }

        var controls by remember { mutableIntStateOf(0) } // from the bottom of the window to the top of them
        // Only as far as keeps the field being typed in clear of the keyboard and the box.
        val covered = if (beside) keyboard else controls
        val lift by animateIntAsState(
            field?.let { f -> (top + f.bottom * fit + with(density) { 8.dp.toPx() } - (h - covered)).coerceIn(0f, maxOf(0f, top + f.top * fit)).roundToInt() } ?: 0,
            label = "lift",
        )
        DrivenScreen(
            screen, run.shape,
            // [from] is measured from the window's left whichever way the words run, so this is placed from there too.
            Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset { IntOffset(left, top - lift) }.requiredSize(with(density) { across.toDp() }, with(density) { down.toDp() })
                .graphicsLayer {
                    val k = open()
                    transformOrigin = TransformOrigin(0f, 0f)
                    if (origin != null) {
                        val s = origin.width / across
                        scaleX = s + (1 - s) * k
                        scaleY = scaleX
                        translationX = (origin.left - left) * (1 - k)
                        translationY = (origin.top - top + lift) * (1 - k)
                        clip = k < 1f
                        shape = RoundedCornerShape(12.dp.toPx() / s * (1 - k))
                    } else alpha = k
                },
            use,
            preview = run.preview,
        )

        val safeTop = WindowInsets.displayCutout.union(WindowInsets.statusBars).getTop(density)
        fun highest() = minOf(0f, (safeTop + controls - h).toFloat())
        Column(
            Modifier.align(AbsoluteAlignment.BottomRight).then(if (beside) Modifier.width(with(density) { (w - across - left).toDp() }) else Modifier.fillMaxWidth())
                .onSizeChanged { controls = it.height }
                .padding(
                    bottom = 8.dp + with(density) { maxOf(keyboard, edge).toDp() }
                        .let { if (typing || beside || below) it else maxOf(it, APP_BAR) },
                )
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)).padding(horizontal = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                // Over the picture they keep to the start, since a round button of the app's own is at the end.
                Modifier.align(if (beside) Alignment.End else Alignment.Start)
                    .offset { IntOffset(0, maxOf(travel.at, highest()).roundToInt()) }
                    .graphicsLayer { alpha = open() }
                    .draggable(
                        rememberDraggableState { d ->
                            travel.move((maxOf(travel.at, highest()) + d).coerceIn(highest(), pull))
                        },
                        Orientation.Vertical,
                        onDragStarted = { travel.stop() },
                        onDragStopped = { v ->
                            if (open() < 0.8f || open() < 1f && v > fling) {
                                agent.handBack()
                                travel.settle(scope, pull, v, within = 0f..pull, then = onClosed)
                            } else if (travel.at > 0f) travel.settle(scope, 0f, v, within = 0f..pull)
                        },
                    )
                    .widthIn(max = 320.dp).heightIn(min = 48.dp).clip(CircleShape).background(PILL).padding(start = 20.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    run.ownerStatus, Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.bodyMedium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                LayerIconButton(
                    R.drawable.ic_helm_open_phone, "Move to phone",
                    onClick = {
                        agent.handoffToOwner(run.chatId)
                        onClosed()
                    },
                    tint = Color.White,
                )
                LayerIconButton(R.drawable.ic_helm_stop, "Stop", onClick = { agent.stop(run.chatId) }, tint = Color.White)
                LayerIconButton(R.drawable.ic_helm_down, "Minimize preview", onClick = { close() }, tint = Color.White)
            }
            FieldBox(
                screen, use, Modifier,
                TextFieldDefaults.colors(
                    focusedContainerColor = PILL.copy(alpha = 0.96f), unfocusedContainerColor = PILL.copy(alpha = 0.96f), focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                    cursorColor = Color.White, focusedPlaceholderColor = Color.LightGray, unfocusedPlaceholderColor = Color.LightGray,
                ),
            ) { open, at -> typing = open; field = at }
        }
    }
}

/** Dark enough for white words over anything an app shows, light enough to see on black. */
internal val PILL = Color(0xE63B3D45)
