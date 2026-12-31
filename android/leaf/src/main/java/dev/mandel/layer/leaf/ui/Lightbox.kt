package dev.mandel.layer.leaf.ui

import android.graphics.drawable.Drawable
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.toSize
import androidx.core.graphics.withSave
import dev.mandel.layer.leaf.core.Zoom
import dev.mandel.layer.leaf.core.fitScale
import kotlinx.coroutines.CancellationException

@Composable
internal fun Lightbox(alt: String, paper: Color, dark: Boolean, close: () -> Unit, load: suspend () -> Drawable) {
    BackHandler(onBack = close)
    var image by remember { mutableStateOf<Drawable?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            image = load().apply { setBounds(0, 0, intrinsicWidth, intrinsicHeight) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }

    val drawable = image
    val original by rememberUpdatedState(drawable?.let {
        Size(it.intrinsicWidth.toFloat(), it.intrinsicHeight.toFloat())
    } ?: Size.Zero)
    var zoom by remember { mutableStateOf(Zoom()) }
    val dismissImage by rememberUpdatedState(close)
    Box(Modifier.fillMaxSize().background(if (dark) paper else Color.Black)
        .onSizeChanged { zoom = Zoom() }
        .semantics {
            paneTitle = "Image viewer"
            contentDescription = alt.ifBlank { "Book image" }
            dismiss { dismissImage(); true }
        }
        .pointerInput(Unit) {
            detectTapGestures(onLongPress = { dismissImage() }, onDoubleTap = { focus ->
                zoom = if (zoom.scale > 1f) Zoom()
                    else zoom.transform(size.toSize(), original, focus, Offset.Zero, 3f)
            })
        }
        .pointerInput(original) {
            detectTransformGestures { center, delta, scale, _ ->
                zoom = zoom.transform(size.toSize(), original, center, delta, scale)
            }
        }, contentAlignment = Alignment.Center) {
        when {
            failed -> Text("Couldn’t open image. Hold to close.", color = Color.White)
            drawable == null -> CircularProgressIndicator(color = Color.White)
            else -> Canvas(Modifier.fillMaxSize()) {
                val scale = fitScale(size, original) * zoom.scale
                val middle = center + zoom.pan
                // Light paper keeps black ink legible. Dark paper already fills the window.
                if (!dark) drawRect(paper, middle - Offset(original.width, original.height) * (scale / 2),
                    original * scale)
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.withSave {
                        translate(middle.x, middle.y)
                        scale(scale, scale)
                        translate(-original.width / 2, -original.height / 2)
                        drawable.draw(this)
                    }
                }
            }
        }
    }
}
