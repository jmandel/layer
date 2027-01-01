package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mandel.layer.design.ArtShape
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.model.Author
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.SpanKind

@Composable
internal fun ContextLine(icon: Int, text: String, avatarSize: Dp) {
    val scheme = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Space.xs),
    ) {
        Box(Modifier.width(avatarSize), contentAlignment = Alignment.CenterEnd) {
            ScrollIcon(
                icon,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(HeaderGap))
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal val HeaderGap = 12.dp

/**
 * Compact two-line author masthead: avatar · name / @handle · time, network glyph at the end.
 * Avatar + names form one ≥48 dp target that opens the author's profile; the rest of the row
 * still opens the post.
 */
@Composable
internal fun AuthorHeader(
    post: Post,
    images: ImageCache,
    nowMs: Long,
    avatarSize: Dp,
    onOpenAuthor: () -> Unit,
    authorBadge: Boolean = false,
    collapsed: Boolean = false,
    toggleBranch: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val name = post.author.name.ifBlank { post.author.handle }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = TouchMin),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = TouchMin)
                .clip(TileShape)
                .clickable(role = Role.Button, onClickLabel = "Open profile", onClick = onOpenAuthor)
                .padding(end = Space.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AuthorAvatar(author = post.author, images = images, size = avatarSize)
            Spacer(Modifier.width(HeaderGap))
            Column {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 20.sp,
                    ),
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val handle = post.author.handle.removePrefix("@")
                    if (handle.isNotBlank()) {
                        Text(
                            text = "@$handle",
                            style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 18.sp),
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
            }
        }
        if (authorBadge) {
            Surface(shape = PillShape, color = scheme.secondaryContainer) {
                Text("Author", Modifier.padding(horizontal = Space.sm, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall, color = scheme.onSecondaryContainer)
            }
        } else {
            Text(
                Format.relativeTime(post.createdAtMs, nowMs),
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = scheme.onSurfaceVariant,
                maxLines = 1,
            )
            Spacer(Modifier.width(Space.sm))
            ScrollIcon(
                icon = if (post.network == Network.BLUESKY) ScrollIcons.Bluesky else ScrollIcons.X,
                contentDescription = post.network.label,
                tint = scheme.onSurfaceVariant.copy(alpha = 0.8f),
                modifier = Modifier.size(18.dp),
            )
        }
        if (toggleBranch != null) {
            LayerIconButton(
                if (collapsed) ScrollIcons.Unfold else ScrollIcons.Collapse,
                if (collapsed) "Expand replies" else "Collapse replies",
                onClick = toggleBranch,
            )
        }
    }
}

@Suppress("DEPRECATION")
@Composable
internal fun PostBodyText(
    post: Post,
    focused: Boolean,
    onOpenPost: () -> Unit,
    onOpenMention: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val linkColor = scheme.primary
    val annotated = remember(post.text, post.spans, post.network, linkColor) {
        buildAnnotatedString {
            append(post.text)
            for (s in post.spans) {
                val start = s.start.coerceIn(0, post.text.length)
                val end = s.end.coerceIn(start, post.text.length)
                if (end <= start) continue
                addStyle(SpanStyle(color = linkColor), start, end)
                if (s.kind == SpanKind.MENTION) {
                    addStringAnnotation(tag = "MENTION", annotation = s.target, start = start, end = end)
                } else {
                    val targetUrl = if (s.target.startsWith("https://") || s.target.startsWith("http://")) {
                        s.target
                    } else {
                        when (s.kind) {
                            SpanKind.LINK -> s.target
                            SpanKind.TAG -> if (post.network == Network.BLUESKY) {
                                "https://bsky.app/hashtag/${s.target.removePrefix("#")}"
                            } else {
                                "https://x.com/hashtag/${s.target.removePrefix("#")}"
                            }
                            SpanKind.MENTION -> s.target
                        }
                    }
                    addStringAnnotation(tag = "URL", annotation = targetUrl, start = start, end = end)
                }
            }
        }
    }
    val textStyle = MaterialTheme.typography.bodyLarge.copy(
        fontSize = if (focused) 18.sp else 16.sp,
        lineHeight = if (focused) 28.sp else 24.sp,
        color = scheme.onSurface,
    )
    if (post.spans.isEmpty()) {
        Text(text = post.text, style = textStyle)
    } else {
        ClickableText(
            text = annotated,
            style = textStyle,
            onClick = { offset ->
                val mention = annotated.getStringAnnotations(tag = "MENTION", start = offset, end = offset).firstOrNull()
                if (mention != null) {
                    onOpenMention(mention.item)
                    return@ClickableText
                }
                val ann = annotated.getStringAnnotations(tag = "URL", start = offset, end = offset).firstOrNull()
                if (ann != null) onOpenUrl(ann.item) else onOpenPost()
            },
        )
    }
}

@Composable
fun AuthorAvatar(
    author: Author,
    images: ImageCache,
    size: Dp,
) {
    val scheme = MaterialTheme.colorScheme
    val bitmap = rememberRemoteImage(author.avatarUrl, images, maxDim = 192)
    Box(
        modifier = Modifier
            .size(size)
            .clip(ArtShape)
            .background(scheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = "${author.name} avatar",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                text = Format.initials(author.name, author.handle),
                style = MaterialTheme.typography.labelLarge,
                color = scheme.onSurfaceVariant,
            )
        }
    }
}
