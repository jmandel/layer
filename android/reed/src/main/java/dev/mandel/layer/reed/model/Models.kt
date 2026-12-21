package dev.mandel.layer.reed.model

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject

enum class Network(val wire: String, val label: String) {
    BLUESKY("bsky", "Bluesky"),
    X("x", "X"),
    ;

    companion object {
        fun fromWire(wire: String): Network = entries.firstOrNull { it.wire == wire } ?: BLUESKY
    }
}

enum class FeedFilter(val label: String) {
    ALL("All"),
    BLUESKY("Bluesky"),
    X("X"),
}

enum class ReedTab(val label: String) {
    FEED("Feed"),
    SAVED("Saved"),
}

enum class SpanKind(val wire: String) {
    LINK("link"),
    MENTION("mention"),
    TAG("tag"),
    ;

    companion object {
        fun fromWire(wire: String): SpanKind = entries.firstOrNull { it.wire == wire } ?: LINK
    }
}

@Immutable
data class Span(
    val start: Int,
    val end: Int,
    val kind: SpanKind,
    val target: String,
)

@Immutable
data class Author(
    val network: Network,
    val id: String,
    val handle: String,
    val name: String,
    val avatarUrl: String? = null,
)

@Immutable
data class MediaItem(
    val url: String,
    val thumbUrl: String = url,
    val alt: String? = null,
    val aspect: Float? = null,
    val isVideo: Boolean = false,
)

/**
 * Cached on-device understanding for a single image URL.
 * - [ocrText]: null = not yet run; "" = ran and found no text; non-blank = reflowed verbatim text.
 * - [aiDescription]: null = not yet run; non-blank = Gemini Nano visual explanation.
 */
@Immutable
data class ImageInsight(
    val url: String,
    val ocrText: String? = null,
    val aiDescription: String? = null,
    val updatedAtMs: Long = 0L,
)

@Immutable
data class QuotePost(
    val postKey: String,
    val author: Author,
    val text: String,
    val url: String = "",
    val media: List<MediaItem> = emptyList(),
)

@Immutable
data class LinkCard(
    val url: String,
    val title: String,
    val description: String = "",
    val thumbUrl: String? = null,
)

@Immutable
data class Counts(
    val replies: Int = 0,
    val reposts: Int = 0,
    val likes: Int = 0,
)

@Immutable
data class Viewer(
    val cid: String = "",
    val likeUri: String? = null,
    val repostUri: String? = null,
) {
    val isLiked: Boolean get() = !likeUri.isNullOrBlank()
    val isReposted: Boolean get() = !repostUri.isNullOrBlank()
}

@Immutable
data class Post(
    val postKey: String,
    val network: Network,
    val nativeId: String,
    val url: String,
    val author: Author,
    val text: String,
    val spans: List<Span> = emptyList(),
    val createdAtMs: Long,
    val sortAtMs: Long,
    val repostedBy: Author? = null,
    val replyToHandle: String? = null,
    val rootId: String? = null,
    val rootCid: String? = null,
    val parentId: String? = null,
    val parentCid: String? = null,
    val media: List<MediaItem> = emptyList(),
    val quote: QuotePost? = null,
    val card: LinkCard? = null,
    val counts: Counts? = null,
    val viewer: Viewer? = null,
)

data class BlueskySession(
    val did: String,
    val handle: String,
    val pds: String,
    val accessJwt: String,
    val refreshJwt: String,
)

enum class XBridgeState {
    SIGNED_OUT,
    SYNCING,
    READY,
    NEEDS_ATTENTION,
}

data class ThreadState(
    val focusKey: String,
    val parents: List<Post> = emptyList(),
    val focus: Post? = null,
    val replies: List<Post> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
)

@Immutable
data class AuthorProfile(
    val network: Network,
    val id: String,
    val handle: String,
    val name: String,
    val avatarUrl: String? = null,
    val description: String = "",
    val followersCount: Int = 0,
    val followsCount: Int = 0,
    val postsCount: Int = 0,
    val followersLabel: String? = null,
    val followingLabel: String? = null,
    val followUri: String? = null,
    val followingKnown: Boolean = false,
    val followedBy: Boolean = false,
) {
    val isFollowing: Boolean get() = !followUri.isNullOrBlank() || followingKnown
}

data class ProfileState(
    val actorKey: String,
    val profile: AuthorProfile,
    val posts: List<Post> = emptyList(),
    val cursor: String? = null,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val followBusy: Boolean = false,
    val isSelf: Boolean = false,
    val error: String? = null,
)

/** Lossless JSON codec for SQLite WAL cache and optional Layer saved-post sync. */
object PostCodec {
    fun encode(post: Post): String = toJson(post).toString()

    fun decode(raw: String): Post? = runCatching { fromJson(JSONObject(raw)) }.getOrNull()

    fun toJson(p: Post): JSONObject = JSONObject().apply {
        put("postKey", p.postKey)
        put("network", p.network.wire)
        put("nativeId", p.nativeId)
        put("url", p.url)
        put("author", authorToJson(p.author))
        put("text", p.text)
        put("spans", JSONArray().apply {
            p.spans.forEach { s ->
                put(JSONObject().apply {
                    put("s", s.start)
                    put("e", s.end)
                    put("k", s.kind.wire)
                    put("t", s.target)
                })
            }
        })
        put("createdAtMs", p.createdAtMs)
        put("sortAtMs", p.sortAtMs)
        p.repostedBy?.let { put("repostedBy", authorToJson(it)) }
        p.replyToHandle?.let { put("replyToHandle", it) }
        p.rootId?.let { put("rootId", it) }
        p.rootCid?.let { put("rootCid", it) }
        p.parentId?.let { put("parentId", it) }
        p.parentCid?.let { put("parentCid", it) }
        if (p.media.isNotEmpty()) put("media", mediaToJson(p.media))
        p.quote?.let { q ->
            put("quote", JSONObject().apply {
                put("postKey", q.postKey)
                put("author", authorToJson(q.author))
                put("text", q.text)
                put("url", q.url)
                if (q.media.isNotEmpty()) put("media", mediaToJson(q.media))
            })
        }
        p.card?.let { c ->
            put("card", JSONObject().apply {
                put("url", c.url)
                put("title", c.title)
                put("description", c.description)
                c.thumbUrl?.let { put("thumbUrl", it) }
            })
        }
        p.counts?.let { c ->
            put("counts", JSONObject().apply {
                put("r", c.replies)
                put("rp", c.reposts)
                put("l", c.likes)
            })
        }
        p.viewer?.let { v ->
            put("viewer", JSONObject().apply {
                put("cid", v.cid)
                v.likeUri?.let { put("likeUri", it) }
                v.repostUri?.let { put("repostUri", it) }
            })
        }
    }

    fun fromJson(o: JSONObject): Post {
        val net = Network.fromWire(o.optString("network"))
        val spans = buildList {
            val arr = o.optJSONArray("spans")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    add(Span(s.optInt("s"), s.optInt("e"), SpanKind.fromWire(s.optString("k")), s.optString("t")))
                }
            }
        }
        val quote = o.optJSONObject("quote")?.let { q ->
            QuotePost(
                postKey = q.optString("postKey"),
                author = authorFromJson(q.getJSONObject("author"), net),
                text = q.optString("text"),
                url = q.optString("url"),
                media = mediaFromJson(q.optJSONArray("media")),
            )
        }
        val card = o.optJSONObject("card")?.let { c ->
            LinkCard(
                url = c.optString("url"),
                title = c.optString("title"),
                description = c.optString("description"),
                thumbUrl = c.optString("thumbUrl").takeIf { it.isNotBlank() },
            )
        }
        val counts = o.optJSONObject("counts")?.let { c ->
            Counts(c.optInt("r"), c.optInt("rp"), c.optInt("l"))
        }
        val viewer = o.optJSONObject("viewer")?.let { v ->
            Viewer(
                cid = v.optString("cid"),
                likeUri = v.optString("likeUri").takeIf { it.isNotBlank() },
                repostUri = v.optString("repostUri").takeIf { it.isNotBlank() },
            )
        }
        return Post(
            postKey = o.getString("postKey"),
            network = net,
            nativeId = o.optString("nativeId"),
            url = o.optString("url"),
            author = authorFromJson(o.getJSONObject("author"), net),
            text = o.optString("text"),
            spans = spans,
            createdAtMs = o.optLong("createdAtMs"),
            sortAtMs = o.optLong("sortAtMs"),
            repostedBy = o.optJSONObject("repostedBy")?.let { authorFromJson(it, net) },
            replyToHandle = o.optString("replyToHandle").takeIf { it.isNotBlank() },
            rootId = o.optString("rootId").takeIf { it.isNotBlank() },
            rootCid = o.optString("rootCid").takeIf { it.isNotBlank() },
            parentId = o.optString("parentId").takeIf { it.isNotBlank() },
            parentCid = o.optString("parentCid").takeIf { it.isNotBlank() },
            media = mediaFromJson(o.optJSONArray("media")),
            quote = quote,
            card = card,
            counts = counts,
            viewer = viewer,
        )
    }

    private fun authorToJson(a: Author): JSONObject = JSONObject().apply {
        put("network", a.network.wire)
        put("id", a.id)
        put("handle", a.handle)
        put("name", a.name)
        a.avatarUrl?.let { put("avatarUrl", it) }
    }

    private fun authorFromJson(o: JSONObject, fallbackNet: Network): Author = Author(
        network = Network.fromWire(o.optString("network").ifBlank { fallbackNet.wire }),
        id = o.optString("id"),
        handle = o.optString("handle"),
        name = o.optString("name"),
        avatarUrl = o.optString("avatarUrl").takeIf { it.isNotBlank() },
    )

    private fun mediaToJson(list: List<MediaItem>): JSONArray = JSONArray().apply {
        list.forEach { m ->
            put(JSONObject().apply {
                put("url", m.url)
                put("thumbUrl", m.thumbUrl)
                m.alt?.let { put("alt", it) }
                m.aspect?.let { put("aspect", it.toDouble()) }
                if (m.isVideo) put("isVideo", true)
            })
        }
    }

    private fun mediaFromJson(arr: JSONArray?): List<MediaItem> = buildList {
        if (arr == null) return@buildList
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val url = m.optString("url")
            if (url.isBlank()) continue
            add(
                MediaItem(
                    url = url,
                    thumbUrl = m.optString("thumbUrl").ifBlank { url },
                    alt = m.optString("alt").takeIf { it.isNotBlank() },
                    aspect = if (m.has("aspect")) m.optDouble("aspect").toFloat().takeIf { it > 0f } else null,
                    isVideo = m.optBoolean("isVideo", false),
                ),
            )
        }
    }
}
