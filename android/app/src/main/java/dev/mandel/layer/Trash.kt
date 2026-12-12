package dev.mandel.layer

import org.json.JSONArray
import org.json.JSONObject

/**
 * Deleted records across every app, for the Trash screen.
 *
 * Apps describe their collections in `_meta.coll/<coll>` (written through the
 * provider by the app itself) so Trash can show readable names:
 *   {"app": "Codes", "title": ["issuer", "label"], "subtitle": ["label"]}
 * title/subtitle list field names; the first non-empty one is shown.
 * Undescribed collections show the record ID.
 */
object Trash {
    const val META = "_meta.coll"
    const val KEEP_MS = 30L * 24 * 3600 * 1000

    data class Item(
        val coll: String, val id: String, val app: String,
        val title: String, val subtitle: String, val deletedAt: Long, val fields: JSONObject,
    )

    private fun pick(fields: JSONObject, names: JSONArray?, skip: String = ""): String {
        if (names == null) return ""
        for (i in 0 until names.length()) {
            val v = fields.optString(names.getString(i)).trim()
            if (v.isNotEmpty() && v != skip) return v
        }
        return ""
    }

    /**
     * Deleted records, newest first; only [colls] if given. [viewer] is the app
     * that opened Trash: it sees only what the access policy lets it read
     * (null = the layer app itself, which sees everything).
     */
    fun items(colls: Set<String>? = null, viewer: String? = null): List<Item> {
        val n = Layer.node()
        val all = JSONArray(n.collections())
        val out = mutableListOf<Item>()
        for (i in 0 until all.length()) {
            val coll = all.getString(i)
            if (coll.startsWith("_") || coll.startsWith("test.") || (colls != null && coll !in colls)) continue
            if (viewer != null && !Layer.access.canSeeCollection(viewer, coll)) continue
            val meta = n.get(META, coll).takeIf { it.isNotEmpty() }?.let(::JSONObject)
            val raw = n.deleted(coll)
            val del = JSONArray(raw)
            // What the viewer may see of each record (names come only from those fields);
            // a restore still writes the whole record back.
            val shown = if (viewer == null) null else JSONArray(Layer.access.filterDeleted(viewer, coll, raw)).let { a ->
                (0 until a.length()).associate { a.getJSONObject(it).getString("id") to a.getJSONObject(it).getJSONObject("fields") }
            }
            for (j in 0 until del.length()) {
                val d = del.getJSONObject(j)
                val f = d.getJSONObject("fields")
                val visible = if (shown == null) f else shown[d.getString("id")] ?: continue
                val title = pick(visible, meta?.optJSONArray("title")).ifEmpty { d.getString("id") }
                out += Item(
                    coll, d.getString("id"), meta?.optString("app")?.ifEmpty { null } ?: coll,
                    title, pick(visible, meta?.optJSONArray("subtitle"), skip = title),
                    d.getJSONObject("at").getLong("w"), f,
                )
            }
        }
        return out.sortedByDescending { it.deletedAt }
    }

    fun restore(item: Item) = write { it.set(item.coll, item.id, item.fields.toString()) }
    fun erase(item: Item) = write { it.purge(item.coll, item.id) }
    fun eraseAll(items: List<Item>) = write { n -> items.forEach { n.purge(it.coll, it.id) } }

    /** Erase anything deleted more than 30 days ago (run after syncs, at most daily). */
    fun eraseExpired(now: Long) {
        val old = runCatching { items() }.getOrDefault(emptyList()).filter { now - it.deletedAt > KEEP_MS }
        if (old.isNotEmpty()) eraseAll(old)
    }

    private fun write(f: (dev.mandel.layer.core.mobile.Node) -> Unit) {
        val n = Layer.node()
        f(n)
        n.flush()
        Layer.onChange()
    }
}
