package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.BusyLine
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerTopBar
import dev.mandel.layer.design.SectionTitle
import dev.mandel.layer.design.Space
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.ThreadState

@Composable
internal fun ThreadPane(
    listState: LazyListState,
    state: ThreadState,
    savedKeys: Set<String>,
    images: ImageCache,
    gutter: Dp,
    nowMs: Long,
    showBack: Boolean,
    onBack: () -> Unit,
    onLoadMoreX: () -> Unit,
    actions: PostActions,
) {
    val focusPost = state.focus
    if (focusPost?.network == Network.X) {
        LaunchedEffect(listState, state.replies.size) {
            snapshotFlow {
                val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                last to listState.layoutInfo.totalItemsCount
            }.collect { (last, total) ->
                if (total > 0 && last >= total - 4) onLoadMoreX()
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        LayerTopBar(
            title = "Thread",
            gutter = gutter,
            height = 56.dp,
            leadingIcon = if (showBack) ScrollIcons.Back else null,
            leadingDescription = if (showBack) "Back" else null,
            onLeadingClick = if (showBack) onBack else null,
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (focusPost?.network == Network.X) {
                        LayerIconButton(
                            icon = ScrollIcons.OpenExternal,
                            description = "Open in X",
                            onClick = { actions.onOpenInX(focusPost) },
                        )
                    }
                    if (!showBack) {
                        LayerIconButton(ScrollIcons.Close, "Close thread", onClick = onBack)
                    }
                }
            },
        )
        BusyLine(busy = state.loading)
        if (state.error != null) {
            Text(
                text = state.error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = gutter, vertical = Space.sm),
            )
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = Space.xxl),
        ) {
            // Ancestors are one conversation: no dividers between them, a quiet 2 dp rail in the
            // gutter links each avatar down to the focus post, and "Replying to" is implied.
            val hasFocus = state.focus != null
            itemsIndexed(state.parents, key = { _, p -> "parent:${p.postKey}" }) { idx, p ->
                PostRow(
                    post = p,
                    saved = p.postKey in savedKeys,
                    images = images,
                    gutter = gutter,
                    nowMs = nowMs,
                    showDivider = false,
                    railAbove = idx > 0,
                    railBelow = idx < state.parents.lastIndex || hasFocus,
                    showReplyContext = idx == 0,
                    actions = actions,
                )
            }
            val focus = state.focus
            if (focus != null) {
                item(key = "focus:${focus.postKey}") {
                    PostRow(
                        post = focus,
                        saved = focus.postKey in savedKeys,
                        images = images,
                        gutter = gutter,
                        nowMs = nowMs,
                        focused = true,
                        railAbove = state.parents.isNotEmpty(),
                        showReplyContext = state.parents.isEmpty(),
                        actions = actions,
                    )
                }
            }
            if (state.replies.isNotEmpty()) {
                item(key = "replies_hdr") {
                    SectionTitle(
                        text = "Replies",
                        modifier = Modifier.padding(horizontal = gutter, vertical = Space.md),
                    )
                }
                val focusHandle = focus?.author?.handle?.removePrefix("@")
                itemsIndexed(state.replies, key = { _, p -> "reply:${p.postKey}" }) { _, p ->
                    PostRow(
                        post = p,
                        saved = p.postKey in savedKeys,
                        images = images,
                        gutter = gutter,
                        nowMs = nowMs,
                        // Direct replies to the focus need no "Replying to"; nested ones keep it.
                        showReplyContext = !p.replyToHandle.orEmpty().removePrefix("@")
                            .equals(focusHandle, ignoreCase = true),
                        actions = actions,
                    )
                }
            }
        }
    }
}
