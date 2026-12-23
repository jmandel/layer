package dev.mandel.layer.scroll.sync

import dev.mandel.layer.scroll.db.Bookmark
import dev.mandel.layer.scroll.model.PostCodec
import java.security.MessageDigest
import org.json.JSONObject

/** Layer merges independent fields by timestamp. User decisions always outrank legacy snapshots. */
internal object SavedMerge {
    fun id(key: String): String = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
        .take(12).joinToString("") { "%02x".format(it) }

    fun encode(row: Bookmark): JSONObject {
        val payload = JSONObject().put("v", 1).put("postKey", row.key)
            .put("revision", row.revision).put("savedAtMs", row.at)
        if (row.post == null) {
            return JSONObject().put("decision", payload.put("removed", true)).put("legacy", JSONObject.NULL)
        }
        payload.put("network", row.post.network.wire)
            .put("json", row.legacyJson ?: PostCodec.encode(row.post))
        return JSONObject().put(if (row.legacyJson == null) "decision" else "legacy", payload)
    }

    fun decode(id: String, record: JSONObject, fromReed: Boolean): Bookmark {
        val imported = fromReed || !record.has("decision")
        val obj = when {
            fromReed -> record
            imported -> record.getJSONObject("legacy")
            else -> record.getJSONObject("decision")
        }
        if (!fromReed) require(obj.getInt("v") == 1)
        val key = obj.getString("postKey")
        require(key.isNotBlank() && id == id(key))
        val at = obj.getLong("savedAtMs")
        require(at > 0)
        val removed = !imported && obj.optBoolean("removed")
        val raw = if (removed) null else obj.getString("json")
        val post = raw?.let { requireNotNull(PostCodec.decode(it)) }
        if (post != null) {
            require(key == post.postKey && key == "${post.network.wire}:${post.nativeId}")
            require(obj.getString("network") == post.network.wire)
            require(JSONObject(raw).getString("network") == post.network.wire)
        }
        return Bookmark(key, post, at, 0, false, raw.takeIf { imported })
    }

    fun position(obj: JSONObject): Long = obj.keys().asSequence()
        .filter { it == "caughtUpMs" || it.startsWith("device_") }
        .map { obj.getLong(it).also { ms -> require(ms >= 0) } }.maxOrNull() ?: 0
}
