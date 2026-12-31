package dev.mandel.layer.client.appapi

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import org.json.JSONArray
import org.json.JSONObject

const val ACTION_APP_API = "dev.mandel.layer.APP_API"
const val META_API_VERSION = "dev.mandel.layer.api.version"
const val META_API_ID = "dev.mandel.layer.api.id"
const val HELM_PACKAGE = "dev.mandel.layer.helm"
val EXCLUDED_PACKAGES = setOf("dev.mandel.layer.pass", "dev.mandel.layer.totp")
fun excluded(pkg: String) = pkg in EXCLUDED_PACKAGES ||
    pkg.lowercase().split('.').any { it.contains("pass") || it.contains("totp") || it.contains("vault") }

const val MAX_REQUEST_BYTES = 64 * 1024
const val MAX_RESPONSE_BYTES = 128 * 1024
const val DEFAULT_LIST_LIMIT = 25
const val MAX_LIST_LIMIT = 100
enum class AppApiAccess {
    OFF, VIEW, CHANGE;
    val wire get() = name.lowercase()
    companion object {
        fun parse(value: String?) = entries.find { it.wire == value } ?: OFF
    }
}

object LayerAppApiAuth {
    internal fun call(context: Context, method: String, extras: Bundle = Bundle()): Bundle {
        val pm = context.packageManager
        check(pm.resolveContentProvider("dev.mandel.layer.provider", 0)?.packageName == "dev.mandel.layer" &&
            pm.checkSignatures(context.packageName, "dev.mandel.layer") == PackageManager.SIGNATURE_MATCH)
        return checkNotNull(context.contentResolver.call(Uri.parse("content://dev.mandel.layer.provider"), method, null, extras))
    }

    fun checkGrant(context: Context, callerPkg: String, targetPkg: String, requiredScope: AppApiAccess, method: String? = null) =
        targetPkg == context.packageName && !excluded(targetPkg) && callerPkg == HELM_PACKAGE &&
            requiredScope != AppApiAccess.OFF && call(context, "app_api_check_grant", Bundle().apply {
                putString("callerPackage", callerPkg)
                putString("targetPackage", targetPkg)
                putString("scope", requiredScope.wire)
                putString("method", method)
            }).getBoolean("allowed")
}

fun inputSchema(vararg fields: Pair<String, String>, required: List<String> = emptyList()) =
    JSONObject().put("type", "object").put("properties", JSONObject().apply {
        fields.forEach { (name, type) -> put(name, JSONObject().put("type", type)) }
    }).put("required", JSONArray(required))

data class AppApiResult(val data: JSONObject, val output: ParcelFileDescriptor? = null)
class AppApiError(val code: String, message: String) : Exception(message)

class AppApiRegistry {
    class Method internal constructor(
        val mutating: Boolean, val returnsOutputFd: Boolean, val acceptsInputFd: Boolean,
        val descriptor: JSONObject,
        val handler: suspend (JSONObject, ParcelFileDescriptor?) -> AppApiResult
    )
    private val entries = linkedMapOf<String, Method>()
    fun method(name: String, description: String, mutating: Boolean = false, network: Boolean = false,
               sensitivity: String = "metadata", inputSchema: JSONObject = inputSchema(),
               acceptsInputFd: Boolean = false, returnsOutputFd: Boolean = false,
               handler: suspend (JSONObject, ParcelFileDescriptor?) -> AppApiResult) {
        require(name.matches(Regex("[A-Za-z][A-Za-z0-9_.]{0,79}")) && name !in entries)
        require(sensitivity in setOf("metadata", "private"))
        entries[name] = Method(mutating, returnsOutputFd, acceptsInputFd,
            JSONObject().put("name", name).put("description", description).put("mutating", mutating)
                .put("network", network).put("sensitivity", sensitivity).put("inputSchema", inputSchema)
                .put("acceptsInputFd", acceptsInputFd).put("returnsOutputFd", returnsOutputFd), handler)
    }
    operator fun get(name: String) = entries[name] ?: throw AppApiError("UNKNOWN_METHOD", "Unknown method")
    fun describe() = JSONObject().put("version", 1).put("methods", JSONArray(entries.values.map { it.descriptor }))
}
