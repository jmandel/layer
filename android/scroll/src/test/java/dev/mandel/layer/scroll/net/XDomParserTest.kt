package dev.mandel.layer.scroll.net

import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.PostCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XDomParserTest {

    @Test
    fun `parses X batch with repost quote media and round-trips through PostCodec`() {
        val nowMs = 1_797_830_000_000L
        val payload = """
        {
          "type": "batch",
          "loggedOut": false,
          "parseMisses": 1,
          "posts": [
            {
              "id": "19001234567890",
              "url": "https://x.com/karpathy/status/19001234567890",
              "handle": "karpathy",
              "name": "Andrej Karpathy",
              "avatarUrl": "https://pbs.twimg.com/profile_images/1/a.jpg",
              "createdAt": "2026-12-20T18:00:00.000Z",
              "text": "Clean minimal tools win.",
              "repostedBy": "joshmandel",
              "media": [
                {"url": "https://pbs.twimg.com/media/abc.jpg", "alt": "Diagram"}
              ],
              "quote": {
                "name": "Simon Willison",
                "handle": "simonw",
                "text": "Small pieces loosely joined."
              }
            },
            {
              "id": "",
              "url": "https://x.com/ad/promoted",
              "handle": "ad",
              "name": "Ad"
            }
          ]
        }
        """.trimIndent()

        val batch = XDomParser.parseBatch(payload, nowMs)
        assertFalse(batch.loggedOut)
        assertEquals(1, batch.parseMisses)
        assertEquals(1, batch.posts.size)

        val post = batch.posts[0]
        assertEquals(Network.X, post.network)
        assertEquals("x:19001234567890", post.postKey)
        assertEquals("karpathy", post.author.handle)
        assertNotNull(post.repostedBy)
        assertEquals("joshmandel", post.repostedBy?.name)
        assertEquals(nowMs, post.sortAtMs)
        assertEquals(1, post.media.size)
        assertEquals("Diagram", post.media[0].alt)
        assertEquals("simonw", post.quote?.author?.handle)

        val encoded = PostCodec.encode(post)
        val decoded = PostCodec.decode(encoded)
        assertEquals(post, decoded)
    }

    @Test
    fun `detects logged out state`() {
        val batch = XDomParser.parseBatch("""{"type":"batch","loggedOut":true,"parseMisses":0,"items":[]}""")
        assertTrue(batch.loggedOut)
        assertTrue(batch.posts.isEmpty())
    }

    @Test
    fun `anchors deep repost sortAtMs to nearest preceding original post and parses profile`() {
        val nowMs = 1_797_830_000_000L
        val payload = """
        {
          "v": 2,
          "path": "/karpathy",
          "scrollY": 1800,
          "loggedOut": false,
          "parseMisses": 0,
          "profile": {
            "handle": "karpathy",
            "name": "Andrej Karpathy",
            "avatarUrl": "https://pbs.twimg.com/a.jpg",
            "description": "Eureka Labs",
            "followers": "1.2M",
            "following": "340",
            "isFollowing": true,
            "followedBy": false
          },
          "posts": [
            {
              "id": "1001",
              "handle": "karpathy",
              "name": "Andrej Karpathy",
              "createdAt": "2026-12-20T14:00:00.000Z",
              "text": "Original post"
            },
            {
              "id": "1002",
              "handle": "other",
              "name": "Other",
              "createdAt": "2026-12-19T08:00:00.000Z",
              "repostedBy": "Andrej Karpathy",
              "text": "Old post reposted deep in timeline"
            }
          ]
        }
        """.trimIndent()

        val batch = XDomParser.parseBatch(payload, nowMs)
        assertEquals(2, batch.posts.size)
        val orig = batch.posts[0]
        val repost = batch.posts[1]
        // Deep repost must NOT jump to nowMs; it stays anchored just below the preceding original post.
        assertTrue(repost.sortAtMs < orig.sortAtMs)
        assertTrue(repost.sortAtMs < nowMs)

        val prof = batch.profile
        assertNotNull(prof)
        assertEquals("karpathy", prof?.handle)
        assertEquals("1.2M", prof?.followersLabel)
        assertEquals(1_200_000, prof?.followersCount)
        assertTrue(prof?.isFollowing == true)
    }

    @Test
    fun `prefers exact GraphQL sortAt timestamp for reposts and parses media aspect ratio`() {
        val nowMs = 1_797_830_000_000L
        val payload = """
        {
          "v": 3,
          "path": "/home",
          "scrollY": 3200,
          "loggedOut": false,
          "parseMisses": 0,
          "posts": [
            {
              "id": "2001",
              "handle": "alice",
              "name": "Alice",
              "createdAt": "2026-12-18T10:00:00.000Z",
              "sortAt": "2026-12-20T16:30:00.000Z",
              "repostedBy": "Bob",
              "text": "Long form note tweet",
              "media": [
                {"url": "https://pbs.twimg.com/media/xyz.jpg", "alt": "Chart", "aspect": 1.777, "isVideo": false}
              ],
              "counts": {"r": 12, "rp": 34, "l": 560}
            }
          ]
        }
        """.trimIndent()

        val batch = XDomParser.parseBatch(payload, nowMs)
        val post = batch.posts.single()
        assertEquals(java.time.Instant.parse("2026-12-20T16:30:00.000Z").toEpochMilli(), post.sortAtMs)
        assertEquals(java.time.Instant.parse("2026-12-18T10:00:00.000Z").toEpochMilli(), post.createdAtMs)
        assertEquals(560, post.counts?.likes)
        assertTrue((post.media.single().aspect ?: 0f) > 1.7f)
    }
}
