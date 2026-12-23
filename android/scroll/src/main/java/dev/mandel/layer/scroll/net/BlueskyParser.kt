package dev.mandel.layer.scroll.net

import dev.mandel.layer.scroll.model.Author
import dev.mandel.layer.scroll.model.AuthorProfile
import dev.mandel.layer.scroll.model.Counts
import dev.mandel.layer.scroll.model.LinkCard
import dev.mandel.layer.scroll.model.MediaItem
import dev.mandel.layer.scroll.model.MissingPost
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.QuotePost
import dev.mandel.layer.scroll.model.Span
import dev.mandel.layer.scroll.model.SpanKind
import dev.mandel.layer.scroll.model.ThreadNode
import dev.mandel.layer.scroll.model.Viewer
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

data class TimelinePage(
    val posts: List<Post>,
    val cursor: String?,
)

data class ParsedThread(
    val parents: List<ThreadNode>,
    val focus: Post?,
    val replies: List<ThreadNode>,
    val missing: MissingPost?,
)

/** Pure JSON parser for official ATProto `app.bsky.feed.*` payloads (JVM unit-testable). */
object BlueskyParser {
    fun parseTimeline(body: String): TimelinePage {
        val root = JSONObject(body)
        val cursor = root.optString("cursor").takeIf { it.isNotBlank() }
        val feed = root.optJSONArray("feed") ?: return TimelinePage(emptyList(), cursor)
        val posts = ArrayList<Post>(feed.length())
        for (i in 0 until feed.length()) {
            val item = feed.optJSONObject(i) ?: continue
            parseFeedViewPost(item)?.let(posts::add)
        }
        return TimelinePage(posts, cursor)
    }

    fun parseProfile(body: String): AuthorProfile {
        val o = JSONObject(body)
        val handle = o.optString("handle")
        val viewer = o.optJSONObject("viewer")
        return AuthorProfile(
            network = Network.BLUESKY,
            id = o.optString("did").ifBlank { handle },
            handle = handle,
            name = o.optString("displayName").ifBlank { handle },
            avatarUrl = o.optString("avatar").takeIf { it.isNotBlank() },
            description = o.optString("description").trim(),
            followersCount = o.optInt("followersCount", 0),
            followsCount = o.optInt("followsCount", 0),
            postsCount = o.optInt("postsCount", 0),
            followUri = viewer?.optString("following")?.takeIf { it.isNotBlank() },
            followedBy = !viewer?.optString("followedBy").isNullOrBlank(),
        )
    }

    fun parseThread(body: String): ParsedThread {
        val thread = JSONObject(body).getJSONObject("thread")
        val seen = mutableSetOf<String>()
        fun node(obj: JSONObject, path: String, depth: Int): ThreadNode? {
            val post = obj.optJSONObject("post")?.let { parsePostView(it) }
            val key = post?.postKey ?: obj.optString("uri").takeIf { it.isNotBlank() }
                ?.let { "bsky:$it" } ?: "missing:$path"
            if (!seen.add(key)) return null
            val type = obj.optString("\$type")
            val missing = when {
                post != null -> null
                obj.optBoolean("blocked") || type.endsWith("#blockedPost") -> MissingPost.BLOCKED
                obj.optBoolean("notFound") || type.endsWith("#notFoundPost") -> MissingPost.NOT_FOUND
                else -> MissingPost.UNKNOWN
            }
            val replies = obj.optJSONArray("replies")
            val children = if (depth in 0 until 64 && replies != null) {
                (0 until replies.length()).mapNotNull { i ->
                    replies.optJSONObject(i)?.let { node(it, "$path/$i", depth + 1) }
                }
            } else emptyList()
            return ThreadNode(key, post, children, missing,
                truncated = depth >= 0 && (post?.counts?.replies ?: 0) > children.size)
        }
        val root = checkNotNull(node(thread, "focus", 0))
        val parents = generateSequence(thread.optJSONObject("parent")) { it.optJSONObject("parent") }
            .take(100).mapIndexedNotNull { i, obj -> node(obj, "parent/$i", -1) }.toList().asReversed()
        return ParsedThread(parents, root.post, root.children, root.missing)
    }

    fun parseFeedViewPost(item: JSONObject): Post? {
        val postObj = item.optJSONObject("post") ?: return null
        val reason = item.optJSONObject("reason")
        val repostedBy = if (reason?.optString("\$type")?.endsWith("reasonRepost") == true) {
            reason.optJSONObject("by")?.let(::parseAuthor)
        } else {
            null
        }
        val sortAtOverride = reason?.optString("indexedAt")?.let(::parseIsoMs)?.takeIf { it > 0L }
        val replyParentAuthor = item.optJSONObject("reply")
            ?.optJSONObject("parent")
            ?.optJSONObject("author")
            ?.optString("handle")
            ?.takeIf { it.isNotBlank() }
        return parsePostView(postObj, repostedBy = repostedBy, sortAtOverride = sortAtOverride, replyToHandle = replyParentAuthor)
    }

    fun parsePostView(
        postObj: JSONObject,
        repostedBy: Author? = null,
        sortAtOverride: Long? = null,
        replyToHandle: String? = null,
    ): Post? {
        val uri = postObj.optString("uri")
        if (uri.isBlank()) return null
        val cid = postObj.optString("cid")
        val authorObj = postObj.optJSONObject("author") ?: return null
        val author = parseAuthor(authorObj)
        val record = postObj.optJSONObject("record") ?: JSONObject()
        val text = record.optString("text")
        val spans = parseFacets(text, record.optJSONArray("facets"))
        val indexedMs = parseIsoMs(postObj.optString("indexedAt"))
        val createdMs = parseIsoMs(record.optString("createdAt")).takeIf { it > 0L } ?: indexedMs
        val sortAtMs = sortAtOverride ?: indexedMs.takeIf { it > 0L } ?: createdMs

        val replyObj = record.optJSONObject("reply")
        val rootRef = replyObj?.optJSONObject("root")
        val parentRef = replyObj?.optJSONObject("parent")

        val embed = postObj.optJSONObject("embed")
        val (media, quote, card) = parseEmbed(embed)

        val viewerObj = postObj.optJSONObject("viewer")
        val viewer = Viewer(
            cid = cid,
            likeUri = viewerObj?.optString("like")?.takeIf { it.isNotBlank() },
            repostUri = viewerObj?.optString("repost")?.takeIf { it.isNotBlank() },
        )
        val counts = Counts(
            replies = postObj.optInt("replyCount", 0),
            reposts = postObj.optInt("repostCount", 0) + postObj.optInt("quoteCount", 0),
            likes = postObj.optInt("likeCount", 0),
        )

        return Post(
            postKey = "bsky:$uri",
            network = Network.BLUESKY,
            nativeId = uri,
            url = webUrlFor(author.handle, uri),
            author = author,
            text = text,
            spans = spans,
            createdAtMs = createdMs,
            sortAtMs = sortAtMs,
            repostedBy = repostedBy,
            replyToHandle = replyToHandle,
            rootId = rootRef?.optString("uri")?.takeIf { it.isNotBlank() },
            rootCid = rootRef?.optString("cid")?.takeIf { it.isNotBlank() },
            parentId = parentRef?.optString("uri")?.takeIf { it.isNotBlank() },
            parentCid = parentRef?.optString("cid")?.takeIf { it.isNotBlank() },
            media = media,
            quote = quote,
            card = card,
            counts = counts,
            viewer = viewer,
        )
    }

    /** Converts ATProto UTF-8 byte-indexed facets into Kotlin UTF-16 char-index [Span]s. */
    fun parseFacets(text: String, facets: JSONArray?): List<Span> {
        if (facets == null || facets.length() == 0 || text.isEmpty()) return emptyList()
        val utf8 = text.toByteArray(Charsets.UTF_8)
        // Build byteOffset -> utf16Offset lookup table (length = utf8.size + 1).
        val byteToChar = IntArray(utf8.size + 1)
        var bytePos = 0
        var charPos = 0
        while (charPos < text.length) {
            val cp = Character.codePointAt(text, charPos)
            val charLen = Character.charCount(cp)
            val byteLen = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            for (b in 0 until byteLen) {
                if (bytePos + b < byteToChar.size) byteToChar[bytePos + b] = charPos
            }
            bytePos += byteLen
            charPos += charLen
        }
        if (bytePos < byteToChar.size) byteToChar[bytePos] = text.length

        val out = ArrayList<Span>(facets.length())
        for (i in 0 until facets.length()) {
            val f = facets.optJSONObject(i) ?: continue
            val idx = f.optJSONObject("index") ?: continue
            val bStart = idx.optInt("byteStart", -1)
            val bEnd = idx.optInt("byteEnd", -1)
            if (bStart < 0 || bEnd <= bStart || bEnd > utf8.size) continue
            val features = f.optJSONArray("features") ?: continue
            val feat = features.optJSONObject(0) ?: continue
            val type = feat.optString("\$type")
            val (kind, target) = when {
                type.endsWith("#link") -> SpanKind.LINK to feat.optString("uri")
                type.endsWith("#mention") -> SpanKind.MENTION to feat.optString("did")
                type.endsWith("#tag") -> SpanKind.TAG to feat.optString("tag")
                else -> continue
            }
            if (target.isBlank()) continue
            val cStart = byteToChar[bStart].coerceIn(0, text.length)
            val cEnd = byteToChar[bEnd].coerceIn(cStart, text.length)
            if (cEnd > cStart) out += Span(cStart, cEnd, kind, target)
        }
        return out.sortedBy { it.start }
    }

    private fun parseEmbed(embed: JSONObject?): Triple<List<MediaItem>, QuotePost?, LinkCard?> {
        if (embed == null) return Triple(emptyList(), null, null)
        val type = embed.optString("\$type")
        return when {
            type.contains("embed.images") -> Triple(parseImages(embed.optJSONArray("images")), null, null)
            type.contains("embed.video") -> {
                val thumb = embed.optString("thumbnail")
                val aspect = parseAspect(embed.optJSONObject("aspectRatio"))
                val item = if (thumb.isNotBlank()) listOf(MediaItem(url = thumb, thumbUrl = thumb, alt = embed.optString("alt").takeIf { it.isNotBlank() }, aspect = aspect, isVideo = true)) else emptyList()
                Triple(item, null, null)
            }
            type.contains("embed.external") -> Triple(emptyList(), null, parseExternal(embed.optJSONObject("external")))
            type.contains("embed.recordWithMedia") -> {
                val (m, _, c) = parseEmbed(embed.optJSONObject("media"))
                val q = parseRecordQuote(embed.optJSONObject("record")?.optJSONObject("record"))
                Triple(m, q, c)
            }
            type.contains("embed.record") -> Triple(emptyList(), parseRecordQuote(embed.optJSONObject("record")), null)
            else -> Triple(emptyList(), null, null)
        }
    }

    private fun parseImages(arr: JSONArray?): List<MediaItem> = buildList {
        if (arr == null) return@buildList
        for (i in 0 until arr.length()) {
            val img = arr.optJSONObject(i) ?: continue
            val full = img.optString("fullsize")
            val thumb = img.optString("thumb").ifBlank { full }
            if (full.isBlank() && thumb.isBlank()) continue
            add(
                MediaItem(
                    url = full.ifBlank { thumb },
                    thumbUrl = thumb,
                    alt = img.optString("alt").takeIf { it.isNotBlank() },
                    aspect = parseAspect(img.optJSONObject("aspectRatio")),
                ),
            )
        }
    }

    private fun parseAspect(ar: JSONObject?): Float? {
        if (ar == null) return null
        val w = ar.optInt("width", 0)
        val h = ar.optInt("height", 0)
        return if (w > 0 && h > 0) (w.toFloat() / h.toFloat()).coerceIn(0.4f, 2.5f) else null
    }

    private fun parseExternal(ext: JSONObject?): LinkCard? {
        if (ext == null) return null
        val uri = ext.optString("uri")
        if (uri.isBlank()) return null
        return LinkCard(
            url = uri,
            title = ext.optString("title").ifBlank { uri },
            description = ext.optString("description"),
            thumbUrl = ext.optString("thumb").takeIf { it.isNotBlank() },
        )
    }

    private fun parseRecordQuote(rec: JSONObject?): QuotePost? {
        if (rec == null) return null
        val type = rec.optString("\$type")
        if (!type.endsWith("viewRecord")) return null
        val uri = rec.optString("uri")
        val authorObj = rec.optJSONObject("author") ?: return null
        val author = parseAuthor(authorObj)
        val value = rec.optJSONObject("value") ?: JSONObject()
        val embeds = rec.optJSONArray("embeds")
        val media = if (embeds != null && embeds.length() > 0) parseEmbed(embeds.optJSONObject(0)).first else emptyList()
        return QuotePost(
            postKey = "bsky:$uri",
            author = author,
            text = value.optString("text"),
            url = webUrlFor(author.handle, uri),
            createdAtMs = parseIsoMs(value.optString("createdAt")),
            media = media,
        )
    }

    private fun parseAuthor(o: JSONObject): Author {
        val handle = o.optString("handle")
        return Author(
            network = Network.BLUESKY,
            id = o.optString("did").ifBlank { handle },
            handle = handle,
            name = o.optString("displayName").ifBlank { handle },
            avatarUrl = o.optString("avatar").takeIf { it.isNotBlank() },
            following = !o.optJSONObject("viewer")?.optString("following").isNullOrBlank(),
        )
    }

    fun webUrlFor(handle: String, atUri: String): String {
        val rkey = atUri.substringAfterLast('/')
        return if (handle.isNotBlank() && rkey.isNotBlank()) "https://bsky.app/profile/$handle/post/$rkey" else "https://bsky.app"
    }

    fun extractPdsEndpoint(sessionJson: JSONObject, fallbackPds: String): String {
        val services = sessionJson.optJSONObject("didDoc")?.optJSONArray("service")
        if (services != null) {
            for (i in 0 until services.length()) {
                val svc = services.optJSONObject(i) ?: continue
                if (svc.optString("type") == "AtprotoPersonalDataServer" || svc.optString("id").endsWith("#atproto_pds")) {
                    val ep = svc.optString("serviceEndpoint").trimEnd('/')
                    if (ep.startsWith("https://") || ep.startsWith("http://")) return ep
                }
            }
        }
        return fallbackPds.trimEnd('/')
    }

    fun parseIsoMs(raw: String): Long =
        if (raw.isBlank()) 0L else runCatching { Instant.parse(raw).toEpochMilli() }.getOrDefault(0L)
}
