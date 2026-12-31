package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.model.MediaItem

@Composable
internal fun MediaGrid(
    media: List<MediaItem>,
    images: ImageCache,
    onOpenTile: (Int) -> Unit,
    onOpenReader: () -> Unit,
) {
    val items = media.take(4)
    val stillCount = items.count { !it.isVideo }
    val gap = Space.xs
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(TileShape),
    ) {
        when (items.size) {
            1 -> {
                val item = items[0]
                val ratio = (item.aspect ?: 1.5f).coerceIn(0.75f, 2.0f)
                MediaTile(
                    item = item,
                    images = images,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(ratio),
                    onClick = { onOpenTile(0) },
                )
            }
            2 -> {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    items.forEachIndexed { idx, item ->
                        MediaTile(
                            item = item,
                            images = images,
                            modifier = Modifier
                                .weight(1f)
                                .aspectRatio(0.95f),
                            onClick = { onOpenTile(idx) },
                        )
                    }
                }
            }
            3 -> {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(210.dp),
                    horizontalArrangement = Arrangement.spacedBy(gap),
                ) {
                    MediaTile(
                        item = items[0],
                        images = images,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize(),
                        onClick = { onOpenTile(0) },
                    )
                    Column(
                        Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        MediaTile(
                            item = items[1],
                            images = images,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            onClick = { onOpenTile(1) },
                        )
                        MediaTile(
                            item = items[2],
                            images = images,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            onClick = { onOpenTile(2) },
                        )
                    }
                }
            }
            else -> {
                Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        MediaTile(
                            item = items[0],
                            images = images,
                            modifier = Modifier
                                .weight(1f)
                                .aspectRatio(1.35f),
                            onClick = { onOpenTile(0) },
                        )
                        MediaTile(
                            item = items[1],
                            images = images,
                            modifier = Modifier
                                .weight(1f)
                                .aspectRatio(1.35f),
                            onClick = { onOpenTile(1) },
                        )
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        MediaTile(
                            item = items[2],
                            images = images,
                            modifier = Modifier
                                .weight(1f)
                                .aspectRatio(1.35f),
                            onClick = { onOpenTile(2) },
                        )
                        MediaTile(
                            item = items[3],
                            images = images,
                            modifier = Modifier
                                .weight(1f)
                                .aspectRatio(1.35f),
                            onClick = { onOpenTile(3) },
                        )
                    }
                }
            }
        }

        // Single quiet 1-tap Reader Mode pill at BottomEnd of the media grid (48dp hit target).
        if (stillCount > 0) {
            val scheme = MaterialTheme.colorScheme
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(width = if (stillCount > 1) 108.dp else 92.dp, height = TouchMin)
                    .clickable(role = Role.Button, onClick = onOpenReader)
                    .padding(end = Space.sm, bottom = Space.sm)
                    .semantics {
                        contentDescription = if (stillCount > 1) "Read text in $stillCount images" else "Read text in image"
                    },
                contentAlignment = Alignment.BottomEnd,
            ) {
                Surface(
                    shape = PillShape,
                    color = scheme.inverseSurface,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = Space.md, vertical = 7.dp),
                    ) {
                        ScrollIcon(
                            icon = ScrollIcons.Read,
                            contentDescription = null,
                            tint = scheme.inverseOnSurface,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(Space.xs))
                        Text(
                            text = if (stillCount > 1) "Read · $stillCount" else "Read",
                            style = MaterialTheme.typography.labelLarge,
                            color = scheme.inverseOnSurface,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun MediaTile(
    item: MediaItem,
    images: ImageCache,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val load = rememberMedia(item, images, full = false)
    val bmp = load.bitmap
    Box(
        modifier = modifier
            .background(scheme.surfaceContainerHigh)
            .clickable(onClick = onClick),
    ) {
        if (bmp != null) {
            Image(
                bitmap = bmp,
                contentDescription = item.alt ?: "Attached image",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        MediaRetry(load, Modifier.align(Alignment.Center))
        if (item.isVideo && !load.failed) {
            Surface(
                shape = PillShape,
                color = scheme.inverseSurface.copy(alpha = 0.85f),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(Space.sm),
            ) {
                Text(
                    text = "VIDEO",
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.inverseOnSurface,
                    modifier = Modifier.padding(horizontal = Space.md, vertical = Space.xs),
                )
            }
        }
    }
}
