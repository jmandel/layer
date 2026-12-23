package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.Space
import dev.mandel.layer.scroll.ScrollController
import dev.mandel.layer.scroll.db.Bookmark
import dev.mandel.layer.scroll.model.ImageInsight
import dev.mandel.layer.scroll.model.Post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

internal data class SavedPost(val post: Post, val snippet: String?)

@Composable
internal fun SavedPane(
    controller: ScrollController,
    list: LazyListState,
    actions: PostActions,
    images: ImageCache,
    query: String,
    keys: Set<String>,
    top: Dp,
    now: Long,
    selected: String?,
) {
    val archive = controller.repo.archive
    val version by controller.repo.archiveVersion.collectAsState()
    var results by remember { mutableStateOf<List<SavedPost>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(0) }
    LaunchedEffect(query, version, retry) {
        failed = false
        if (query.isNotBlank()) delay(120)
        var cursor: Bookmark? = null
        var rows = emptyList<SavedPost>()
        try {
            while (true) {
                val (page, matches) = withContext(Dispatchers.IO) {
                    val page = archive.page(cursor, query)
                    val posts = page.mapNotNull { it.post }
                    val insights = if (query.isBlank()) emptyMap() else archive.insights(posts)
                    page to posts.map { SavedPost(it, extractImageOnlySnippet(it, query, insights)) }
                }
                rows = rows + matches
                results = rows
                if (page.size < 60) break
                cursor = page.last()
                snapshotFlow {
                    (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= rows.size - 12
                }.first { it }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    val rows = results
    when {
        failed -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Button(onClick = { retry++ }) { Text("Retry search") }
        }
        rows == null -> FeedSkeleton(top)
        rows.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(if (query.isBlank()) "No saved posts yet" else "No matches in Saved")
        }
        else -> LazyColumn(state = list, contentPadding = PaddingValues(top = top, bottom = Space.lg)) {
            items(rows, key = { it.post.postKey }) { row ->
                PostRow(row.post, row.post.postKey in keys, images, 16.dp, now, actions,
                    selected = row.post.postKey == selected, imageMatchSnippet = row.snippet)
            }
        }
    }
}
internal fun extractImageOnlySnippet(
    post: Post,
    query: String,
    insights: Map<String, ImageInsight>,
): String? {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return null
    // Only show "In image:" caption when the match did NOT already appear in the post text or author.
    if (post.text.lowercase().contains(q) ||
        post.author.name.lowercase().contains(q) ||
        post.author.handle.lowercase().contains(q) ||
        post.quote?.text?.lowercase()?.contains(q) == true
    ) {
        return null
    }
    for (m in post.media) {
        val candidates = listOfNotNull(insights[m.url]?.ocrText, insights[m.url]?.aiDescription, m.alt)
        for (src in candidates) {
            val idx = src.lowercase().indexOf(q)
            if (idx >= 0) {
                val start = (idx - 28).coerceAtLeast(0)
                val end = (idx + q.length + 52).coerceAtMost(src.length)
                val slice = src.substring(start, end).replace('\n', ' ').trim()
                val prefix = if (start > 0) "…" else ""
                val suffix = if (end < src.length) "…" else ""
                return "$prefix$slice$suffix"
            }
        }
    }
    return null
}
