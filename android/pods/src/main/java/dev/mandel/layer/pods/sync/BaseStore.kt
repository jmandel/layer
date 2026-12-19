package dev.mandel.layer.pods.sync

import org.json.JSONObject
import java.io.File

/** JSON objects <-> [Fields], reading numbers as Long (matching AntennaPod L). */
object LayerJson {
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
 * Per-collection three-way merge base stored in `files/layer/<coll>.json`.
 * Missing file means this device has not synced that collection yet (first sync).
 */
class BaseStore(private val dir: File) {
    private fun file(coll: String) = File(dir, "$coll.json")

    fun load(coll: String): Map<String, Fields>? {
        val f = file(coll)
        if (!f.exists()) return null
        return runCatching { LayerJson.records(JSONObject(f.readText())) }.getOrNull()
    }

    fun save(coll: String, recs: Map<String, Fields>, old: Map<String, Fields>?) {
        if (recs == old) return
        dir.mkdirs()
        val o = JSONObject()
        for ((id, f) in recs) o.put(id, LayerJson.obj(f))
        val tmp = File(dir, "$coll.json.tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(file(coll))) {
            file(coll).writeText(o.toString())
            tmp.delete()
        }
    }

    /** Updates a single record inside [coll]'s base file without loading or touching any other collection. */
    fun patchSingle(coll: String, id: String, fields: Fields) {
        val prev = load(coll) ?: return
        val existing = prev[id]
        val merged = existing.orEmpty() + fields
        if (merged == existing) return
        val next = prev.toMutableMap().apply { put(id, merged) }
        save(coll, next, prev)
    }
}
