package dev.mandel.layer.leaf.core

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size

// The image is fitted before zoom. Pan is measured from the center in viewport pixels.
internal data class Zoom(val scale: Float = 1f, val pan: Offset = Offset.Zero) {
    fun transform(window: Size, image: Size, focus: Offset, drag: Offset, factor: Float): Zoom {
        if (window.isEmpty() || image.isEmpty()) return Zoom()
        val next = (scale * factor).coerceIn(1f, 6f)
        if (next == 1f) return Zoom()
        val pivot = focus - Offset(window.width / 2, window.height / 2)
        val moved = pivot + (pan - pivot) * (next / scale) + drag
        val fit = fitScale(window, image) * next
        val x = ((image.width * fit - window.width) / 2).coerceAtLeast(0f)
        val y = ((image.height * fit - window.height) / 2).coerceAtLeast(0f)
        return Zoom(next, Offset(if (x == 0f) 0f else moved.x.coerceIn(-x, x),
            if (y == 0f) 0f else moved.y.coerceIn(-y, y)))
    }
}

internal fun fitScale(window: Size, image: Size) =
    minOf(window.width / image.width, window.height / image.height)
