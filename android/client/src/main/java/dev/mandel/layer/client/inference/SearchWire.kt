package dev.mandel.layer.client.inference

import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

object SearchWire {
    private const val TASK = "search"
    private const val RESULT = "search_result"
    private const val MAX_RESULT = 64 * 1024
    private val optionFields = listOf("kind", "count", "freshness", "country", "offset", "provider")
    private val fields = optionFields.toSet() + "query"

    fun isSearchRequest(bundle: Bundle) = bundle.getString("task") == TASK

    fun encodeRequest(request: SearchRequest) = Bundle().apply {
        putString("task", TASK)
        putString(InferenceWire.KEY_JSON, requestJson(request))
    }

    fun requestJson(r: SearchRequest): String = JSONObject().put("task", TASK)
        .put("query", r.query).put("kind", r.kind.wire).put("count", r.count)
        .put("freshness", r.freshness).put("country", r.country?.uppercase())
        .put("offset", r.offset).put("provider", r.provider).toString()

    fun decodeRequest(bundle: Bundle) = decodeRequestJson(requireNotNull(bundle.getString(InferenceWire.KEY_JSON)))

    fun decodeRequestJson(json: String): SearchRequest {
        require(json.toByteArray().size <= 8192)
        val obj = JSONObject(json)
        require(obj.remove("task") == TASK)
        return fromArgs(obj)
    }

    /** Shared by the JS bridge and the service. JSONObject getters otherwise coerce strings and fractions. */
    fun fromArgs(obj: JSONObject): SearchRequest {
        val unknown = obj.keys().asSequence().filter { it !in fields }.sorted().toList()
        require(unknown.isEmpty()) {
            "Unknown web.search option: ${unknown.joinToString(", ")}. Valid options: ${optionFields.joinToString(", ")}."
        }
        fun string(key: String): String? = if (!obj.has(key)) null else obj.opt(key) as? String
            ?: throw IllegalArgumentException("$key must be a string.")
        fun integer(key: String, default: Int): Int {
            if (!obj.has(key)) return default
            val n = obj.opt(key)
            require(n is Number && n.toDouble() == n.toInt().toDouble()) { "$key must be an integer." }
            return n.toInt()
        }
        return SearchRequest(
            requireNotNull(string("query")) { "A search query is required." }.trim(),
            SearchKind.parse(string("kind") ?: "web"), integer("count", 5), string("freshness"),
            string("country"), integer("offset", 0), string("provider"),
        )
    }

    fun encodeResult(result: SearchResult): Bundle = when (result) {
        is SearchResult.Failed -> InferenceWire.encodeEvent(InferenceEvent.Failed(result.error))
        is SearchResult.Success -> Bundle().apply {
            putString(InferenceWire.KEY_TYPE, RESULT)
            putString(InferenceWire.KEY_JSON, resultJson(result))
        }
    }

    fun resultJson(result: SearchResult.Success): String {
        val rows = JSONArray()
        val root = JSONObject().put("provider", result.provider).put("kind", result.kind.wire)
            .put("results", rows).put("truncated", result.truncated)
        var remaining = MAX_RESULT - root.toString().toByteArray().size
        for (item in result.results) {
            val row = JSONObject().put("title", item.title).put("url", item.url)
                .put("snippet", item.snippet).put("age", item.age).put("source", item.source)
                .put("imageUrl", item.imageUrl).put("thumbnailUrl", item.thumbnailUrl).put("duration", item.duration)
            if (result.kind == SearchKind.CONTEXT) row.put("chunks", JSONArray(item.chunks))
            remaining -= row.toString().toByteArray().size + if (rows.length() == 0) 0 else 1
            if (remaining < 0 || rows.length() >= 20) {
                root.put("truncated", true)
                break
            }
            rows.put(row)
        }
        return root.toString()
    }

    fun decodeResult(bundle: Bundle): SearchResult? =
        decodePayload(bundle.getString(InferenceWire.KEY_TYPE), bundle.getString(InferenceWire.KEY_JSON))

    fun decodePayload(type: String?, json: String?): SearchResult? {
        if (type != RESULT) return when (val event = InferenceWire.decodeEventPayload(type, json)) {
            is InferenceEvent.Failed -> SearchResult.Failed(event.error)
            InferenceEvent.Cancelled -> SearchResult.Failed(InferenceError(InferenceErrorCode.INTERRUPTED, "Search cancelled."))
            else -> null
        }
        require(json != null && json.toByteArray().size <= MAX_RESULT)
        val root = JSONObject(json)
        val rows = root.getJSONArray("results")
        return SearchResult.Success(root.getString("provider"), SearchKind.parse(root.getString("kind")),
            List(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                val chunks = row.optJSONArray("chunks") ?: JSONArray()
                SearchItem(row.getString("title"), row.getString("url"), row.opt("snippet") as? String,
                    List(chunks.length()) { chunks.getString(it) }, row.opt("age") as? String,
                    row.opt("source") as? String, row.opt("imageUrl") as? String,
                    row.opt("thumbnailUrl") as? String, row.opt("duration") as? String)
            }, root.getBoolean("truncated"))
    }
}
