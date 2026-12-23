package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.model.LinkCard
import dev.mandel.layer.scroll.model.QuotePost

@Composable
internal fun QuoteCardView(
    quote: QuotePost,
    images: ImageCache,
    onOpenAuthor: () -> Unit,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(TileShape)
            .background(scheme.surfaceContainerLow)
            .clickable(onClick = onClick)
            .padding(start = Space.md, end = Space.md, bottom = Space.md),
    ) {
        // 48 dp author target; its vertical slack doubles as the card's top padding.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .heightIn(min = TouchMin)
                .clickable(role = Role.Button, onClickLabel = "Open profile", onClick = onOpenAuthor),
        ) {
            AuthorAvatar(author = quote.author, images = images, size = 24.dp)
            Spacer(Modifier.width(Space.sm))
            Text(
                text = quote.author.name.ifBlank { quote.author.handle },
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (quote.author.handle.isNotBlank()) {
                Spacer(Modifier.width(Space.xs))
                Text(
                    text = "@${quote.author.handle.removePrefix("@")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (quote.text.isNotBlank()) {
            Text(
                text = quote.text,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurface,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun LinkCardView(
    card: LinkCard,
    images: ImageCache,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val thumb = rememberRemoteImage(card.thumbUrl, images, maxDim = 640)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(TileShape)
            .background(scheme.surfaceContainerLow)
            .border(1.dp, scheme.outlineVariant, TileShape)
            .clickable(onClick = onClick),
    ) {
        if (!card.thumbUrl.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1.9f)
                    .background(scheme.surfaceContainerHigh),
            ) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb,
                        contentDescription = card.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        Column(Modifier.padding(Space.md)) {
            val host = Format.hostOf(card.url)
            if (host.isNotBlank()) {
                Text(
                    text = host,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(Space.xs))
            }
            if (card.title.isNotBlank()) {
                Text(
                    text = card.title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = scheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (card.description.isNotBlank()) {
                Spacer(Modifier.height(Space.xs))
                Text(
                    text = card.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun rememberRemoteImage(
    url: String?,
    images: ImageCache,
    maxDim: Int = 960,
): ImageBitmap? {
    var bmp by remember(url, maxDim) { mutableStateOf(images.peek(url, maxDim)) }
    LaunchedEffect(url, maxDim) {
        if (!url.isNullOrBlank() && bmp == null) {
            bmp = images.load(url, maxDim)
        }
    }
    return bmp
}
