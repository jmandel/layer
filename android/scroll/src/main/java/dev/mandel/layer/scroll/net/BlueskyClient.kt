package dev.mandel.layer.scroll.net

import dev.mandel.layer.scroll.model.AuthorProfile
import dev.mandel.layer.scroll.model.BlueskySession
import dev.mandel.layer.scroll.model.Post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant

/**
 * Official ATProto XRPC client for Bluesky (`com.atproto.*` and `app.bsky.*`).
 * Supports custom PDS hosts, automatic Mutex-guarded token refresh, timeline
 * pagination, threads, and optimistic Like/Repost/Reply writes.
 */
class BlueskyClient internal constructor(
    private val http: OkHttpClient,
    private val loadSession: () -> BlueskySession?,
    private val saveSession: (BlueskySession) -> Unit,
    private val clearSession: () -> Unit,
) {
    constructor(
        http: OkHttpClient,
        store: SessionStore,
    ) : this(
        http = http,
        loadSession = store::load,
        saveSession = store::save,
        clearSession = store::clear,
    )

    private val refreshMutex = Mutex()
    @Volatile
    private var cachedSession: BlueskySession? = null

    fun currentSession(): BlueskySession? = cachedSession

    suspend fun hydrateSession(): BlueskySession? = withContext(Dispatchers.IO) {
        val loaded = loadSession()
        cachedSession = loaded
        loaded
    }

    suspend fun login(identifier: String, appPassword: String, pdsInput: String = SessionStore.DEFAULT_PDS): BlueskySession =
        withContext(Dispatchers.IO) {
            val base = normalizePds(pdsInput)
            val payload = JSONObject().apply {
                put("identifier", identifier.trim().removePrefix("@"))
                put("password", appPassword.trim())
            }
            val req = Request.Builder()
                .url("$base/xrpc/com.atproto.server.createSession")
                .post(payload.toString().toRequestBody(JSON_TYPE))
                .build()
            val body = executeForBody(req)
            val obj = JSONObject(body)
            val session = BlueskySession(
                did = obj.getString("did"),
                handle = obj.optString("handle").ifBlank { identifier.trim().removePrefix("@") },
                pds = BlueskyParser.extractPdsEndpoint(obj, base),
                accessJwt = obj.getString("accessJwt"),
                refreshJwt = obj.getString("refreshJwt"),
            )
            saveSession(session)
            cachedSession = session
            session
        }

    fun logout() {
        cachedSession = null
        clearSession()
    }

    suspend fun getTimeline(cursor: String? = null, limit: Int = 50): TimelinePage {
        val body = authedGet("app.bsky.feed.getTimeline") { b ->
            b.addQueryParameter("limit", limit.coerceIn(1, 100).toString())
            if (!cursor.isNullOrBlank()) b.addQueryParameter("cursor", cursor)
        }
        return BlueskyParser.parseTimeline(body)
    }

    suspend fun getPostThread(uri: String, depth: Int = 6): ParsedThread {
        val body = authedGet("app.bsky.feed.getPostThread") { b ->
            b.addQueryParameter("uri", uri)
            b.addQueryParameter("depth", depth.toString())
        }
        return BlueskyParser.parseThread(body)
    }

    suspend fun getProfile(actor: String): AuthorProfile {
        val body = authedGet("app.bsky.actor.getProfile") { b ->
            b.addQueryParameter("actor", actor.trim().removePrefix("@"))
        }
        return BlueskyParser.parseProfile(body)
    }

    suspend fun getAuthorFeed(actor: String, cursor: String? = null, limit: Int = 30): TimelinePage {
        val body = authedGet("app.bsky.feed.getAuthorFeed") { b ->
            b.addQueryParameter("actor", actor.trim().removePrefix("@"))
            b.addQueryParameter("limit", limit.coerceIn(1, 100).toString())
            if (!cursor.isNullOrBlank()) b.addQueryParameter("cursor", cursor)
        }
        return BlueskyParser.parseTimeline(body)
    }

    suspend fun follow(did: String): String {
        val session = requireSession()
        val body = authedPost("com.atproto.repo.createRecord", JSONObject().apply {
            put("repo", session.did)
            put("collection", "app.bsky.graph.follow")
            put("record", JSONObject().apply {
                put("\$type", "app.bsky.graph.follow")
                put("subject", did)
                put("createdAt", Instant.now().toString())
            })
        })
        return JSONObject(body).getString("uri")
    }

    suspend fun unfollow(followUri: String) {
        deleteRecordByUri("app.bsky.graph.follow", followUri)
    }

    suspend fun like(post: Post): String {
        val cid = post.viewer?.cid?.takeIf { it.isNotBlank() } ?: throw IOException("Missing post CID")
        val session = requireSession()
        val body = authedPost("com.atproto.repo.createRecord", JSONObject().apply {
            put("repo", session.did)
            put("collection", "app.bsky.feed.like")
            put("record", JSONObject().apply {
                put("\$type", "app.bsky.feed.like")
                put("subject", JSONObject().put("uri", post.nativeId).put("cid", cid))
                put("createdAt", Instant.now().toString())
            })
        })
        return JSONObject(body).getString("uri")
    }

    suspend fun unlike(likeUri: String) {
        deleteRecordByUri("app.bsky.feed.like", likeUri)
    }

    suspend fun repost(post: Post): String {
        val cid = post.viewer?.cid?.takeIf { it.isNotBlank() } ?: throw IOException("Missing post CID")
        val session = requireSession()
        val body = authedPost("com.atproto.repo.createRecord", JSONObject().apply {
            put("repo", session.did)
            put("collection", "app.bsky.feed.repost")
            put("record", JSONObject().apply {
                put("\$type", "app.bsky.feed.repost")
                put("subject", JSONObject().put("uri", post.nativeId).put("cid", cid))
                put("createdAt", Instant.now().toString())
            })
        })
        return JSONObject(body).getString("uri")
    }

    suspend fun unrepost(repostUri: String) {
        deleteRecordByUri("app.bsky.feed.repost", repostUri)
    }

    suspend fun reply(parent: Post, text: String): String {
        val parentCid = parent.viewer?.cid?.takeIf { it.isNotBlank() } ?: throw IOException("Missing parent CID")
        val hasRoot = !parent.rootId.isNullOrBlank() && !parent.rootCid.isNullOrBlank()
        val rootUri = if (hasRoot) parent.rootId!! else parent.nativeId
        val rootCid = if (hasRoot) parent.rootCid!! else parentCid
        val trimmed = text.trim()
        val session = requireSession()
        val facets = detectOutboundFacets(trimmed)
        val record = JSONObject().apply {
            put("\$type", "app.bsky.feed.post")
            put("text", trimmed)
            if (facets.length() > 0) put("facets", facets)
            put("reply", JSONObject().apply {
                put("root", JSONObject().put("uri", rootUri).put("cid", rootCid))
                put("parent", JSONObject().put("uri", parent.nativeId).put("cid", parentCid))
            })
            put("createdAt", Instant.now().toString())
        }
        val body = authedPost("com.atproto.repo.createRecord", JSONObject().apply {
            put("repo", session.did)
            put("collection", "app.bsky.feed.post")
            put("record", record)
        })
        return JSONObject(body).getString("uri")
    }

    private suspend fun deleteRecordByUri(collection: String, recordUri: String) {
        val rkey = recordUri.substringAfterLast('/')
        if (rkey.isBlank()) return
        val session = requireSession()
        authedPost("com.atproto.repo.deleteRecord", JSONObject().apply {
            put("repo", session.did)
            put("collection", collection)
            put("rkey", rkey)
        })
    }

    private suspend fun authedGet(
        nsid: String,
        params: (okhttp3.HttpUrl.Builder) -> Unit,
    ): String = withAuthRetry { session ->
        val base = "${session.pds}/xrpc/$nsid".toHttpUrlOrNull() ?: throw IOException("Invalid PDS URL")
        val url = base.newBuilder().apply(params).build()
        Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${session.accessJwt}")
            .get()
            .build()
    }

    private suspend fun authedPost(nsid: String, json: JSONObject): String = withAuthRetry { session ->
        Request.Builder()
            .url("${session.pds}/xrpc/$nsid")
            .header("Authorization", "Bearer ${session.accessJwt}")
            .post(json.toString().toRequestBody(JSON_TYPE))
            .build()
    }

    private suspend fun withAuthRetry(buildRequest: (BlueskySession) -> Request): String = withContext(Dispatchers.IO) {
        val first = requireSession()
        val (code, body) = response(buildRequest(first)).use { res ->
            res.code to res.body?.string().orEmpty()
        }
        if (code in 200..299) return@withContext body
        if (isExpiredAuth(code, body)) {
            val refreshed = refreshSessionLocked(first)
            val (retryCode, retryBody) = response(buildRequest(refreshed)).use { retry ->
                retry.code to retry.body?.string().orEmpty()
            }
            if (retryCode in 200..299) return@withContext retryBody
            throw IOException(extractErrorMessage(retryCode, retryBody))
        }
        throw IOException(extractErrorMessage(code, body))
    }

    private suspend fun refreshSessionLocked(stale: BlueskySession): BlueskySession = refreshMutex.withLock {
        val current = cachedSession ?: throw IOException("Signed out")
        if (current.did != stale.did) throw IOException("Account changed")
        if (current.accessJwt != stale.accessJwt) return current
        val req = Request.Builder()
            .url("${stale.pds}/xrpc/com.atproto.server.refreshSession")
            .header("Authorization", "Bearer ${stale.refreshJwt}")
            .post(ByteArray(0).toRequestBody(null))
            .build()
        val (code, body) = response(req).use { res ->
            res.code to res.body?.string().orEmpty()
        }
        if (cachedSession !== stale) throw IOException("Signed out")
        if (code !in 200..299) {
            if (isRefreshAuthRejection(code)) {
                cachedSession = null
                clearSession()
                throw IOException("Bluesky session expired — please sign in again")
            }
            throw IOException(extractErrorMessage(code, body))
        }
        val obj = runCatching { JSONObject(body) }.getOrElse {
            throw IOException("Invalid response from Bluesky")
        }
        val next = BlueskySession(
            did = obj.optString("did").ifBlank { stale.did },
            handle = obj.optString("handle").ifBlank { stale.handle },
            pds = BlueskyParser.extractPdsEndpoint(obj, stale.pds),
            accessJwt = obj.getString("accessJwt"),
            refreshJwt = obj.getString("refreshJwt"),
        )
        // Re-check logout after network call before persisting.
        if (cachedSession !== stale) throw IOException("Signed out")
        saveSession(next)
        cachedSession = next
        next
    }

    private suspend fun response(request: Request): okhttp3.Response =
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    continuation.resume(response) { _, res, _ -> res.close() }
                }
            })
        }

    private suspend fun executeForBody(req: Request): String {
        response(req).use { res ->
            val body = res.body?.string().orEmpty()
            if (res.code !in 200..299) throw IOException(extractErrorMessage(res.code, body))
            return body
        }
    }

    private fun requireSession(): BlueskySession =
        cachedSession ?: throw IOException("Not signed in to Bluesky")

    private fun isExpiredAuth(code: Int, body: String): Boolean {
        if (code == 401) return true
        return code == 400 && (body.contains("ExpiredToken", ignoreCase = true) || body.contains("InvalidToken", ignoreCase = true))
    }

    private fun isRefreshAuthRejection(code: Int): Boolean = code == 400 || code == 401

    private fun extractErrorMessage(code: Int, body: String): String {
        val msg = runCatching { JSONObject(body).optString("message") }.getOrDefault("")
        return if (msg.isNotBlank()) msg else "Bluesky HTTP $code"
    }

    private fun normalizePds(raw: String): String {
        val trimmed = raw.trim().ifBlank { SessionStore.DEFAULT_PDS }.trimEnd('/')
        return if (trimmed.startsWith("https://") || trimmed.startsWith("http://")) trimmed else "https://$trimmed"
    }

    companion object {
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        private val URL_REGEX = Regex("""https?://[^\s<>()\[\]]+""")
        private val TAG_REGEX = Regex("""(?<![\w/])#([A-Za-z][A-Za-z0-9_]{0,63})""")

        /** Builds ATProto UTF-8 byte-offset facets for links and hashtags in outbound replies. */
        fun detectOutboundFacets(text: String): JSONArray {
            val facets = JSONArray()
            for (m in URL_REGEX.findAll(text)) {
                val raw = m.value.trimEnd('.', ',', ';', '!', '?', ')')
                val startByte = text.substring(0, m.range.first).toByteArray(Charsets.UTF_8).size
                val endByte = startByte + raw.toByteArray(Charsets.UTF_8).size
                facets.put(
                    JSONObject().apply {
                        put("index", JSONObject().put("byteStart", startByte).put("byteEnd", endByte))
                        put("features", JSONArray().put(JSONObject().put("\$type", "app.bsky.richtext.facet#link").put("uri", raw)))
                    },
                )
            }
            for (m in TAG_REGEX.findAll(text)) {
                val startByte = text.substring(0, m.range.first).toByteArray(Charsets.UTF_8).size
                val endByte = startByte + m.value.toByteArray(Charsets.UTF_8).size
                facets.put(
                    JSONObject().apply {
                        put("index", JSONObject().put("byteStart", startByte).put("byteEnd", endByte))
                        put("features", JSONArray().put(JSONObject().put("\$type", "app.bsky.richtext.facet#tag").put("tag", m.groupValues[1])))
                    },
                )
            }
            return facets
        }
    }
}
