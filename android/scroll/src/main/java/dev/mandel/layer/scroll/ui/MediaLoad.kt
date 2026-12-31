package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.model.MediaItem

@Stable
internal class MediaLoad(initial: ImageBitmap?) {
    var bitmap by mutableStateOf(initial)
    var failed by mutableStateOf(false)
    var attempt by mutableIntStateOf(0)
}

@Composable
internal fun rememberMedia(item: MediaItem, images: ImageCache, full: Boolean): MediaLoad {
    val state = remember(item.url, item.thumbUrl, full) {
        MediaLoad(images.peek(item.url, 2560) ?: images.peek(item.thumbUrl, 960))
    }
    LaunchedEffect(state, state.attempt) {
        if (full && images.peek(item.url, 2560) == null) {
            images.load(item.url, 2560)?.let { state.bitmap = it }
        }
        if (state.bitmap == null && (!full || item.url != item.thumbUrl)) {
            state.bitmap = images.load(item.thumbUrl, 960)
        }
        state.failed = state.bitmap == null
    }
    return state
}

@Composable
internal fun MediaRetry(state: MediaLoad, modifier: Modifier = Modifier) {
    if (!state.failed) return
    Surface(modifier, shape = PillShape, color = MaterialTheme.colorScheme.surfaceContainer) {
        TextButton(
            onClick = { state.failed = false; state.attempt++ },
            modifier = Modifier.heightIn(min = TouchMin).padding(horizontal = Space.sm),
        ) { Text("Retry image") }
    }
}
