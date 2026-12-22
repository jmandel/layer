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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
fun DrivenScreen(screen: Int, shape: Shape, modifier: Modifier = Modifier) {
    val agent = LocalContext.current.agent
    var touchedAt by remember(screen) { mutableLongStateOf(0L) }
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
                )
            }
        }
    }
}
