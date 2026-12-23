package dev.mandel.layer.scroll.model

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

enum class ScrollTab(val label: String) {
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

data class Span(
    val start: Int,
    val end: Int,
    val kind: SpanKind,
    val target: String,
)

data class Author(
    val network: Network,
    val id: String,
    val handle: String,
    val name: String,
    val avatarUrl: String? = null,
)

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
data class ImageInsight(
    val url: String,
    val ocrText: String? = null,
    val aiDescription: String? = null,
    val updatedAtMs: Long = 0L,
)

data class QuotePost(
    val postKey: String,
    val author: Author,
    val text: String,
    val url: String = "",
    val media: List<MediaItem> = emptyList(),
)

data class LinkCard(
    val url: String,
    val title: String,
    val description: String = "",
    val thumbUrl: String? = null,
)

data class Counts(
    val replies: Int = 0,
    val reposts: Int = 0,
    val likes: Int = 0,
)

data class Viewer(
    val cid: String = "",
    val likeUri: String? = null,
    val repostUri: String? = null,
) {
    val isLiked: Boolean get() = !likeUri.isNullOrBlank()
    val isReposted: Boolean get() = !repostUri.isNullOrBlank()
}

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
