package dev.mandel.layer.reed.net

import dev.mandel.layer.reed.model.Network
import dev.mandel.layer.reed.model.PostCodec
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
}
