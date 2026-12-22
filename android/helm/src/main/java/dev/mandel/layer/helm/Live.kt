package dev.mandel.layer.helm

import android.annotation.SuppressLint
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.MutableLongState
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import java.util.concurrent.Executors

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
fun DrivenScreen(screen: Int, shape: Shape, modifier: Modifier = Modifier, use: MutableLongState = remember(screen) { mutableLongStateOf(0L) }) {
    val agent = LocalContext.current.agent
    var touchedAt by use
    LiveScreen(screen, shape, modifier) { e ->
        if (e.actionMasked == MotionEvent.ACTION_DOWN) agent.setDriving(screen, true)
        touchedAt = System.currentTimeMillis()
        runCatching { Phone.server.value?.touch(screen, e) }
    }
    LaunchedEffect(touchedAt) {
        if (touchedAt == 0L) return@LaunchedEffect
        delay(HAND_BACK_MS)
        agent.setDriving(screen, false)
    }
    DisposableEffect(screen) { onDispose { agent.setDriving(screen, false) } }
}

private const val HAND_BACK_MS = 6_000L

/**
 * Types into the field the owner tapped on a driven screen. That screen never
 * has the keyboard, so that it can't take it from what they're doing; this box
 * has it, and every change goes straight in. [use] is when they last did
 * anything there.
 */
@Composable
fun FieldBox(screen: Int, use: MutableLongState, modifier: Modifier = Modifier) {
    var text by remember(screen) { mutableStateOf<TextFieldValue?>(null) }
    var typedAt by remember(screen) { mutableLongStateOf(0L) }
    val focus = remember { FocusRequester() }
    // One at a time, newest last, so the field always ends up with what's in the box.
    val puts = remember(screen) { Channel<Pair<String, Boolean>>(Channel.CONFLATED) }
    LaunchedEffect(screen) {
        withContext(Dispatchers.IO) { for ((t, enter) in puts) runCatching { Phone.server.value?.type(screen, 0, t, enter) } }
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
    }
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
        colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
    )
}

/** A small live picture of a run's screen. Tapping it reports where it is, so the big one can grow from there. */
@Composable
fun Miniature(screen: Int, shape: Shape, modifier: Modifier = Modifier, onOpen: (Rect) -> Unit) {
    var at by remember { mutableStateOf(Rect.Zero) }
    Surface(
        onClick = { onOpen(at) },
        modifier = modifier.aspectRatio(shape.ratio).onGloballyPositioned { at = it.boundsInRoot() },
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        LiveScreen(screen, shape, Modifier.fillMaxSize())
    }
}

/** The screen grown to fill the window, from [from]. Pull the bar down, or go back, to shrink it. */
@Composable
fun Expanded(run: Run, title: String, from: Rect, onClosed: () -> Unit) {
    val screen = run.screen ?: return
    val agent = LocalContext.current.agent
    val open = remember(screen) { Animatable(0f) }
    val scope = rememberCoroutineScope()
    var target by remember { mutableStateOf(Rect.Zero) }
    val use = remember(screen) { mutableLongStateOf(0L) }
    fun close() { agent.handBack(); scope.launch { open.animateTo(0f, tween(220, easing = FastOutSlowInEasing)); onClosed() } }
    LaunchedEffect(screen) { open.animateTo(1f, tween(260, easing = FastOutSlowInEasing)) }
    BackHandler { close() }

    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = open.value }.background(MaterialTheme.colorScheme.surface))
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp)
                    .graphicsLayer { alpha = open.value }
                    .draggable(
                        rememberDraggableState { d -> scope.launch { open.snapTo((open.value - d / 900f).coerceIn(0f, 1f)) } },
                        Orientation.Vertical,
                        onDragStopped = { v -> if (open.value < 0.8f || v > 900f) close() else open.animateTo(1f) },
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (run.driving) "You have it. Helm waits until you let go." else run.status,
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                LayerIconButton(R.drawable.ic_helm_stop, "Stop", onClick = { agent.stop(run.chatId) })
                LayerIconButton(LayerIcons.Close, "Shrink", onClick = ::close)
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(8.dp), contentAlignment = Alignment.TopCenter) {
                val fitHeight = maxWidth / maxHeight > run.shape.ratio
                DrivenScreen(
                    screen, run.shape,
                    Modifier.aspectRatio(run.shape.ratio, matchHeightConstraintsFirst = fitHeight)
                        .onGloballyPositioned { if (open.value == 0f || target == Rect.Zero) target = it.boundsInRoot() }
                        .graphicsLayer {
                            val k = open.value
                            transformOrigin = TransformOrigin(0f, 0f)
                            if (from != Rect.Zero && target != Rect.Zero) {
                                val s = from.width / target.width
                                scaleX = s + (1 - s) * k
                                scaleY = scaleX
                                translationX = (from.left - target.left) * (1 - k)
                                translationY = (from.top - target.top) * (1 - k)
                            } else alpha = k
                        }
                        .clip(RoundedCornerShape(16.dp)),
                    use,
                )
            }
            FieldBox(screen, use, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp))
        }
    }
}
