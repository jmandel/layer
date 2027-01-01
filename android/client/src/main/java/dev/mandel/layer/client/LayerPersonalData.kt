package dev.mandel.layer.client

import android.content.Context
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only access to the owner's ordinary synced Layer collections for verified same-signature
 * personal agents (Helm). Credential/vault collections (pass.*, totp.*, *.wrap, *.member,
 * secrets/keys) are always excluded on the Layer provider side.
 */
class LayerPersonalData(private val context: Context) {
    private val authority = Uri.parse("content://${LayerClient.AUTHORITY}")

    private fun call(method: String, arg: String? = null, extras: Bundle = Bundle.EMPTY): JSONObject {
        val reply = context.contentResolver.call(authority, method, arg, extras)
            ?: return JSONObject().put("ok", false).put("error", "Layer unavailable")
        reply.getString("error")?.let { return JSONObject().put("ok", false).put("error", it) }
        val raw = reply.getString("json") ?: return JSONObject().put("ok", false).put("error", "Empty reply")
        return JSONObject(raw)
    }

    fun collections(): JSONObject = call("personal_collections")

    fun schema(collection: String): JSONObject = call("personal_schema", collection)

    fun list(collection: String, afterId: String? = null, limit: Int = 50): JSONObject =
        call("personal_list", collection, Bundle().apply {
            if (!afterId.isNullOrBlank()) putString("afterId", afterId)
            putInt("limit", limit.coerceIn(1, 200))
        })

    fun get(collection: String, id: String): JSONObject =
        call("personal_get", "$collection/$id")

    fun search(query: String, collection: String? = null, limit: Int = 50): JSONObject =
        call("personal_search", collection, Bundle().apply {
            putString("query", query)
            putInt("limit", limit.coerceIn(1, 200))
        })

    companion object {
        fun collectionNames(reply: JSONObject): List<String> {
            val arr = reply.optJSONArray("collections") ?: JSONArray()
            return List(arr.length()) { arr.getString(it) }
        }
    }
}
