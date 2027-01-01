package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.*
import dev.mandel.layer.scroll.model.*
import kotlinx.coroutines.launch

@Composable
internal fun ThreadPane(
    state: ThreadState,
    savedKeys: Set<String>,
    images: ImageCache,
    gutter: Dp,
    nowMs: Long,
    showBack: Boolean,
    onBack: () -> Unit,
    onLoadMoreX: () -> Unit,
    actions: PostActions,
) = key(state.focusKey) {
    var article by rememberSaveable { mutableStateOf(state.restore.article) }
    var folded by rememberSaveable { mutableStateOf(state.restore.collapsed.toList()) }
    val reading = remember(state, folded) { state.reading(folded.toSet()) }
    val list = rememberLazyListState(reading.anchorIndex(state.restore.firstKey), state.restore.offset)
    // A very long incoming ancestry can exceed LazyColumn's nearby-key lookup window.
    // Only rebase if the focus is still the first row. A gesture always takes precedence.
    DisposableEffect(list, reading.focusIndex) {
        val first = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == list.firstVisibleItemIndex }
        if (first?.key == state.focusKey && first.index != reading.focusIndex && !list.isScrollInProgress) {
            list.requestScrollToItem(reading.focusIndex, list.firstVisibleItemScrollOffset)
        }
        onDispose { }
    }
    val scope = rememberCoroutineScope()
    val mode = article && reading.articleAvailable
    val earlier by remember(list, reading.focusIndex) {
        derivedStateOf { minOf(list.firstVisibleItemIndex, reading.focusIndex) }
    }
    fun drill(post: Post) {
        val first = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == list.firstVisibleItemIndex }
        actions.drill(post, ReadingPosition(first?.key as? String, list.firstVisibleItemScrollOffset, mode, folded.toSet()))
    }
    val latestLoadMoreX by rememberUpdatedState(onLoadMoreX)
    val focus = state.focus
    if (focus?.network == Network.X) {
        LaunchedEffect(list, state.replies.size, actions.bridge != null) {
            snapshotFlow {
                val last = list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
                last to list.layoutInfo.totalItemsCount
            }.collect { (last, total) ->
                if (total > 0 && last >= total - 4) latestLoadMoreX()
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        LayerTopBar(
            title = if (mode) "Article" else "Thread",
            gutter = gutter,
            height = 56.dp,
            leadingIcon = if (showBack) ScrollIcons.Back else null,
            leadingDescription = if (showBack) "Back" else null,
            onLeadingClick = if (showBack) onBack else null,
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (earlier > 0) {
                        TextButton(
                            onClick = { scope.launch { list.animateScrollToItem(0) } },
                            modifier = Modifier.heightIn(min = TouchMin),
                            contentPadding = PaddingValues(horizontal = Space.xs),
                        ) {
                            ScrollIcon(ScrollIcons.Earlier, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(Space.xs))
                            Text("$earlier earlier", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (reading.articleAvailable) {
                        LayerIconButton(
                            if (mode) ScrollIcons.Thread else ScrollIcons.Article,
                            if (mode) "Show thread" else "Read as article",
                            onClick = { article = !article },
                        )
                    }
                    if (focus?.network == Network.X) {
                        LayerIconButton(ScrollIcons.OpenExternal, "Open in X", { actions.onOpenInX(focus) })
                    }
                    if (!showBack) LayerIconButton(ScrollIcons.Close, "Close thread", onBack)
                }
            },
        )
        BusyLine(busy = state.loading)
        // Stable keys keep the tapped post fixed when its index changes during hydration.
        // Supply just enough space below short threads for even a lone focus to sit at the top.
        val sizes = remember(state.focusKey) { mutableStateMapOf<String, Int>() }
        fun Modifier.track(key: String) = onSizeChanged { sizes[key] = it.height }
        val tailKeys = remember(reading, state.error) { reading.tailKeys(state.error != null) }
        LazyColumn(
            state = list,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = Space.xxl),
        ) {
            itemsIndexed(reading.stream, key = { _, node -> node.postKey }) { i, node ->
                val essay = mode && i >= reading.selfStart
                val post = node.post
                Column(Modifier.track(node.postKey)) {
                    if (post == null) {
                        MissingRow(node, gutter)
                    } else {
                        PostRow(
                            post, post.postKey in savedKeys, images, gutter, nowMs, actions,
                            focused = i == reading.focusIndex,
                            showDivider = false,
                            railAbove = !essay && i > 0,
                            railBelow = !essay && i < reading.stream.lastIndex,
                            showReplyContext = i == 0,
                            article = essay,
                            hideHeader = essay && i > reading.selfStart,
                            open = { drill(it) },
                        )
                        if (i == reading.stream.lastIndex && node.truncated) {
                            ContinueThread(gutter) { drill(post) }
                        }
                    }
                }
            }
            if (focus?.network == Network.X && !state.loading && state.replies.isEmpty()) {
                item("retry") {
                    TextButton(actions::retryRoute, Modifier.track("retry").padding(start = gutter - Space.sm)
                        .heightIn(min = TouchMin)) {
                        ScrollIcon(ScrollIcons.Refresh, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(Space.sm))
                        Text("Check for replies")
                    }
                }
            }
            state.error?.let { message ->
                item("error") {
                    Text(message, Modifier.track("error").padding(gutter),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
            if (reading.branches.isNotEmpty()) {
                item(REPLIES_KEY) {
                    Box(Modifier.track(REPLIES_KEY)) {
                        SectionTitle("Replies", Modifier.padding(horizontal = gutter, vertical = Space.md))
                    }
                }
                itemsIndexed(reading.branches, key = { _, row -> row.node.postKey }) { _, row ->
                    val node = row.node
                    val post = node.post
                    val toggle: () -> Unit = { folded = folded.toSet().toggleBranch(node.postKey).toList() }
                    val step = if (gutter >= 24.dp) 14.dp else 10.dp
                    val line = MaterialTheme.colorScheme.outlineVariant
                    Column(
                        Modifier.track(node.postKey).drawBehind {
                            repeat(row.depth) { level ->
                                val x = (gutter / 2 + step * level).toPx()
                                drawLine(line, Offset(x, 0f), Offset(x, size.height), RailWidth.toPx())
                            }
                        }.padding(start = step * row.depth),
                    ) {
                        if (post == null) {
                            MissingRow(node, gutter, if (node.children.isEmpty()) null else toggle, row.collapsed)
                        } else {
                            PostRow(
                                post, post.postKey in savedKeys, images, gutter, nowMs, actions,
                                authorBadge = row.author, collapsed = row.collapsed,
                                showReplyContext = false,
                                showDivider = node.children.isEmpty() && !row.more,
                                toggleBranch = if (node.children.isEmpty()) null else toggle,
                                open = { drill(it) },
                            )
                        }
                        if (row.collapsed) {
                            val n = node.descendants
                            TextButton(
                                onClick = toggle, modifier = Modifier.padding(start = gutter).heightIn(min = TouchMin),
                            ) {
                                Text(
                                    if (n == 1) "1 reply collapsed" else "$n replies collapsed",
                                    Modifier.drawPill(), style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        } else if (row.more && post != null) {
                            ContinueThread(gutter) { drill(post) }
                        }
                    }
                }
            }
            if (reading.focusIndex > 0) {
                item("end") {
                    Spacer(Modifier.layout { measurable, constraints ->
                        val height = measurable.measure(constraints).height
                        val used = tailKeys.sumOf { sizes[it] ?: 0 }
                        layout(0, (height - used).coerceAtLeast(0)) {}
                    }.fillParentMaxHeight())
                }
            }
        }
    }
}

@Composable
private fun Modifier.drawPill() = background(MaterialTheme.colorScheme.surfaceContainerHigh, PillShape)
    .padding(horizontal = Space.md, vertical = Space.xs)

@Composable
private fun MissingRow(node: ThreadNode, gutter: Dp, toggle: (() -> Unit)? = null, folded: Boolean = false) {
    Row(Modifier.padding(horizontal = gutter).heightIn(min = TouchMin), verticalAlignment = Alignment.CenterVertically) {
        Text(node.missing?.label ?: "Post unavailable", Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (toggle != null) {
            LayerIconButton(if (folded) ScrollIcons.Unfold else ScrollIcons.Collapse,
                if (folded) "Expand replies" else "Collapse replies", toggle)
        }
    }
}

@Composable
private fun ContinueThread(gutter: Dp, onClick: () -> Unit) {
    TextButton(onClick, Modifier.padding(start = gutter - Space.sm).heightIn(min = TouchMin)) {
        Text("Continue thread")
        Spacer(Modifier.width(Space.sm))
        ScrollIcon(ScrollIcons.ContinueThread, null, Modifier.size(18.dp))
    }
}

private fun ThreadReading.tailKeys(hasError: Boolean): List<String> = buildList {
    stream.drop(focusIndex).forEach { add(it.postKey) }
    if (hasError) add("error")
    if (stream[focusIndex].post?.network == Network.X && branches.isEmpty() && stream.lastIndex == focusIndex) add("retry")
    if (branches.isNotEmpty()) add(REPLIES_KEY)
    branches.forEach { add(it.node.postKey) }
}
