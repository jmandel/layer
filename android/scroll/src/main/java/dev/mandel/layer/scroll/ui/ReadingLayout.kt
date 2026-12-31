package dev.mandel.layer.scroll.ui

import dev.mandel.layer.design.TwoPaneMin
import dev.mandel.layer.scroll.ai.OcrReflow
import dev.mandel.layer.scroll.model.MediaItem

internal fun splitReader(width: Float) = width >= 600f
internal fun splitFeed(width: Float) = width >= TwoPaneMin.value

internal fun stillMedia(media: List<MediaItem>): List<MediaItem> = media.filterNot { it.isVideo }

internal fun stillIndex(media: List<MediaItem>, tile: Int): Int {
    if (media.getOrNull(tile)?.isVideo != false) return 0
    return media.take(tile).count { !it.isVideo }
}

internal fun readerText(raw: List<String?>): List<String?> {
    var previous: String? = null
    return raw.map { text ->
        if (text.isNullOrBlank()) text
        else {
            val result = previous?.let { OcrReflow.dedupePageOverlap(it, text) } ?: text
            previous = text
            result
        }
    }
}
