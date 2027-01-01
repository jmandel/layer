package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.BusyLine
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerTopBar
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.model.Author
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.ProfileState

@Composable
internal fun ProfilePane(
    listState: LazyListState,
    state: ProfileState,
    savedKeys: Set<String>,
    images: ImageCache,
    gutter: Dp,
    nowMs: Long,
    showBack: Boolean,
    onBack: () -> Unit,
    onToggleFollow: () -> Unit,
    onOpenInXProfile: () -> Unit,
    onLoadMore: () -> Unit,
    actions: PostActions,
) {
    val scheme = MaterialTheme.colorScheme
    val p = state.profile
    val avatarAuthor = remember(p) {
        Author(network = p.network, id = p.id, handle = p.handle, name = p.name, avatarUrl = p.avatarUrl)
    }
    val latestLoadMore by rememberUpdatedState(onLoadMore)
    LaunchedEffect(listState, state.posts.size, state.cursor, actions.bridge != null) {
        snapshotFlow {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            last to listState.layoutInfo.totalItemsCount
        }.collect { (last, total) ->
            if (total > 1 && last >= total - 5 && (state.cursor != null || p.network == Network.X)) {
                latestLoadMore()
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        LayerTopBar(
            title = p.name.ifBlank { "@${p.handle}" },
            subtitle = if (p.handle.isNotBlank()) "@${p.handle.removePrefix("@")}" else null,
            gutter = gutter,
            height = 56.dp,
            leadingIcon = if (showBack) ScrollIcons.Back else null,
            leadingDescription = if (showBack) "Back" else null,
            onLeadingClick = if (showBack) onBack else null,
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (p.network == Network.X) {
                        LayerIconButton(
                            icon = ScrollIcons.OpenExternal,
                            description = "Open in X",
                            onClick = onOpenInXProfile,
                        )
                    }
                    if (!showBack) {
                        LayerIconButton(ScrollIcons.Close, "Close profile", onClick = onBack)
                    }
                }
            },
        )
        BusyLine(busy = state.loading)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = Space.xxl),
        ) {
            item(key = "profile_header") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = gutter, vertical = Space.lg),
                    verticalArrangement = Arrangement.spacedBy(Space.sm),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        AuthorAvatar(author = avatarAuthor, images = images, size = 64.dp)
                        val showFollow = when (p.network) {
                            Network.BLUESKY -> !state.isSelf && p.id.startsWith("did:")
                            Network.X -> p.handle.isNotBlank()
                        }
                        if (showFollow) {
                            if (p.isFollowing) {
                                OutlinedButton(
                                    onClick = onToggleFollow,
                                    enabled = !state.followBusy,
                                    modifier = Modifier.heightIn(min = TouchMin),
                                ) {
                                    Text("Following")
                                }
                            } else {
                                Button(
                                    onClick = onToggleFollow,
                                    enabled = !state.followBusy,
                                    modifier = Modifier.heightIn(min = TouchMin),
                                ) {
                                    Text("Follow")
                                }
                            }
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                        Text(
                            text = p.name.ifBlank { p.handle },
                            style = MaterialTheme.typography.titleLarge,
                            color = scheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        ScrollIcon(
                            icon = if (p.network == Network.BLUESKY) ScrollIcons.Bluesky else ScrollIcons.X,
                            contentDescription = p.network.label,
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                        if (p.handle.isNotBlank()) {
                            Text(
                                text = "@${p.handle.removePrefix("@")}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        if (p.followedBy) {
                            Surface(shape = PillShape, color = scheme.surfaceContainerHigh) {
                                Text(
                                    text = "Follows you",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = scheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = Space.sm, vertical = Space.xs),
                                )
                            }
                        }
                    }

                    if (p.description.isNotBlank()) {
                        Text(
                            text = p.description,
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurface,
                        )
                    }

                    if (p.followersCount > 0 || p.followsCount > 0 || p.postsCount > 0 || !p.followersLabel.isNullOrBlank()) {
                        val flw = p.followersLabel ?: Format.compactCount(p.followersCount).ifEmpty { "0" }
                        val flg = p.followingLabel ?: Format.compactCount(p.followsCount).ifEmpty { "0" }
                        val stats = buildString {
                            append("$flw followers · $flg following")
                            if (p.postsCount > 0) {
                                append(" · ${Format.compactCount(p.postsCount)} posts")
                            }
                        }
                        Text(
                            text = stats,
                            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                            color = scheme.onSurfaceVariant,
                        )
                    }

                    if (state.error != null) {
                        Text(
                            text = state.error,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.error,
                        )
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = scheme.outlineVariant)
            }

            itemsIndexed(state.posts, key = { _, post -> "prof:${post.postKey}" }) { _, post ->
                PostRow(
                    post = post,
                    saved = post.postKey in savedKeys,
                    images = images,
                    gutter = gutter,
                    nowMs = nowMs,
                    actions = actions,
                )
            }

            if (state.cursor != null) {
                item(key = "prof_load_more") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = Space.lg),
                        contentAlignment = Alignment.Center,
                    ) {
                        OutlinedButton(
                            onClick = onLoadMore,
                            enabled = !state.loadingMore,
                            modifier = Modifier.heightIn(min = TouchMin),
                        ) {
                            Text(if (state.loadingMore) "Loading…" else "Load older posts")
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun EmptyDetailPane(
    xConnected: Boolean,
    onOpenX: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Space.xxl, vertical = Space.xxl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Select a thread to read",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (xConnected) {
            Spacer(Modifier.height(Space.md))
            OutlinedButton(onClick = onOpenX, modifier = Modifier.heightIn(min = TouchMin)) {
                Text("Open live X in this pane")
            }
        }
    }
}
