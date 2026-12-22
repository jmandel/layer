package dev.mandel.layer.reed

import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.InputModality
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.reed.ai.AiDescribeState
import dev.mandel.layer.reed.db.PendingSavedDelete
import dev.mandel.layer.reed.db.ReedStore
import dev.mandel.layer.reed.db.StoredSavedRow
import dev.mandel.layer.reed.model.Author
import dev.mandel.layer.reed.model.ImageInsight
import dev.mandel.layer.reed.model.Network
import dev.mandel.layer.reed.model.Post
import dev.mandel.layer.reed.model.PostCodec
import dev.mandel.layer.reed.sync.LayerGateway
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

internal class InMemoryReedStore : ReedStore {
    private val posts = LinkedHashMap<String, Pair<Post, Long>>()
    private val saved = LinkedHashMap<String, StoredSavedRow>()
    private val pendingDeletes = LinkedHashMap<String, Long>()
    private val meta = LinkedHashMap<String, String>()
    private val insights = LinkedHashMap<String, ImageInsight>()

    @Synchronized
    override fun trimOldPosts(maxPerNetwork: Int) {
        for (net in Network.entries) {
            val keep = posts.values
                .filter { it.first.network == net }
                .sortedByDescending { it.second }
                .take(maxPerNetwork)
                .mapTo(HashSet()) { it.first.postKey }
            val it = posts.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.value.first.network == net && e.key !in keep) it.remove()
            }
        }
    }

    @Synchronized
    override fun loadPosts(limit: Int): List<Post> =
        posts.values.map { it.first }.sortedByDescending { it.sortAtMs }.take(limit)

    @Synchronized
    override fun upsertPosts(posts: List<Post>, nowMs: Long) {
        for (p in posts) {
            this.posts[p.postKey] = p to nowMs
        }
    }

    @Synchronized
    override fun updatePostJson(postKey: String, json: String) {
        val decoded = PostCodec.decode(json) ?: return
        posts[postKey]?.let { posts[postKey] = decoded to it.second }
        saved[postKey]?.let { saved[postKey] = it.copy(post = decoded) }
    }

    @Synchronized
    override fun clearNetworkPosts(network: Network) {
        val it = posts.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.first.network == network) it.remove()
        }
    }

    @Synchronized
    override fun loadSavedRows(): List<StoredSavedRow> =
        saved.values.sortedByDescending { it.savedAtMs }

    @Synchronized
    override fun upsertSavedRow(post: Post, savedAtMs: Long, syncedToLayer: Boolean, pendingPush: Boolean) {
        saved[post.postKey] = StoredSavedRow(
            post = post,
            savedAtMs = savedAtMs,
            syncedToLayer = syncedToLayer,
            pendingPush = pendingPush,
        )
    }

    @Synchronized
    override fun deleteSavedRow(postKey: String) {
        saved.remove(postKey)
    }

    @Synchronized
    override fun markSavedSynced(postKey: String, savedAtMs: Long) {
        val cur = saved[postKey] ?: return
        if (cur.savedAtMs == savedAtMs) {
            saved[postKey] = cur.copy(syncedToLayer = true, pendingPush = false)
        }
    }

    @Synchronized
    override fun loadPendingSavedDeletes(): List<PendingSavedDelete> =
        pendingDeletes.entries
            .sortedBy { it.value }
            .map { PendingSavedDelete(postKey = it.key, deletedAtMs = it.value) }

    @Synchronized
    override fun upsertPendingSavedDelete(postKey: String, deletedAtMs: Long) {
        pendingDeletes[postKey] = deletedAtMs
    }

    @Synchronized
    override fun deletePendingSavedDelete(postKey: String, deletedAtMs: Long?) {
        if (deletedAtMs == null || pendingDeletes[postKey] == deletedAtMs) {
            pendingDeletes.remove(postKey)
        }
    }

    @Synchronized
    override fun inTransaction(block: () -> Unit) {
        block()
    }

    @Synchronized
    override fun getMeta(key: String): String? = meta[key]

    @Synchronized
    override fun setMeta(key: String, value: String?) {
        if (value == null) meta.remove(key) else meta[key] = value
    }

    @Synchronized
    override fun loadImageInsights(limit: Int): Map<String, ImageInsight> =
        insights.values.sortedByDescending { it.updatedAtMs }.take(limit).associateBy { it.url }

    @Synchronized
    override fun upsertImageInsight(insight: ImageInsight) {
        insights[insight.url] = insight
    }
}

internal class FakeLayerGateway : LayerGateway {
    var available: Boolean = true
    var failSets: Boolean = false
    var failDeletes: Boolean = false
    var failLists: Boolean = false
    var failLegacyListForSaved: Boolean = false

    val records: MutableMap<String, MutableMap<String, JSONObject>> = LinkedHashMap()
    val ops: MutableList<String> = CopyOnWriteArrayList()

    override fun isAvailable(): Boolean = available

    @Synchronized
    override fun list(coll: String): JSONObject {
        ops += "list:$coll"
        if (failLists) throw RuntimeException("layer list failed")
        if (failLegacyListForSaved && coll == "reed.saved") {
            throw AssertionError("Expected paged listAllPaged for reed.saved, not single-shot list()")
        }
        return snapshot(coll)
    }

    @Synchronized
    override fun listAllPaged(coll: String): JSONObject {
        ops += "listAllPaged:$coll"
        if (failLists) throw RuntimeException("layer listAllPaged failed")
        return snapshot(coll)
    }

    @Synchronized
    override fun set(coll: String, id: String, fields: JSONObject, lazy: Boolean) {
        ops += "set:$coll/$id"
        if (failSets) throw RuntimeException("layer set failed")
        records.getOrPut(coll) { LinkedHashMap() }[id] = JSONObject(fields.toString())
    }

    @Synchronized
    override fun delete(coll: String, id: String) {
        ops += "delete:$coll/$id"
        if (failDeletes) throw RuntimeException("layer delete failed")
        records[coll]?.remove(id)
    }

    @Synchronized
    fun putSavedRecord(post: Post, savedAtMs: Long) {
        val id = dev.mandel.layer.reed.sync.ReedLayerSync.shortHash(post.postKey)
        records.getOrPut("reed.saved") { LinkedHashMap() }[id] = JSONObject()
            .put("postKey", post.postKey)
            .put("network", post.network.wire)
            .put("savedAtMs", savedAtMs)
            .put("json", PostCodec.encode(post))
    }

    private fun snapshot(coll: String): JSONObject {
        val out = JSONObject()
        records[coll]?.forEach { (id, obj) -> out.put(id, JSONObject(obj.toString())) }
        return out
    }
}

internal class FakeAiReaderBackend(
    var caps: Capabilities? = null,
    var layerFlowFactory: (imageUrl: String, profile: Profile, allowCloud: Boolean) -> Flow<AiDescribeState> = { _, _, _ -> emptyFlow() },
    var nanoFlowFactory: (imageUrl: String, allowDownload: Boolean) -> Flow<AiDescribeState> = { _, _ -> emptyFlow() },
) : AiReaderBackend {
    override suspend fun transcribeUrl(imageUrl: String): Result<String> = Result.success("")
    override suspend fun probeLayerCapabilities(): Capabilities? = caps
    override fun describeViaLayer(
        imageUrl: String,
        profile: Profile,
        ocrText: String?,
        postContext: String?,
        allowCloud: Boolean,
    ): Flow<AiDescribeState> = layerFlowFactory(imageUrl, profile, allowCloud)

    override fun describeUrl(
        imageUrl: String,
        ocrText: String?,
        postContext: String?,
        allowDownload: Boolean,
    ): Flow<AiDescribeState> = nanoFlowFactory(imageUrl, allowDownload)
}

internal fun sampleBskyPost(
    index: Int,
    sortAtMs: Long = index * 1_000L,
): Post {
    val uri = "at://did:plc:alice/app.bsky.feed.post/post$index"
    return Post(
        postKey = "bsky:$uri",
        network = Network.BLUESKY,
        nativeId = uri,
        url = "https://bsky.app/profile/alice.bsky.social/post/post$index",
        author = Author(Network.BLUESKY, "did:plc:alice", "alice.bsky.social", "Alice"),
        text = "Post #$index",
        createdAtMs = sortAtMs,
        sortAtMs = sortAtMs,
    )
}

internal fun sampleXPost(
    id: String,
    handle: String = "alice",
    sortAtMs: Long = 1_700_000_000_000L,
): Post = Post(
    postKey = "x:$id",
    network = Network.X,
    nativeId = id,
    url = "https://x.com/$handle/status/$id",
    author = Author(Network.X, handle.lowercase(), handle, handle),
    text = "X post $id",
    createdAtMs = sortAtMs,
    sortAtMs = sortAtMs,
)

internal fun bskyTimelineJson(posts: List<Post>, cursor: String?): String {
    val feed = JSONArray()
    for (p in posts) {
        val iso = java.time.Instant.ofEpochMilli(p.createdAtMs).toString()
        val item = JSONObject().put(
            "post",
            JSONObject()
                .put("uri", p.nativeId)
                .put("cid", "cid-${p.nativeId.substringAfterLast('/')}")
                .put(
                    "author",
                    JSONObject()
                        .put("did", p.author.id)
                        .put("handle", p.author.handle)
                        .put("displayName", p.author.name),
                )
                .put(
                    "record",
                    JSONObject()
                        .put("text", p.text)
                        .put("createdAt", iso),
                )
                .put("indexedAt", iso),
        )
        feed.put(item)
    }
    val root = JSONObject().put("feed", feed)
    if (cursor != null) root.put("cursor", cursor)
    return root.toString()
}

internal fun sampleProfile(id: String, local: Boolean = true): Profile = Profile(
    id = id,
    label = "Model $id",
    accountId = if (local) "local" else "cloud",
    modelId = id,
    provider = if (local) Provider.GEMMA else Provider.OPENROUTER,
    local = local,
    inputs = setOf(InputModality.TEXT, InputModality.IMAGE),
    availability = Availability.READY,
)
