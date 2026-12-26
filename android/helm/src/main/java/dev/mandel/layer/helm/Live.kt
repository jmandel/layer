package dev.mandel.layer.helm

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.ParcelFileDescriptor
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.WindowInsetsController
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import java.util.concurrent.Executors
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
    modifier: Modifier = Modifier,
    use: MutableLongState = remember(screen) { mutableLongStateOf(0L) },
    secure: Boolean = false,
) {
    val agent = LocalContext.current.agent
    var touchedAt by use
    Box(modifier) {
        LiveScreen(screen, shape, Modifier.fillMaxSize()) { e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) agent.setDriving(screen, true)
            touchedAt = System.currentTimeMillis()
            runCatching { Phone.server.value?.touch(screen, e) }
        }
        if (secure) {
            WireframeOverlay(screen, shape, Modifier.fillMaxSize()) {
                agent.setDriving(screen, true)
                touchedAt = System.currentTimeMillis()
            }
        }
    }
    LaunchedEffect(touchedAt) {
        if (touchedAt == 0L) return@LaunchedEffect
        agent.setDriving(screen, true) // typing counts too
        delay(HAND_BACK_MS)
        agent.setDriving(screen, false)
    }
    DisposableEffect(screen) { onDispose { agent.setDriving(screen, false) } }
}

/** Interactive Accessibility layout overlay shown when an app hides its pixels via FLAG_SECURE. */
@Composable
private fun WireframeOverlay(screen: Int, shape: Shape, modifier: Modifier = Modifier, onInteract: () -> Unit) {
    var nodes by remember(screen) { mutableStateOf<List<WireNode>>(emptyList()) }
    var refreshTick by remember(screen) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(screen, refreshTick) {
        while (true) {
            val parsed = withContext(Dispatchers.IO) {
                runCatching {
                    val s = Phone.server.value ?: return@runCatching emptyList()
                    val json = ParcelFileDescriptor.AutoCloseInputStream(s.nodes(screen)).use { String(it.readAllBytes()) }
                    parseWireframe(json, shape.width, shape.height)
                }.getOrDefault(emptyList())
            }
            nodes = parsed
            delay(1_200L)
        }
    }

    BoxWithConstraints(modifier.background(Color(0xFF14161B))) {
        val sx = constraints.maxWidth.toFloat() / shape.width.coerceAtLeast(1)
        val sy = constraints.maxHeight.toFloat() / shape.height.coerceAtLeast(1)
        val density = LocalDensity.current

        for (n in nodes) {
            val leftPx = (n.left * sx).roundToInt()
            val topPx = (n.top * sy).roundToInt()
            val wDp = with(density) { ((n.right - n.left) * sx).coerceAtLeast(18f).toDp() }
            val hDp = with(density) { ((n.bottom - n.top) * sy).coerceAtLeast(16f).toDp() }
            if (n.control) {
                val border = when {
                    n.focused || n.selected -> MaterialTheme.colorScheme.primary
                    n.off -> Color(0x33FFFFFF)
                    else -> Color(0x66A8B3CF)
                }
                Box(
                    Modifier
                        .offset { IntOffset(leftPx, topPx) }
                        .size(wDp, hDp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (n.edit) Color(0xFF1D2433) else Color(0xFF212633))
                        .border(1.dp, border, RoundedCornerShape(6.dp))
                        .clickable(enabled = !n.off) {
                            onInteract()
                            scope.launch(Dispatchers.IO) {
                                val s = Phone.server.value ?: return@launch
                                val r = runCatching { s.act(screen, n.ref, "click", "") }.getOrDefault("error")
                                if (r.startsWith("error")) runCatching { s.act(screen, n.ref, "tap", "") }
                                delay(250)
                                refreshTick++
                            }
                        }
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        n.label,
                        color = if (n.off) Color(0x66FFFFFF) else Color(0xFFF2F5FA),
                        fontSize = 10.sp,
                        lineHeight = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                Box(
                    Modifier
                        .offset { IntOffset(leftPx, topPx) }
                        .size(wDp, hDp)
                        .padding(horizontal = 2.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        n.label,
                        color = Color(0xB8DDE3F0),
                        fontSize = 10.sp,
                        lineHeight = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Row(
            Modifier
                .align(Alignment.TopCenter)
                .padding(top = 10.dp)
                .clip(CircleShape)
                .background(Color(0xD9242834))
                .padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(painterResource(R.drawable.ic_helm_lock), null, Modifier.size(14.dp), tint = Color(0xFFDDE3F0))
            Text("Private screen · showing layout", style = MaterialTheme.typography.labelSmall, color = Color(0xFFDDE3F0))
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
    var text by remember(screen) { mutableStateOf<TextFieldValue?>(null) }
    var typedAt by remember(screen) { mutableLongStateOf(0L) }
    val focus = remember { FocusRequester() }
    // One at a time, newest last, so the field always ends up with what's in the box.
    val puts = remember(screen) { Channel<Pair<String, Boolean>>(Channel.CONFLATED) }
    LaunchedEffect(screen) {
        withContext(Dispatchers.IO) { for ((t, enter) in puts) runCatching { Phone.server.value?.type(screen, t, enter) } }
    }
    fun put(t: String, enter: Boolean) = puts.trySend(t to enter)
    // Each touch may have moved the cursor into a field, or out of one.
    LaunchedEffect(use.longValue) {
        if (use.longValue == 0L || use.longValue == typedAt) return@LaunchedEffect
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
    LaunchedEffect(Unit) { focus.requestFocus() }
    TextField(
        t, { v ->
            val changed = v.text != t.text
            text = v
            typedAt = System.currentTimeMillis()
            use.longValue = typedAt
            if (changed) put(v.text, false)
        },
        modifier.fillMaxWidth().focusRequester(focus), singleLine = true, placeholder = { Text("Type here") },
        shape = RoundedCornerShape(28.dp), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onAny = { put(t.text, true); text = null }),
        colors = colors.copy(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
    )
}

/** A small live picture of a run's screen. Tapping it reports where it is, so the big one can grow from there. */
@Composable
fun Miniature(
    screen: Int,
    shape: Shape,
    modifier: Modifier = Modifier,
    secure: Boolean = false,
    appLabel: String? = null,
    compact: Boolean = false,
    onOpen: (Rect) -> Unit,
) {
    var at by remember { mutableStateOf(Rect.Zero) }
    Surface(
        onClick = { onOpen(at) },
        modifier = modifier.aspectRatio(shape.ratio).onGloballyPositioned { at = it.boundsInRoot() },
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        Box(Modifier.fillMaxSize()) {
            LiveScreen(screen, shape, Modifier.fillMaxSize())
            if (secure) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(Color(0xFF1A1C22))
                        .padding(if (compact) 6.dp else 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        painterResource(R.drawable.ic_helm_lock),
                        contentDescription = "Screen hidden by app",
                        modifier = Modifier.size(if (compact) 18.dp else 24.dp),
                        tint = Color(0xFFBDC6D9),
                    )
                    Spacer(Modifier.height(if (compact) 4.dp else 8.dp))
                    Text(
                        if (compact) "Hidden" else "Screen hidden",
                        style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelLarge,
                        color = Color(0xFFEAEEF7),
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                    )
                    if (!compact) {
                        if (!appLabel.isNullOrBlank()) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                appLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFA0A9BC),
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Tap for layout",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF8C97AD),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

/** Where the text field with the cursor is, in the screen's own pixels. */
private fun fieldAt(screen: Int): android.graphics.Rect? = runCatching {
    val all = JSONArray(ParcelFileDescriptor.AutoCloseInputStream(Phone.server.value!!.nodes(screen)).use { String(it.readAllBytes()) })
    val e = (0 until all.length()).map(all::getJSONObject).last { it.optBoolean("edit") && it.optBoolean("focused") }
    e.getJSONArray("at").let { android.graphics.Rect(it.getInt(0), it.getInt(1), it.getInt(2), it.getInt(3)) }
}.getOrNull()

/**
 * Hides the clock and the rest of the status bar while something fills the
 * window: it would sit on an app's own top bar and take its touches. Call the result to bring it back early.
 */
@Composable
fun rememberClock(): (Boolean) -> Unit {
    val window = (LocalContext.current as? Activity)?.window
    val clock = remember(window) {
        { on: Boolean ->
            window?.insetsController?.run {
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (on) show(android.view.WindowInsets.Type.statusBars()) else hide(android.view.WindowInsets.Type.statusBars())
            }
            Unit
        }
    }
    DisposableEffect(window) { clock(false); onDispose { clock(true) } }
    return clock
}

/** How far a pull down shrinks the screen all the way. */
private val PULL = 340.dp
/** The controls sit just above where apps put their own bottom bar. */
private val APP_BAR = 80.dp
/** Next to the picture, there's room for the controls from here. */
private val BESIDE = 200.dp

/**
 * The screen grown from [from] to fill the window, edge to edge. Its controls
 * float over it, or beside it where its shape leaves room. Pull them down, or
 * go back, to shrink it; push them up to see what's under them.
 */
@Composable
fun Expanded(run: Run, from: Rect, onClosed: () -> Unit) {
    val screen = run.screen ?: return
    val agent = LocalContext.current.agent
    val clock = rememberClock()
    val open = remember(screen) { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val use = remember(screen) { mutableLongStateOf(0L) }
    var field by remember(screen) { mutableStateOf<android.graphics.Rect?>(null) }
    var typing by remember(screen) { mutableStateOf(false) }
    fun close() {
        agent.handBack()
        clock(true)
        scope.launch { open.animateTo(0f, tween(220, easing = FastOutSlowInEasing)); onClosed() }
    }
    LaunchedEffect(screen) { open.animateTo(1f, tween(260, easing = FastOutSlowInEasing)) }
    BackHandler { close() }

    BoxWithConstraints(
        // Black in either theme, so what's lit is the app. A touch there isn't for the app: Helm can carry on.
        Modifier.fillMaxSize().drawBehind { drawRect(Color.Black, alpha = open.value) }.pointerInput(agent) { detectTapGestures { agent.handBack() } },
    ) {
        val density = LocalDensity.current
        val dir = LocalLayoutDirection.current
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val fit = minOf(w.toFloat() / run.shape.width, h.toFloat() / run.shape.height)
        val across = (run.shape.width * fit).roundToInt()
        val down = (run.shape.height * fit).roundToInt()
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
            Modifier.offset { IntOffset(left, top - lift) }.requiredSize(with(density) { across.toDp() }, with(density) { down.toDp() })
                .graphicsLayer {
                    val k = open.value
                    transformOrigin = TransformOrigin(0f, 0f)
                    if (from != Rect.Zero) {
                        val s = from.width / across
                        scaleX = s + (1 - s) * k
                        scaleY = scaleX
                        translationX = (from.left - left) * (1 - k)
                        translationY = (from.top - top + lift) * (1 - k)
                        clip = k < 1f
                        shape = RoundedCornerShape(12.dp.toPx() / s * (1 - k))
                    } else alpha = k
                },
            use,
            secure = run.screenSecure,
        )

        val pull = with(density) { PULL.toPx() }
        var raised by remember { mutableFloatStateOf(0f) } // 0 or less: how far the owner pushed the controls up
        val safeTop = WindowInsets.displayCutout.union(WindowInsets.statusBars).getTop(density)
        fun highest() = minOf(0f, (safeTop + controls - h).toFloat())
        Column(
            Modifier.align(Alignment.BottomEnd).then(if (beside) Modifier.width(with(density) { (w - across - left).toDp() }) else Modifier.fillMaxWidth())
                .onSizeChanged { controls = it.height }
                .padding(
                    bottom = 8.dp + with(density) { maxOf(keyboard, edge).toDp() }
                        .let { if (typing || beside || below) it else maxOf(it, APP_BAR) },
                )
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)).padding(horizontal = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (run.screenSecure || HandoffHint.shouldSuggest(run.screenSecure, run.screenErrors)) {
                FilledTonalButton(
                    onClick = {
                        clock(true)
                        agent.handoffToOwner(run.chatId)
                        onClosed()
                    },
                    modifier = Modifier.align(if (beside) Alignment.End else Alignment.Start).graphicsLayer { alpha = open.value },
                ) {
                    Icon(painterResource(R.drawable.ic_helm_open_phone), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Open on phone")
                }
            }
            Row(
                // Over the picture they keep to the start, since a round button of the app's own is at the end.
                Modifier.align(if (beside) Alignment.End else Alignment.Start)
                    .offset { IntOffset(0, (maxOf(raised, highest()) + (1 - open.value) * pull).roundToInt()) }
                    .graphicsLayer { alpha = open.value }
                    .draggable(
                        rememberDraggableState { d ->
                            scope.launch {
                                // One line of travel: up from their place and back down to it moves them, further down shrinks the screen.
                                val at = (raised - (open.value - 1) * pull + d).coerceIn(highest(), pull)
                                raised = minOf(at, 0f)
                                open.snapTo(1 - maxOf(at, 0f) / pull)
                            }
                        },
                        Orientation.Vertical,
                        onDragStopped = { v -> if (open.value < 0.8f || open.value < 1f && v > 900f) close() else open.animateTo(1f) },
                    )
                    .widthIn(max = 320.dp).heightIn(min = 48.dp).clip(CircleShape).background(PILL).padding(start = 20.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (run.driving) "You have it. Helm waits." else run.status, Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.bodyMedium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                LayerIconButton(
                    R.drawable.ic_helm_open_phone, "Open on phone",
                    onClick = {
                        clock(true)
                        agent.handoffToOwner(run.chatId)
                        onClosed()
                    },
                    tint = Color.White,
                )
                LayerIconButton(R.drawable.ic_helm_stop, "Stop", onClick = { agent.stop(run.chatId) }, tint = Color.White)
                LayerIconButton(R.drawable.ic_helm_down, "Shrink", onClick = ::close, tint = Color.White)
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
