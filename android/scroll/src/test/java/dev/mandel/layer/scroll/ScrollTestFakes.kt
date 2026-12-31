package dev.mandel.layer.scroll

import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.InputModality
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.scroll.ai.AiDescribeState
import dev.mandel.layer.scroll.db.Bookmark
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.scroll.db.ScrollStore

import dev.mandel.layer.scroll.model.Author
import dev.mandel.layer.scroll.model.ImageInsight
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.model.PostCodec
import dev.mandel.layer.scroll.sync.LayerGateway
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

internal class InMemoryScrollStore : ScrollStore {
    private val posts = LinkedHashMap<String, Pair<Post, Long>>()

    private val archive = linkedMapOf<String, Bookmark>()
    private val meta = mutableMapOf<String, String>()
    private val insights = mutableMapOf<String, ImageInsight>()
    override fun postsAfter(post: Post?, limit: Int) = posts.values.map { it.first }
        .sortedWith(compareByDescending<Post> { it.sortAtMs }.thenByDescending { it.postKey })
        .let { if (post == null) it else it.drop(it.indexOf(post) + 1) }.take(limit)
    override fun upsertPosts(posts: List<Post>, nowMs: Long) {
        posts.forEach { this.posts[it.postKey] = it to nowMs }
    }
    override fun updatePostJson(postKey: String, json: String) {
        posts[postKey]?.let { posts[postKey] = requireNotNull(PostCodec.decode(json)) to it.second }
    }
    override fun clearNetworkPosts(network: Network) { posts.entries.removeIf { it.value.first.network == network } }
    override fun bookmark(key: String) = archive[key]
    override fun bookmarkKeys() = archive.values.filter { it.post != null }.mapTo(hashSetOf()) { it.key }
    override fun pending(after: String, limit: Int) = archive.values
        .filter { it.pending && it.key > after }.sortedBy { it.key }.take(limit)
    override fun putBookmark(row: Bookmark) { archive[row.key] = row }
    override fun savedAfter(after: Bookmark?, limit: Int, query: String) = archive.values.filter {
        it.post != null && dev.mandel.layer.scroll.ai.OcrReflow.matchesSavedQuery(it.post, query, insights)
    }.sortedByDescending { it.at }.let { if (after == null) it else it.drop(it.indexOf(after) + 1) }.take(limit)
    override fun inTransaction(block: () -> Unit) = block()
    override fun getMeta(key: String) = meta[key]
    override fun setMeta(key: String, value: String?) { if (value == null) meta.remove(key) else meta[key] = value }
    override fun loadInsight(url: String) = insights[url]
    override fun upsertImageInsight(insight: ImageInsight) { insights[insight.url] = insight }
}

internal class FakeLayerGateway : LayerGateway {
    var available = true
    var failSets = false
    var failPage: String? = null
    var denied = false
    val records = mutableMapOf<String, MutableMap<String, JSONObject>>()
    val ops = CopyOnWriteArrayList<String>()
    override fun isAvailable() = available
    override fun request(collection: String) { ops += "request:$collection" }
    override fun page(collection: String, cursor: String?): LayerClient.ListPage {
        ops += "read:$collection"
        if (denied && collection.startsWith("reed.")) error("access denied")
        if (cursor != null && failPage == collection) error("interrupted")
        val values = records[collection].orEmpty()
        val keys = values.keys.filter { it > cursor.orEmpty() }.sorted()
        val batch = keys.take(37)
        val more = batch.size < keys.size
        val json = JSONObject()
        batch.forEach { json.put(it, values[it]) }
        return LayerClient.ListPage(json, batch.lastOrNull().takeIf { more }, more)
    }
    override fun set(collection: String, id: String, fields: JSONObject) {
        require(collection.startsWith("scroll."))
        ops += "set:$collection"
        if (failSets) error("offline")
        val dest = records.getOrPut(collection) { mutableMapOf() }.getOrPut(id) { JSONObject() }
        fields.keys().forEach { dest.put(it, fields.get(it)) }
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
