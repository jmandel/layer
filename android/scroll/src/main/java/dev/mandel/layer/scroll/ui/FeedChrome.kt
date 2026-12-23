package dev.mandel.layer.scroll.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.PillSearch
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.model.FeedFilter
import kotlinx.coroutines.flow.filter

@Stable
internal class CollapsingChrome(private val heightPx: Float) {
    var offsetPx by mutableFloatStateOf(0f)
    var pinned by mutableStateOf(false)

    val connection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (!pinned && heightPx > 0f) {
                offsetPx = (offsetPx + available.y).coerceIn(-heightPx, 0f)
            }
            return Offset.Zero
        }
    }

    suspend fun settle(atTop: Boolean) {
        if (pinned || heightPx <= 0f) {
            offsetPx = 0f
            return
        }
        val target = if (atTop || offsetPx > -heightPx / 2f) 0f else -heightPx
        if (offsetPx != target) {
            animate(offsetPx, target, animationSpec = tween(160)) { v, _ -> offsetPx = v }
        }
    }

    fun show() {
        offsetPx = 0f
    }
}

@Composable
internal fun FeedChromeBar(
    filter: FeedFilter,
    savedCount: Int,
    gutter: Dp,
    onSelectFilter: (FeedFilter) -> Unit,
    onTapTitle: () -> Unit,
    onRefresh: () -> Unit,
    onOpenSaved: () -> Unit,
    onOpenAccounts: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val endPad = (gutter - 12.dp).coerceAtLeast(4.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .background(scheme.surface)
            .padding(start = gutter, end = endPad),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = TouchMin)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onTapTitle,
                )
                .semantics {
                    heading()
                    customActions = listOf(
                        CustomAccessibilityAction("Refresh feed") {
                            onRefresh()
                            true
                        },
                    )
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = "Scroll",
                style = MaterialTheme.typography.titleLarge,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        SourceSwitch(
            selected = filter,
            onSelect = onSelectFilter,
        )
        Spacer(Modifier.width(Space.xs))
        LayerIconButton(
            icon = ScrollIcons.Bookmark,
            description = if (savedCount > 0) "Saved ($savedCount)" else "Saved",
            onClick = onOpenSaved,
        )
        LayerIconButton(
            icon = ScrollIcons.Account,
            description = "Accounts",
            onClick = onOpenAccounts,
        )
    }
}

@Composable
internal fun SourceSwitch(
    selected: FeedFilter,
    onSelect: (FeedFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .height(TouchMin)
            .drawBehind {
                drawRoundRect(scheme.surfaceContainerHigh, Offset(0f, 4.dp.toPx()),
                    androidx.compose.ui.geometry.Size(size.width, 40.dp.toPx()),
                    androidx.compose.ui.geometry.CornerRadius(20.dp.toPx()))
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FeedFilter.entries.forEach { option ->
            val isSelected = option == selected
            val desc = when (option) {
                FeedFilter.ALL -> "All sources"
                FeedFilter.BLUESKY -> "Bluesky only"
                FeedFilter.X -> "X only"
            }
            Box(
                modifier = Modifier
                    .size(TouchMin)
                    .selectable(isSelected, role = Role.Tab) { onSelect(option) }
                    .padding(horizontal = 1.dp, vertical = 7.dp)
                    .clip(PillShape)
                    .background(if (isSelected) scheme.secondaryContainer else Color.Transparent)
                    .semantics { contentDescription = desc },
                contentAlignment = Alignment.Center,
            ) {
                val fg = if (isSelected) scheme.onSecondaryContainer else scheme.onSurfaceVariant
                when (option) {
                    FeedFilter.ALL -> Text(
                        text = "All",
                        style = MaterialTheme.typography.labelMedium,
                        color = fg,
                        maxLines = 1,
                    )
                    FeedFilter.BLUESKY -> ScrollIcon(
                        icon = ScrollIcons.Bluesky,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(18.dp),
                    )
                    FeedFilter.X -> ScrollIcon(
                        icon = ScrollIcons.X,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun SavedChromeBar(
    query: String,
    totalSaved: Int,
    gutter: Dp,
    onBack: () -> Unit,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val edgePad = (gutter - 12.dp).coerceAtLeast(4.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .background(scheme.surface)
            .padding(start = edgePad, end = gutter, top = Space.xs, bottom = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LayerIconButton(
            icon = ScrollIcons.Back,
            description = "Back to Feed",
            tint = scheme.onSurface,
            onClick = onBack,
        )
        PillSearch(
            query = query,
            onQueryChange = onQueryChange,
            placeholder = if (totalSaved > 0) "Search $totalSaved saved" else "Search saved",
            modifier = Modifier.weight(1f),
        )
    }
}
