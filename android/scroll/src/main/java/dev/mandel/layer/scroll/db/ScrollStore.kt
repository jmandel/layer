package dev.mandel.layer.scroll.db

import dev.mandel.layer.scroll.model.ImageInsight
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post

/** Payload and outbox revision are committed in one row. A null post is an explicit removal. */
internal data class Bookmark(
    val key: String,
    val post: Post?,
    val at: Long,
    val revision: Long,
    val pending: Boolean,
    val legacyJson: String? = null,
)

internal interface ScrollStore {
    fun postsAfter(post: Post?, limit: Int): List<Post>
    fun upsertPosts(posts: List<Post>, nowMs: Long)
    fun updatePostJson(postKey: String, json: String)
    fun clearNetworkPosts(network: Network)
    fun bookmark(key: String): Bookmark?
    fun bookmarkKeys(): Set<String>
    fun pending(after: String = "", limit: Int = 32): List<Bookmark>
    fun putBookmark(row: Bookmark)
    fun savedAfter(after: Bookmark?, limit: Int, query: String): List<Bookmark>
    fun inTransaction(block: () -> Unit)
    fun getMeta(key: String): String?
    fun setMeta(key: String, value: String?)
    fun loadInsight(url: String): ImageInsight?
    fun upsertImageInsight(insight: ImageInsight)
}

internal fun Post.searchText() = buildList {
    add(text)
    add(author.name)
    add(author.handle)
    quote?.let { add(it.text) }
    media.mapNotNullTo(this) { it.alt }
}.joinToString("\n").lowercase()
