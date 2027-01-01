package dev.mandel.layer.helm

import dev.mandel.layer.helm.web.summarizeCdpEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

internal class WatchRuntime(
    private val spec: WatchSpec,
    private val authorize: (Tools.Group, String) -> Unit,
    private val file: suspend (String, Boolean, Int?) -> Any,
    private val recent: suspend (JSONObject) -> JSONObject,
    private val fetch: suspend (String) -> JSONObject = WatchProbe::get,
    private val evaluate: suspend (JSONObject, suspend (JSONObject) -> Any) -> JSONObject,
) {
    suspend fun check(event: JSONObject, sample: JSONObject? = null, stored: WatchEvaluation =
        WatchEvaluation(spec.initialState, null, false, false)): WatchEvaluation {
        var privateData = stored.privateData || spec.on is WatchTrigger.Notification || spec.on == WatchTrigger.Screen
        var web = stored.web
        val used = stored.used.toMutableSet()
        require(!web || !privateData)
        require(sample == null || spec.on == WatchTrigger.Screen)
        fun permit(group: Tools.Group, resource: String) {
            authorize(group, resource)
            used += group
        }
        val cdp = event.optJSONObject("cdp")
        if (spec.check == null) {
            val value = (event.optJSONObject("notification") ?: cdp)?.toString() ?: "true"
            require(value.toByteArray().size <= 4096) { "Observation exceeds 4 KiB" }
            return WatchEvaluation(stored.state, value, web, privateData, used)
        }
        var requests = 0
        var reads = 0
        val request = JSONObject().put("code", spec.check)
            .put("event", event).put("state", stored.state).put("sample", sample)
        val result = evaluate(request) { args ->
            // The events can come from a signed-in page, so a check can't send them anywhere or mix in other sources.
            require(spec.on !is WatchTrigger.Cdp) { CDP_CHECK_LIMITS }
            val op = args.text("op")
            if (op == "http") {
                require(!privateData) { "http requires a public web-only watch. Separate private observations." }
                require(++requests <= 4) { "At most four HTTP requests per check" }
                val url = args.text("url")
                val host = publicHost(url)
                permit(Tools.Group.WEB, host)
                web = true
                try {
                    fetch(url)
                } catch (e: java.io.IOException) {
                    throw httpFailure(e)
                }
            } else {
                require(!web) { "Private observations cannot be combined with http in this watch" }
                privateData = true
                require(++reads <= 8) { "At most eight private reads per check" }
                when (op) {
                    "recent" -> {
                        args.only("op", "app", "limit")
                        val app = args.text("app")
                        require(app.length <= 256)
                        permit(Tools.Group.PHONE, "notifications: $app")
                        recent(args)
                    }
                    "stat", "read" -> {
                        val path = watchPath(args.text("path"))
                        val opts = if (args.has("opts")) args.getJSONObject("opts") else JSONObject()
                        opts.only("tailBytes")
                        val tail = if (opts.has("tailBytes")) {
                            val n = opts.get("tailBytes")
                            require(n is Number && n.toInt() in 1..65536 && n.toDouble() == n.toInt().toDouble()) {
                                "tailBytes must be an integer from 1 to 65536"
                            }
                            n.toInt()
                        } else null
                        permit(Tools.Group.LINUX, "linux.$op: $path")
                        file(path, op == "stat", tail)
                    }
                    else -> error("Unknown observation")
                }
            }
        }
        // A bare true says which event it was all the same.
        val value = (result.opt("value") as? String).let {
            if (it != "true" || cdp == null) it
            else summarizeCdpEvent(cdp.getLong("seq"), cdp.getString("method"), cdp.getJSONObject("params")).toString()
        }
        return WatchEvaluation(result.getString("state"), value, web, privateData, used)
    }

    companion object {
        fun publicHost(url: String): String {
            require(url.length <= 4096 && url.startsWith("https://", true) &&
                url.none { it <= ' ' || it == '\\' } && '@' !in url.substring(8).substringBefore('/').substringBefore('?')) {
                "Use a public HTTPS URL without credentials"
            }
            val parsed = url.toHttpUrl()
            require(parsed.isHttps && parsed.username.isEmpty() && parsed.password.isEmpty())
            return parsed.host
        }
    }
}

internal fun watchPath(path: String): String {
    require(path.length in 1..512 && path.none { it < ' ' || it == '\\' } &&
        path.split('/').none { it.isBlank() || it == "." || it == ".." }) { "Use a file path relative to this chat" }
    return path
}

// Walk from /work using directory descriptors. Never follow a link, even if a parent
// is renamed concurrently. The fixed reader accepts only data arguments and emits JSON.
internal const val WATCH_READER = """
import os, sys, json, stat
folder, path, mode, tail = sys.argv[1:]
directory = os.O_DIRECTORY | os.O_NOFOLLOW
try:
    fd = os.open('/work', directory)
    parts = path.split('/')
    for part in [folder] + parts[:-1]:
        fd = os.open(part, directory, dir_fd=fd)
    f = os.open(parts[-1], os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=fd)
    s = os.fstat(f)
    if mode == 'stat':
        print(json.dumps(dict(exists=True, size=s.st_size, mtimeMs=s.st_mtime_ns//1000000, isDir=stat.S_ISDIR(s.st_mode))))
    else:
        if not stat.S_ISREG(s.st_mode): raise ValueError()
        if tail: os.lseek(f, max(0, s.st_size-int(tail)), 0)
        data = os.fdopen(f, 'rb').read(int(tail) if tail else 65537)
        if len(data)>65536: raise ValueError()
        print(json.dumps(dict(text=data.decode('utf8','replace'))))
except FileNotFoundError:
    if mode != 'stat': raise
    print(json.dumps(dict(exists=False, size=0, mtimeMs=0, isDir=False)))
"""

internal suspend fun Linux.observe(chat: String, path: String, stat: Boolean, tail: Int?): Any = withContext(Dispatchers.IO) {
    check(ready) { "Linux isn't ready" }
    require('/' !in watchPath(chat))
    val args = listOf(WATCH_READER, chat, watchPath(path), if (stat) "stat" else "read", tail?.toString().orEmpty())
    val script = "/usr/bin/python3 -I -S -c " + args.joinToString(" ", transform = ::quoted)
    val output = android.os.ParcelFileDescriptor.AutoCloseInputStream(observationPipe(chat, script)).use {
        it.readNBytes(400000).decodeToString()
    }
    check(output.substringAfterLast('\u001e', "").trim() == "0") { "Cannot observe $path. Check access, links and the 64 KiB read limit." }
    val value = JSONObject(output.substringBeforeLast('\u001e'))
    if (stat) value else value.getString("text")
}
