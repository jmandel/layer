package dev.mandel.layer.scroll.model

// Also accepts the relative paths supplied by the route observer. A status-like path on
// an unrelated host is an ordinary external link.
private val statusPath = Regex(
    """^(?:https?://(?:(?:www|mobile)\.)?(?:x|twitter)\.com)?/(?:[a-z0-9_]+|i/web)/status/([0-9]+)(?:[/?#]|$)""",
    RegexOption.IGNORE_CASE,
)

internal fun extractXStatusId(url: String): String? = statusPath.find(url)?.groupValues?.get(1)

internal fun String.statusNumber(): String? = takeIf { isNotEmpty() && all { it in '0'..'9' } }

internal val QuotePost.xStatusId: String?
    get() = extractXStatusId(url) ?: postKey.removePrefix("x:").statusNumber()

internal fun xStatusUrl(handle: String, id: String) =
    "https://x.com/${handle.removePrefix("@").ifBlank { "i" }}/status/$id"

/** Resolve both newly parsed quotes and older saved X quotes keyed by a text hash.
 * Never use the synthetic key as a status ID. Only read the already hydrated memory cache. */
internal fun QuotePost.resolve(cached: List<Post>): Post? {
    val network = author.network
    val nativeId = when (network) {
        Network.BLUESKY -> postKey.removePrefix("bsky:").takeIf {
            it.startsWith("at://") && it.length > 5 && it.none(Char::isWhitespace)
        }
        Network.X -> xStatusId
    } ?: return null
    cached.firstOrNull { it.network == network && it.nativeId == nativeId }?.let { return it }
    val link = when (network) {
        Network.BLUESKY -> url
        Network.X -> when {
            extractXStatusId(url) == null -> xStatusUrl(author.handle, nativeId)
            url.startsWith("/") -> "https://x.com$url"
            else -> url
        }
    }
    return Post(
        postKey = "${network.wire}:$nativeId", network = network, nativeId = nativeId, url = link,
        author = author, text = text, media = media, createdAtMs = createdAtMs, sortAtMs = createdAtMs,
    )
}
