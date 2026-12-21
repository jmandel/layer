package dev.mandel.layer.reed.net

import dev.mandel.layer.reed.model.Network
import dev.mandel.layer.reed.model.SpanKind
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BlueskyParserTest {

    @Test
    fun `converts UTF-8 byte facet indices across multi-byte emoji and CJK`() {
        // "🎉 hi 日本語 https://example.com #reed"
        val text = "🎉 hi 日本語 https://example.com #reed"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val linkStartByte = bytes.indexOfSlice("https://example.com".toByteArray(Charsets.UTF_8))
        val linkEndByte = linkStartByte + "https://example.com".toByteArray(Charsets.UTF_8).size
        val tagStartByte = bytes.indexOfSlice("#reed".toByteArray(Charsets.UTF_8))
        val tagEndByte = tagStartByte + "#reed".toByteArray(Charsets.UTF_8).size

        val json = """
        {
          "cursor": "cur-1",
          "feed": [{
            "post": {
              "uri": "at://did:plc:abc/app.bsky.feed.post/3k1",
              "cid": "cid1",
              "author": {
                "did": "did:plc:abc",
                "handle": "alice.bsky.social",
                "displayName": "Alice",
                "avatar": "https://cdn.bsky.app/avatar.jpg"
              },
              "record": {
                "text": "$text",
                "createdAt": "2026-12-20T12:00:00.000Z",
                "facets": [
                  {
                    "index": {"byteStart": $linkStartByte, "byteEnd": $linkEndByte},
                    "features": [{"${'$'}type": "app.bsky.richtext.facet#link", "uri": "https://example.com"}]
                  },
                  {
                    "index": {"byteStart": $tagStartByte, "byteEnd": $tagEndByte},
                    "features": [{"${'$'}type": "app.bsky.richtext.facet#tag", "tag": "reed"}]
                  }
                ]
              },
              "replyCount": 2,
              "repostCount": 3,
              "likeCount": 14,
              "viewer": {"like": "at://did:plc:me/app.bsky.feed.like/9"}
            }
          }]
        }
        """.trimIndent()

        val page = BlueskyParser.parseTimeline(json)
        assertEquals("cur-1", page.cursor)
        assertEquals(1, page.posts.size)
        val post = page.posts[0]
        assertEquals(Network.BLUESKY, post.network)
        assertEquals("https://bsky.app/profile/alice.bsky.social/post/3k1", post.url)
        assertEquals(2, post.spans.size)

        val linkSpan = post.spans[0]
        assertEquals(SpanKind.LINK, linkSpan.kind)
        assertEquals("https://example.com", post.text.substring(linkSpan.start, linkSpan.end))

        val tagSpan = post.spans[1]
        assertEquals(SpanKind.TAG, tagSpan.kind)
        assertEquals("#reed", post.text.substring(tagSpan.start, tagSpan.end))
        assertTrue(post.viewer?.isLiked == true)
        assertEquals(14, post.counts?.likes)
    }

    @Test
    fun `repost uses indexedAt for sortAtMs and records repostedBy`() {
        val json = """
        {
          "feed": [{
            "post": {
              "uri": "at://did:plc:orig/app.bsky.feed.post/p1",
              "cid": "cid-p1",
              "author": {"did": "did:plc:orig", "handle": "orig.bsky.social", "displayName": "Orig"},
              "record": {"text": "Hello", "createdAt": "2026-12-20T10:00:00Z"}
            },
            "reason": {
              "${'$'}type": "app.bsky.feed.defs#reasonRepost",
              "by": {"did": "did:plc:bob", "handle": "bob.bsky.social", "displayName": "Bob"},
              "indexedAt": "2026-12-20T15:30:00Z"
            }
          }]
        }
        """.trimIndent()

        val post = BlueskyParser.parseTimeline(json).posts.single()
        assertNotNull(post.repostedBy)
        assertEquals("bob.bsky.social", post.repostedBy?.handle)
        assertTrue(post.sortAtMs > post.createdAtMs)
    }

    @Test
    fun `parses thread parents focus and replies`() {
        val json = """
        {
          "thread": {
            "parent": {
              "post": {
                "uri": "at://did:plc:1/app.bsky.feed.post/root",
                "cid": "c-root",
                "author": {"did": "did:plc:1", "handle": "one.bsky.social", "displayName": "One"},
                "record": {"text": "Root post", "createdAt": "2026-12-20T09:00:00Z"}
              }
            },
            "post": {
              "uri": "at://did:plc:2/app.bsky.feed.post/mid",
              "cid": "c-mid",
              "author": {"did": "did:plc:2", "handle": "two.bsky.social", "displayName": "Two"},
              "record": {"text": "Focus post", "createdAt": "2026-12-20T09:05:00Z"}
            },
            "replies": [
              {
                "post": {
                  "uri": "at://did:plc:3/app.bsky.feed.post/r1",
                  "cid": "c-r1",
                  "author": {"did": "did:plc:3", "handle": "three.bsky.social", "displayName": "Three"},
                  "record": {"text": "Nice!", "createdAt": "2026-12-20T09:10:00Z"}
                }
              }
            ]
          }
        }
        """.trimIndent()

        val thread = BlueskyParser.parseThread(json)
        assertEquals(1, thread.parents.size)
        assertEquals("Root post", thread.parents[0].text)
        assertEquals("Focus post", thread.focus?.text)
        assertEquals(1, thread.replies.size)
        assertEquals("Nice!", thread.replies[0].text)
    }

    @Test
    fun `extracts PDS endpoint from didDoc`() {
        val obj = JSONObject(
            """
            {
              "didDoc": {
                "service": [
                  {"id": "#atproto_pds", "serviceEndpoint": "https://mushroom.us-east.host.bsky.network/"}
                ]
              }
            }
            """.trimIndent(),
        )
        assertEquals("https://mushroom.us-east.host.bsky.network", BlueskyParser.extractPdsEndpoint(obj, "https://bsky.social"))
        assertEquals("https://bsky.social", BlueskyParser.extractPdsEndpoint(JSONObject(), "https://bsky.social/"))
    }

    @Test
    fun `detects outbound UTF-8 byte facets for links and hashtags`() {
        val text = "✨ Check https://bsky.app/docs. #LayerSuite"
        val facets = BlueskyClient.detectOutboundFacets(text)
        assertEquals(2, facets.length())
        val bytes = text.toByteArray(Charsets.UTF_8)

        val linkIdx = facets.getJSONObject(0).getJSONObject("index")
        val linkSlice = String(bytes.copyOfRange(linkIdx.getInt("byteStart"), linkIdx.getInt("byteEnd")), Charsets.UTF_8)
        assertEquals("https://bsky.app/docs", linkSlice)

        val tagIdx = facets.getJSONObject(1).getJSONObject("index")
        val tagSlice = String(bytes.copyOfRange(tagIdx.getInt("byteStart"), tagIdx.getInt("byteEnd")), Charsets.UTF_8)
        assertEquals("#LayerSuite", tagSlice)
    }

    @Test
    fun `parses Bluesky author profile with viewer follow state and counts`() {
        val json = """
        {
          "did": "did:plc:alice123",
          "handle": "alice.bsky.social",
          "displayName": "Alice Example",
          "avatar": "https://cdn.bsky.app/a.jpg",
          "description": "Building calm tools.",
          "followersCount": 1420,
          "followsCount": 210,
          "postsCount": 88,
          "viewer": {
            "following": "at://did:plc:me/app.bsky.graph.follow/3abc",
            "followedBy": "at://did:plc:alice123/app.bsky.graph.follow/3xyz"
          }
        }
        """.trimIndent()

        val profile = BlueskyParser.parseProfile(json)
        assertEquals("did:plc:alice123", profile.id)
        assertEquals("alice.bsky.social", profile.handle)
        assertEquals("Alice Example", profile.name)
        assertEquals("Building calm tools.", profile.description)
        assertEquals(1420, profile.followersCount)
        assertTrue(profile.isFollowing)
        assertTrue(profile.followedBy)
    }

    private fun ByteArray.indexOfSlice(needle: ByteArray): Int {
        outer@ for (i in 0..(size - needle.size)) {
            for (j in needle.indices) {
                if (this[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
