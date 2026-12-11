package dev.mandel.layer.totp

import android.content.Context
import android.net.Uri
import android.os.Bundle
import org.json.JSONObject

class LayerError(msg: String) : Exception(msg)

/** The Layer app's provider API (see LayerProvider in the layer app). */
class LayerClient(ctx: Context) {
    private val cr = ctx.applicationContext.contentResolver
    private val uri = Uri.parse("content://dev.mandel.layer.provider")

    private fun call(method: String, arg: String?, extras: Bundle? = null): Bundle {
        val b = try {
            cr.call(uri, method, arg, extras)
        } catch (e: Exception) {
            throw LayerError("Layer app unavailable: ${e.message}")
        } ?: throw LayerError("Layer app unavailable")
        b.getString("error")?.let { throw LayerError(it) }
        return b
    }

    fun list(coll: String): JSONObject = JSONObject(call("list", coll).getString("json") ?: "{}")

    fun set(coll: String, id: String, json: JSONObject) {
        call("set", "$coll/$id", Bundle().apply { putString("json", json.toString()) })
    }

    fun delete(coll: String, id: String) {
        call("delete", "$coll/$id")
    }

    /** Pull from woodear now; returns false if it couldn't (offline, timeout). */
    fun sync(timeoutMs: Long = 2500): Boolean = runCatching {
        call("sync", null, Bundle().apply { putLong("timeoutMs", timeoutMs) })
    }.isSuccess
}
