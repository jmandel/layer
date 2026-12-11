package dev.mandel.antennapod.layer

import de.danoeh.antennapod.model.feed.Feed
import de.danoeh.antennapod.model.feed.FeedItem
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Record ids: short hashes, so feed URLs and GUIDs of any length or charset fit. */
object Keys {
    /** A subscription: its feed URL. */
    fun feed(url: String): String = hash(url)

    /** An episode within its feed: the GUID, else the media URL; null if it has neither. */
    fun episode(item: FeedItem): String? {
        item.itemIdentifier?.takeIf { it.isNotBlank() }?.let { return hash("g:$it") }
        return item.media?.downloadUrl?.takeIf { it.isNotBlank() }?.let { hash("u:$it") }
    }

    /** Feeds that sync: subscribed (or archived) podcasts with an http(s) URL, not local folders. */
    fun synced(f: Feed): Boolean = !f.isLocalFeed && f.state != Feed.STATE_NOT_SUBSCRIBED &&
        f.downloadUrl?.startsWith("http") == true

    private fun hash(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
}

/** JSON objects ⇄ [Fields], with every number read as a Long. */
object Json {
    fun fields(o: JSONObject): Fields {
        val out = mutableMapOf<String, Any>()
        for (k in o.keys()) {
            when (val v = o.get(k)) {
                is Number -> out[k] = v.toLong()
                is Boolean, is String -> out[k] = v
            }
        }
        return out
    }

    fun records(o: JSONObject): Map<String, Fields> =
        o.keys().asSequence().mapNotNull { id -> o.optJSONObject(id)?.let { id to fields(it) } }.toMap()

    fun obj(f: Fields): JSONObject = JSONObject().apply { for ((k, v) in f) put(k, v) }
}

/**
 * The base of each collection: what this device and the layer agreed at the
 * last sync, one JSON file per collection. No file means the collection
 * hasn't synced on this device yet (its first sync).
 */
class BaseStore(private val dir: File) {
    private fun file(coll: String) = File(dir, "$coll.json")

    fun load(coll: String): Map<String, Fields>? {
        val f = file(coll)
        if (!f.exists()) return null
        return runCatching { Json.records(JSONObject(f.readText())) }.getOrNull()
    }

    fun save(coll: String, recs: Map<String, Fields>, old: Map<String, Fields>?) {
        if (recs == old) return
        dir.mkdirs()
        val o = JSONObject()
        for ((id, f) in recs) o.put(id, Json.obj(f))
        val tmp = File(dir, "$coll.json.tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(file(coll))) error("could not write ${file(coll)}")
    }
}
