package dev.mandel.layer.scroll.net

import dev.mandel.layer.scroll.model.Author
import dev.mandel.layer.scroll.model.AuthorProfile
import dev.mandel.layer.scroll.model.Counts
import dev.mandel.layer.scroll.model.LinkCard
import dev.mandel.layer.scroll.model.MediaItem
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.QuotePost
import dev.mandel.layer.scroll.model.Span
import dev.mandel.layer.scroll.model.SpanKind
import dev.mandel.layer.scroll.model.extractXStatusId
import dev.mandel.layer.scroll.model.statusNumber
import dev.mandel.layer.scroll.model.xStatusUrl
import java.time.Instant
import org.json.JSONObject

data class XDomBatch(
    val posts: List<Post>,
    val parseMisses: Int,
    val loggedOut: Boolean,
    val path: String = "",
    val scrollY: Int = 0,
    val profile: AuthorProfile? = null,
)

/**
 * Pure parser for JSON batches emitted by Scroll's passive X observer, plus
 * the origin-scoped observer script injected only on `https://x.com`.
 *
 * Captures X's own authenticated first-party GraphQL responses (`HomeTimeline`,
 * `HomeLatestTimeline`, `TweetDetail`, `UserTweets`, `UserByScreenName`) via
 * read-only `fetch`/`XHR` response cloning — delivering 25-40 full tweets in
 * one ~300ms burst — with the passive DOM `MutationObserver` as a fallback.
 * Zero forged requests, zero anti-bot bypass, zero automated actions.
 */
object XDomParser {
    const val EXTRACTOR_VERSION = 4

    fun parseBatch(raw: String, nowMs: Long = System.currentTimeMillis()): XDomBatch {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return XDomBatch(emptyList(), 0, false)
        val loggedOut = root.optBoolean("loggedOut", false)
        val parseMisses = root.optInt("parseMisses", 0)
        val path = root.optString("path")
        val scrollY = root.optInt("scrollY", 0)
        val profile = root.optJSONObject("profile")?.let { parseProfileJson(it) }
        val arr = root.optJSONArray("posts") ?: return XDomBatch(emptyList(), parseMisses, loggedOut, path, scrollY, profile)

        val out = ArrayList<Post>(arr.length())
        var lastOriginalSortMs: Long? = null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val handle = o.optString("handle").trim().removePrefix("@")
            if (id.isBlank() || handle.isBlank()) continue
            val url = o.optString("url").ifBlank { "https://x.com/$handle/status/$id" }
            val createdMs = parseTimestampMs(o.optString("createdAt"))
            if (createdMs <= 0L) continue
            val explicitSortMs = parseTimestampMs(o.optString("sortAt"))
            val repostByName = o.optString("repostedBy").trim().takeIf { it.isNotBlank() }
            val repostedBy = repostByName?.let {
                Author(network = Network.X, id = it, handle = it, name = it)
            }
            // Prefer exact retweet timestamp from GraphQL when available; otherwise anchor
            // DOM-only reposts to the nearest original post above them in DOM order.
            val sortAtMs = if (repostedBy != null) {
                when {
                    explicitSortMs > 0L -> explicitSortMs
                    lastOriginalSortMs != null -> (lastOriginalSortMs - 1L).coerceAtLeast(createdMs)
                    scrollY <= 80 -> nowMs
                    else -> createdMs
                }
            } else {
                lastOriginalSortMs = createdMs
                createdMs
            }
            val author = Author(
                network = Network.X,
                id = handle.lowercase(),
                handle = handle,
                following = o.optBoolean("isFollowing"),
                name = o.optString("name").ifBlank { handle },
                avatarUrl = o.optString("avatarUrl").takeIf { it.startsWith("http") },
            )
            val text = o.optString("text")
            val spans = buildList {
                val links = o.optJSONArray("links")
                if (links != null) {
                    for (j in 0 until links.length()) {
                        val l = links.optJSONObject(j) ?: continue
                        val label = l.optString("label")
                        val href = l.optString("href")
                        if (label.isBlank() || href.isBlank()) continue
                        val idx = text.indexOf(label)
                        if (idx >= 0) {
                            val kind = when {
                                label.startsWith("@") -> SpanKind.MENTION
                                label.startsWith("#") -> SpanKind.TAG
                                else -> SpanKind.LINK
                            }
                            add(Span(idx, idx + label.length, kind, href))
                        }
                    }
                }
            }.sortedBy { it.start }
            val media = parseMedia(o)
            val quote = o.optJSONObject("quote")?.let { q ->
                val qHandle = q.optString("handle").trim().removePrefix("@")
                val qText = q.optString("text").trim()
                val link = q.optString("url").trim()
                val id = extractXStatusId(link) ?: q.optString("id").statusNumber()
                if (qHandle.isBlank() && qText.isBlank() && id == null) null
                else QuotePost(
                    postKey = if (id != null) "x:$id" else "x:quote:$qHandle:${qText.hashCode()}",
                    author = Author(
                        network = Network.X,
                        id = qHandle.lowercase(),
                        handle = qHandle,
                        name = q.optString("name").ifBlank { qHandle },
                        avatarUrl = q.optString("avatarUrl").takeIf { it.startsWith("http") },
                    ),
                    text = qText,
                    url = link.ifBlank { id?.let { xStatusUrl(qHandle, it) }.orEmpty() },
                    createdAtMs = parseTimestampMs(q.optString("createdAt")),
                    media = parseMedia(q),
                )
            }
            val card = o.optJSONObject("card")?.let { c ->
                val cUrl = c.optString("url")
                val cTitle = c.optString("title")
                if (cUrl.isBlank() && cTitle.isBlank()) null
                else LinkCard(
                    url = cUrl.ifBlank { url },
                    title = cTitle.ifBlank { cUrl },
                    description = c.optString("description"),
                    thumbUrl = c.optString("thumbUrl").takeIf { it.startsWith("http") },
                )
            }
            val counts = o.optJSONObject("counts")?.let { c ->
                val r = c.optInt("r", 0)
                val rp = c.optInt("rp", 0)
                val l = c.optInt("l", 0)
                if (r > 0 || rp > 0 || l > 0) Counts(replies = r, reposts = rp, likes = l) else null
            }
            out += Post(
                postKey = "x:$id",
                network = Network.X,
                nativeId = id,
                url = url,
                author = author,
                text = text,
                spans = spans,
                createdAtMs = createdMs,
                sortAtMs = sortAtMs,
                repostedBy = repostedBy,
                parentId = o.optString("parentId").takeIf { it.isNotBlank() },
                rootId = o.optString("rootId").takeIf { it.isNotBlank() },
                replyToHandle = o.optString("replyTo").trim().removePrefix("@").takeIf { it.isNotBlank() },
                media = media,
                quote = quote,
                card = card,
                counts = counts,
            )
        }
        return XDomBatch(
            posts = out,
            parseMisses = parseMisses,
            loggedOut = loggedOut,
            path = path,
            scrollY = scrollY,
            profile = profile,
        )
    }

    private fun parseMedia(o: JSONObject): List<MediaItem> = buildList {
        val imgs = o.optJSONArray("media")
        if (imgs != null) {
            for (j in 0 until imgs.length()) {
                val m = imgs.optJSONObject(j) ?: continue
                val src = m.optString("url")
                if (!src.startsWith("http")) continue
                val aspect = if (m.has("aspect")) m.optDouble("aspect", 0.0).toFloat().takeIf { it > 0.1f } else null
                add(
                    MediaItem(
                        url = src,
                        thumbUrl = src,
                        alt = m.optString("alt").takeIf { it.isNotBlank() && it != "Image" },
                        aspect = aspect,
                        isVideo = m.optBoolean("isVideo", false),
                    ),
                )
            }
        }
    }

    private fun parseTimestampMs(raw: String): Long {
        if (raw.isBlank()) return 0L
        raw.toLongOrNull()?.let { if (it > 1_000_000_000_000L) return it }
        return runCatching { Instant.parse(raw).toEpochMilli() }.getOrDefault(0L)
    }

    private fun parseProfileJson(o: JSONObject): AuthorProfile? {
        val handle = o.optString("handle").trim().removePrefix("@")
        if (handle.isBlank()) return null
        val followersInt = o.optInt("followersCount", -1)
        val followingInt = o.optInt("followingCount", -1)
        val followersStr = o.optString("followers").trim()
        val followingStr = o.optString("following").trim()
        return AuthorProfile(
            network = Network.X,
            id = handle.lowercase(),
            handle = handle,
            name = o.optString("name").ifBlank { handle },
            avatarUrl = o.optString("avatarUrl").takeIf { it.startsWith("http") },
            description = o.optString("description").trim(),
            followersCount = if (followersInt >= 0) followersInt else parseCompactNumber(followersStr),
            followsCount = if (followingInt >= 0) followingInt else parseCompactNumber(followingStr),
            postsCount = o.optInt("postsCount", 0),
            followersLabel = followersStr.takeIf { it.isNotBlank() },
            followingLabel = followingStr.takeIf { it.isNotBlank() },
            followingKnown = o.optBoolean("isFollowing", false),
            followedBy = o.optBoolean("followedBy", false),
        )
    }

    internal fun parseCompactNumber(raw: String): Int {
        val clean = raw.trim().uppercase().replace(",", "")
        if (clean.isEmpty()) return 0
        val mult = when {
            clean.endsWith("M") -> 1_000_000.0
            clean.endsWith("K") -> 1_000.0
            else -> 1.0
        }
        val num = clean.trimEnd('M', 'K').toDoubleOrNull() ?: return 0
        return (num * mult).toInt().coerceAtLeast(0)
    }

}
