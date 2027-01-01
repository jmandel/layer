package dev.mandel.layer.reed.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mandel.layer.design.ArtShape
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.reed.model.Author
import dev.mandel.layer.reed.model.LinkCard
import dev.mandel.layer.reed.model.MediaItem
import dev.mandel.layer.reed.model.Network
import dev.mandel.layer.reed.model.Post
import dev.mandel.layer.reed.model.QuotePost
import dev.mandel.layer.reed.model.SpanKind

@Composable
fun PostRow(
    post: Post,
    saved: Boolean,
    images: ImageCache,
    gutter: Dp,
    nowMs: Long,
    onOpenPost: (Post) -> Unit,
    onOpenAuthor: (Author) -> Unit,
    onOpenMention: (Network, String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenMedia: (Post, Int, Boolean) -> Unit,
    onReply: (Post) -> Unit,
    onToggleRepost: (Post) -> Unit,
    onToggleLike: (Post) -> Unit,
    onToggleSaved: (Post) -> Unit,
    onShare: (Post) -> Unit,
    onOpenInX: (Post) -> Unit,
    focused: Boolean = false,
    showDivider: Boolean = true,
    imageMatchSnippet: String? = null,
    // Thread rail: a quiet 2 dp line in the left gutter linking consecutive posts of one
    // conversation (ThreadPane ancestors → focus). Standalone feed posts never draw it.
    railAbove: Boolean = false,
    railBelow: Boolean = false,
    // "Replying to @x" is redundant when the parent is already on screen (thread view).
    showReplyContext: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val topPad = Space.md
    val bottomPad = Space.xs
    val railColor = scheme.outlineVariant
    val railX = -(gutter / 2)
    val avatarSize = if (focused) 40.dp else 36.dp

    // Editorial layout: a compact author masthead on top, then body, media, quote, link card
    // and actions all spanning the full gutter-to-gutter rail. No permanent avatar column, so a
    // 360 dp cover screen reads at 328 dp instead of ~268 dp. Content is capped at a calm
    // reading measure and centred if a single pane is ever wider than that.
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (focused) scheme.surfaceContainerLowest else scheme.surface)
            .clickable(onClickLabel = "Open post") { onOpenPost(post) }
            .padding(start = gutter, end = gutter, top = topPad, bottom = bottomPad),
        contentAlignment = Alignment.TopCenter,
    ) {
      Column(
          modifier = Modifier
              .widthIn(max = ReadingMeasureMax)
              .fillMaxWidth(),
      ) {
        // ── Masthead: optional provenance line + author header ──────────────────────────
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .drawBehind {
                    if (!railAbove && !railBelow) return@drawBehind
                    val x = railX.toPx()
                    val w = RailWidth.toPx()
                    // Header row is the last child and at least TouchMin tall: its centre is the avatar centre.
                    val avatarCenterY = (size.height - (TouchMin / 2).toPx()).coerceAtLeast(0f)
                    if (railAbove) {
                        drawLine(railColor, Offset(x, -topPad.toPx()), Offset(x, avatarCenterY), w, StrokeCap.Round)
                    }
                    if (railBelow) {
                        drawLine(railColor, Offset(x, avatarCenterY), Offset(x, size.height), w, StrokeCap.Round)
                    }
                },
        ) {
            val reposter = post.repostedBy
            val replyTo = post.replyToHandle?.removePrefix("@")?.takeIf { showReplyContext && it.isNotBlank() }
            if (reposter != null) {
                ContextLine(
                    icon = ReedIcons.Repost,
                    text = "Reposted by ${reposter.name.ifBlank { reposter.handle }}",
                    avatarSize = avatarSize,
                )
            } else if (replyTo != null) {
                ContextLine(
                    icon = ReedIcons.Reply,
                    text = "Replying to @$replyTo",
                    avatarSize = avatarSize,
                )
            }

            AuthorHeader(
                post = post,
                images = images,
                nowMs = nowMs,
                avatarSize = avatarSize,
                onOpenAuthor = { onOpenAuthor(post.author) },
            )
        }

        // ── Full-width body ─────────────────────────────────────────────────────────────
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .drawBehind {
                    if (!railBelow) return@drawBehind
                    val x = railX.toPx()
                    drawLine(
                        railColor,
                        Offset(x, 0f),
                        Offset(x, size.height + bottomPad.toPx()),
                        RailWidth.toPx(),
                        StrokeCap.Butt,
                    )
                },
        ) {
                // Body text
                if (post.text.isNotBlank()) {
                    Spacer(Modifier.height(Space.xs))
                    PostBodyText(
                        post = post,
                        focused = focused,
                        onOpenPost = { onOpenPost(post) },
                        onOpenMention = { target -> onOpenMention(post.network, target) },
                        onOpenUrl = onOpenUrl,
                    )
                }

                // Media grid
                if (post.media.isNotEmpty()) {
                    Spacer(Modifier.height(Space.sm))
                    MediaGrid(
                        media = post.media,
                        images = images,
                        onOpenTile = { idx -> onOpenMedia(post, idx, false) },
                        onOpenReader = { onOpenMedia(post, 0, true) },
                    )
                }

                // Quiet match explanation when a Saved search hits inside an image's OCR or Gemini Nano description
                if (!imageMatchSnippet.isNullOrBlank()) {
                    Spacer(Modifier.height(Space.xs))
                    Text(
                        text = "In image: $imageMatchSnippet",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Quote card
                if (post.quote != null) {
                    Spacer(Modifier.height(Space.sm))
                    QuoteCardView(
                        quote = post.quote,
                        images = images,
                        onOpenAuthor = { onOpenAuthor(post.quote.author) },
                        onClick = {
                            if (post.quote.url.isNotBlank()) onOpenUrl(post.quote.url)
                        },
                    )
                }

                // Link preview card
                if (post.card != null && post.quote == null) {
                    Spacer(Modifier.height(Space.sm))
                    LinkCardView(
                        card = post.card,
                        images = images,
                        onClick = { onOpenUrl(post.card.url) },
                    )
                }

            // Full-width 5-slot action bar. Its 48 dp hit boxes bleed into the gutter so the
            // first icon sits exactly on the text rail and the last on the right rail.
            Spacer(Modifier.height(Space.xs))
            ActionRow(
                post = post,
                saved = saved,
                onReply = { onReply(post) },
                onToggleRepost = { onToggleRepost(post) },
                onToggleLike = { onToggleLike(post) },
                onToggleSaved = { onToggleSaved(post) },
                onShare = { onShare(post) },
                onOpenInX = { onOpenInX(post) },
                modifier = Modifier.bleedHorizontal(ActionBleed),
            )
        }
      }
    }
    if (showDivider) {
        HorizontalDivider(thickness = 1.dp, color = scheme.outlineVariant.copy(alpha = 0.6f))
    }
}

/** Widest a post's column of text/media ever gets; beyond this, lines get too long to read. */
private val ReadingMeasureMax = 600.dp

/** Thread rail stroke. */
private val RailWidth = 2.dp

/** How far action hit boxes extend past the text rail (icon inset inside its 48 dp slot). */
private val ActionBleed = 12.dp

/** Lets a child lay out [amount] wider on each side than its parent's padded bounds. */
private fun Modifier.bleedHorizontal(amount: Dp): Modifier = layout { measurable, constraints ->
    val extra = amount.roundToPx() * 2
    if (!constraints.hasBoundedWidth) {
        val p = measurable.measure(constraints)
        return@layout layout(p.width, p.height) { p.place(0, 0) }
    }
    val p = measurable.measure(
        constraints.copy(
            minWidth = constraints.minWidth + extra,
            maxWidth = constraints.maxWidth + extra,
        ),
    )
    layout(p.width - extra, p.height) { p.place(-extra / 2, 0) }
}

/**
 * Quiet provenance line ("Reposted by …", "Replying to @…"). The glyph is centred over the
 * avatar and the text starts on the display-name line, so it reads as part of the masthead.
 */
@Composable
private fun ContextLine(icon: Int, text: String, avatarSize: Dp) {
    val scheme = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Space.xs),
    ) {
        Box(Modifier.width(avatarSize), contentAlignment = Alignment.CenterEnd) {
            ReedIcon(
                icon,
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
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

private val HeaderGap = 10.dp

/**
 * Compact two-line author masthead: avatar · name / @handle · time, network glyph at the end.
 * Avatar + names form one ≥48 dp target that opens the author's profile; the rest of the row
 * still opens the post.
 */
@Composable
private fun AuthorHeader(
    post: Post,
    images: ImageCache,
    nowMs: Long,
    avatarSize: Dp,
    onOpenAuthor: () -> Unit,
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
                .weight(1f, fill = false)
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
                    val timeStr = Format.relativeTime(post.createdAtMs, nowMs)
                    if (timeStr.isNotEmpty()) {
                        Text(
                            text = if (handle.isNotBlank()) " · $timeStr" else timeStr,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                lineHeight = 18.sp,
                                fontFeatureSettings = "tnum",
                            ),
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        ReedIcon(
            icon = if (post.network == Network.BLUESKY) ReedIcons.Bluesky else ReedIcons.X,
            contentDescription = post.network.label,
            tint = scheme.onSurfaceVariant.copy(alpha = 0.8f),
            modifier = Modifier.size(16.dp),
        )
    }
}

@Suppress("DEPRECATION")
@Composable
private fun PostBodyText(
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
        fontSize = if (focused) 17.sp else 16.sp,
        lineHeight = if (focused) 25.sp else 24.sp,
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
private fun ActionRow(
    post: Post,
    saved: Boolean,
    onReply: () -> Unit,
    onToggleRepost: () -> Unit,
    onToggleLike: () -> Unit,
    onToggleSaved: () -> Unit,
    onShare: () -> Unit,
    onOpenInX: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = TouchMin),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (post.network == Network.BLUESKY) {
            val counts = post.counts
            val viewer = post.viewer
            ActionSlot(
                icon = ReedIcons.Reply,
                label = Format.compactCount(counts?.replies ?: 0),
                description = "Reply",
                tint = scheme.onSurfaceVariant,
                onClick = onReply,
                modifier = Modifier.weight(1f),
            )
            ActionSlot(
                icon = ReedIcons.Repost,
                label = Format.compactCount(counts?.reposts ?: 0),
                description = if (viewer?.isReposted == true) "Undo repost" else "Repost",
                tint = if (viewer?.isReposted == true) scheme.primary else scheme.onSurfaceVariant,
                onClick = onToggleRepost,
                modifier = Modifier.weight(1f),
            )
            ActionSlot(
                icon = if (viewer?.isLiked == true) ReedIcons.HeartFilled else ReedIcons.Heart,
                label = Format.compactCount(counts?.likes ?: 0),
                description = if (viewer?.isLiked == true) "Unlike" else "Like",
                tint = if (viewer?.isLiked == true) scheme.primary else scheme.onSurfaceVariant,
                onClick = onToggleLike,
                modifier = Modifier.weight(1f),
            )
        } else {
            // Slots 1–3 on X: explicit honest handoff to live X session for replies/likes/reposts.
            Box(
                modifier = Modifier
                    .weight(3f)
                    .heightIn(min = TouchMin)
                    .clickable(role = Role.Button, onClick = onOpenInX)
                    .padding(start = ActionBleed),
                contentAlignment = Alignment.CenterStart,
            ) {
                Surface(
                    shape = PillShape,
                    color = scheme.surfaceContainerHigh,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = Space.md, vertical = Space.sm),
                    ) {
                        ReedIcon(
                            ReedIcons.OpenExternal,
                            contentDescription = null,
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(Space.sm))
                        Text(
                            text = "Open in X",
                            style = MaterialTheme.typography.labelMedium,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // Slot 4: Save to Reed (universal across both networks + optional Layer sync)
        ActionSlot(
            icon = if (saved) ReedIcons.BookmarkFilled else ReedIcons.Bookmark,
            label = "",
            description = if (saved) "Remove from Saved" else "Save post",
            tint = if (saved) scheme.primary else scheme.onSurfaceVariant,
            onClick = onToggleSaved,
            modifier = Modifier.weight(1f),
        )
        // Slot 5: Share link — end-aligned so its icon sits on the right rail.
        ActionSlot(
            icon = ReedIcons.Share,
            label = "",
            description = "Share post",
            tint = scheme.onSurfaceVariant,
            onClick = onShare,
            modifier = Modifier.weight(1f),
            alignEnd = true,
        )
    }
}

/**
 * One weighted ≥48 dp action column. Icons start ~[ActionBleed] into the slot (2 dp less, to
 * cancel the vector glyphs' built-in inset) so, with the row bled by the same amount, the reply
 * glyph lines up optically with the post's text rail and every row's counts form stable columns.
 */
@Composable
private fun ActionSlot(
    icon: Int,
    label: String,
    description: String,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    alignEnd: Boolean = false,
) {
    Row(
        modifier = modifier
            .heightIn(min = TouchMin)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = ActionBleed - 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (alignEnd) Arrangement.End else Arrangement.Start,
    ) {
        ReedIcon(
            icon = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
        if (label.isNotEmpty()) {
            Spacer(Modifier.width(Space.xs))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = tint,
                maxLines = 1,
            )
        }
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

@Composable
private fun MediaGrid(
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
                    .size(width = if (stillCount > 1) 88.dp else 72.dp, height = TouchMin)
                    .clickable(role = Role.Button, onClick = onOpenReader)
                    .padding(end = Space.sm, bottom = Space.sm)
                    .semantics {
                        contentDescription = if (stillCount > 1) "Read text in $stillCount images" else "Read text in image"
                    },
                contentAlignment = Alignment.BottomEnd,
            ) {
                Surface(
                    shape = PillShape,
                    color = scheme.inverseSurface.copy(alpha = 0.86f),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = Space.sm, vertical = Space.xs),
                    ) {
                        ReedIcon(
                            icon = ReedIcons.Read,
                            contentDescription = null,
                            tint = scheme.inverseOnSurface,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(Space.xs))
                        Text(
                            text = if (stillCount > 1) "Read · $stillCount" else "Read",
                            style = MaterialTheme.typography.labelSmall,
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
private fun MediaTile(
    item: MediaItem,
    images: ImageCache,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val bmp = rememberRemoteImage(item.thumbUrl, images, maxDim = 960)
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
        if (item.isVideo) {
            Surface(
                shape = PillShape,
                color = scheme.inverseSurface.copy(alpha = 0.85f),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(Space.sm),
            ) {
                Text(
                    text = "VIDEO",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.inverseOnSurface,
                    modifier = Modifier.padding(horizontal = Space.md, vertical = Space.xs),
                )
            }
        }
        if (!item.alt.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = scheme.inverseSurface.copy(alpha = 0.85f),
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(Space.sm),
            ) {
                Text(
                    text = "ALT",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.inverseOnSurface,
                    modifier = Modifier.padding(horizontal = Space.sm, vertical = Space.xs),
                )
            }
        }
    }
}

@Composable
private fun QuoteCardView(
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
            .border(1.dp, scheme.outlineVariant, TileShape)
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
private fun LinkCardView(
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
    var bmp by remember(url) { mutableStateOf(images.peek(url)) }
    LaunchedEffect(url) {
        if (!url.isNullOrBlank() && bmp == null) {
            bmp = images.load(url, maxDim)
        }
    }
    return bmp
}
