package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.model.Post

@Composable
internal fun PostRow(
    post: Post,
    saved: Boolean,
    images: ImageCache,
    gutter: Dp,
    nowMs: Long,
    actions: PostActions,
    selected: Boolean = false,
    focused: Boolean = false,
    showDivider: Boolean = true,
    imageMatchSnippet: String? = null,
    threadCount: Int = 1,
    article: Boolean = false,
    hideHeader: Boolean = false,
    authorBadge: Boolean = false,
    collapsed: Boolean = false,
    toggleBranch: (() -> Unit)? = null,
    open: (Post) -> Unit = actions::onOpenPost,
    // A 2 dp line in the gutter links the ancestors, focus and continuations.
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
    val avatarSize = 40.dp

    // Editorial layout: a compact author masthead on top, then body, media, quote, link card
    // and actions all spanning the full gutter-to-gutter rail. No permanent avatar column, so a
    // 360 dp cover screen reads at 328 dp instead of ~268 dp. Content is capped at a calm
    // reading measure and centred if a single pane is ever wider than that.
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (selected) scheme.surfaceContainerLow else Color.Transparent)
            .semantics { this.selected = selected }
            .drawBehind {
                if (selected) drawLine(scheme.primary, Offset.Zero, Offset(0f, size.height), 6.dp.toPx())
            }
            .clickable(enabled = !focused, onClickLabel = "Open post") { open(post) }
            .padding(start = gutter, end = gutter, top = topPad, bottom = bottomPad),
        contentAlignment = Alignment.TopCenter,
    ) {
      Column(
          modifier = Modifier
              .widthIn(max = ReadingMeasureMax)
              .fillMaxWidth(),
      ) {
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
            if (!hideHeader) {
                val reposter = post.repostedBy
                val replyTo = post.replyToHandle?.removePrefix("@")?.takeIf { showReplyContext && it.isNotBlank() }
                if (reposter != null) {
                    ContextLine(
                        icon = ScrollIcons.Repost,
                        text = "Reposted by ${reposter.name.ifBlank { reposter.handle }}",
                        avatarSize = avatarSize,
                    )
                } else if (replyTo != null) {
                    ContextLine(
                        icon = ScrollIcons.Reply,
                        text = "Replying to @$replyTo",
                        avatarSize = avatarSize,
                    )
                }

                AuthorHeader(
                    post = post,
                    images = images,
                    nowMs = nowMs,
                    avatarSize = avatarSize,
                    authorBadge = authorBadge,
                    collapsed = collapsed,
                    toggleBranch = toggleBranch,
                    onOpenAuthor = { actions.onOpenAuthor(post.author) },
                )
            }
        }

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
                if (threadCount > 1) {
                    Row(Modifier.padding(vertical = Space.xs), verticalAlignment = Alignment.CenterVertically) {
                        ScrollIcon(ScrollIcons.Thread, null, Modifier.size(18.dp), scheme.primary)
                        Spacer(Modifier.width(Space.sm))
                        Text("Thread · $threadCount posts", style = MaterialTheme.typography.labelMedium,
                            color = scheme.primary)
                    }
                }

                // In Article mode the only per-paragraph control is the bookmark.
                Row(Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        if (post.text.isNotBlank()) {
                            Spacer(Modifier.height(Space.xs))
                            PostBodyText(
                                post = post,
                                focused = focused || article,
                                onOpenPost = { if (!focused) open(post) },
                                onOpenMention = { target -> actions.onOpenMention(post.network, target) },
                                onOpenUrl = actions.onOpenUrl,
                            )
                        }
                    }
                    if (article) {
                        LayerIconButton(
                            if (saved) ScrollIcons.BookmarkFilled else ScrollIcons.Bookmark,
                            if (saved) "Remove from Saved" else "Save post",
                            onClick = { actions.onToggleSaved(post) },
                            tint = if (saved) scheme.primary else scheme.onSurfaceVariant,
                        )
                    }
                }

                // Media grid
                if (post.media.isNotEmpty()) {
                    Spacer(Modifier.height(Space.sm))
                    MediaGrid(
                        media = post.media,
                        images = images,
                        onOpenTile = { idx -> actions.onOpenMedia(post, idx, false) },
                        onOpenReader = { actions.onOpenMedia(post, 0, true) },
                    )
                }

                // Quiet match explanation when a Saved search hits inside an image's OCR or Gemini Nano description
                if (!imageMatchSnippet.isNullOrBlank()) {
                    Spacer(Modifier.height(Space.xs))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ScrollIcon(ScrollIcons.Read, null, Modifier.size(18.dp), scheme.primary)
                        Spacer(Modifier.width(Space.sm))
                        Text("In image", style = MaterialTheme.typography.labelMedium, color = scheme.primary)
                    }
                    Text(
                        text = imageMatchSnippet,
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
                        onOpenAuthor = { actions.onOpenAuthor(post.quote.author) },
                        onClick = {
                            if (post.quote.url.isNotBlank()) actions.onOpenUrl(post.quote.url)
                        },
                    )
                }

                // Link preview card
                if (post.card != null && post.quote == null) {
                    Spacer(Modifier.height(Space.sm))
                    LinkCardView(
                        card = post.card,
                        images = images,
                        onClick = { actions.onOpenUrl(post.card.url) },
                    )
                }

            if (!article) {
                // Full-width 5-slot action bar. Its 48 dp hit boxes bleed into the gutter so the
                // first icon sits exactly on the text rail and the last on the right rail.
                Spacer(Modifier.height(Space.xs))
                ActionRow(
                    post = post,
                    saved = saved,
                    onReply = { actions.onReply(post) },
                    onToggleRepost = { actions.onToggleRepost(post) },
                    onToggleLike = { actions.onToggleLike(post) },
                    onToggleSaved = { actions.onToggleSaved(post) },
                    onShare = { actions.onShare(post) },
                    onOpenInX = { actions.onOpenInX(post) },
                    modifier = Modifier.bleedHorizontal(ActionBleed),
                )
            }
        }
      }
    }
    if (showDivider) {
        HorizontalDivider(Modifier.padding(horizontal = gutter), thickness = 1.dp, color = scheme.outlineVariant.copy(alpha = 0.6f))
    }
}

/** Widest a post's column of text/media ever gets; beyond this, lines get too long to read. */
internal val ReadingMeasureMax = 600.dp

/** Thread rail stroke. */
internal val RailWidth = 2.dp

/** How far action hit boxes extend past the text rail (icon inset inside its 48 dp slot). */
internal val ActionBleed = 12.dp

/** Lets a child lay out [amount] wider on each side than its parent's padded bounds. */
internal fun Modifier.bleedHorizontal(amount: Dp): Modifier = layout { measurable, constraints ->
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
