package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post

@Composable
internal fun ActionRow(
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
                icon = ScrollIcons.Reply,
                label = Format.compactCount(counts?.replies ?: 0),
                description = "Reply",
                tint = scheme.onSurfaceVariant,
                onClick = onReply,
                modifier = Modifier.weight(1f),
            )
            ActionSlot(
                icon = ScrollIcons.Repost,
                label = Format.compactCount(counts?.reposts ?: 0),
                description = if (viewer?.isReposted == true) "Undo repost" else "Repost",
                tint = if (viewer?.isReposted == true) scheme.primary else scheme.onSurfaceVariant,
                onClick = onToggleRepost,
                modifier = Modifier.weight(1f),
            )
            ActionSlot(
                icon = if (viewer?.isLiked == true) ScrollIcons.HeartFilled else ScrollIcons.Heart,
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
                    color = Color.Transparent,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(vertical = Space.sm),
                    ) {
                        ScrollIcon(
                            ScrollIcons.OpenExternal,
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

        // Slot 4: Save to Scroll (universal across both networks + optional Layer sync)
        ActionSlot(
            icon = if (saved) ScrollIcons.BookmarkFilled else ScrollIcons.Bookmark,
            label = "",
            description = if (saved) "Remove from Saved" else "Save post",
            tint = if (saved) scheme.primary else scheme.onSurfaceVariant,
            onClick = onToggleSaved,
            modifier = Modifier.weight(1f),
        )
        // Slot 5: Share link — end-aligned so its icon sits on the right rail.
        ActionSlot(
            icon = ScrollIcons.Share,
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
internal fun ActionSlot(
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
        ScrollIcon(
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
