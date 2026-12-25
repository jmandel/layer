package dev.mandel.layer.helm

import dev.mandel.layer.helm.server.Publish
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Stream to private storage first. Only a complete, checked response gets a descriptor on the server. */
internal class Download(private val cache: File, private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }) {
    suspend fun save(a: JSONObject, publish: (String, File, Boolean) -> Unit): String = withContext(Dispatchers.IO) {
        val path = Publish.path(a.get("saveTo") as String)
        val overwrite = if (a.has("overwrite")) a.get("overwrite") as Boolean else false
        require(a.optString("method", "GET").equals("GET", true) && !a.has("body")) { "Downloads need GET without a body" }
        val max = if (a.has("maxBytes")) (a.get("maxBytes") as? Number)?.toString()?.toLongOrNull() ?: 0 else 25L * 1024 * 1024
        require(max in 1..Publish.MAX) { "Use 1 to 67108864 bytes" }
        var url = URL(a.getString("url"))
        val expected = a.optString("expectedType").lowercase()
        val headers = a.optJSONObject("headers")
        var original = true
        val budget = currentCoroutineContext()[ProgramBudget]
        for (hop in 0..5) {
            ensureActive()
            require(url.protocol == "https" && url.host.isNotBlank() && url.userInfo == null) { "Downloads require HTTPS" }
            val c = open(url)
            val ends = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { withContext(NonCancellable + Dispatchers.IO) { c.disconnect() } }
            }
            try {
                c.instanceFollowRedirects = false
                c.useCaches = false
                c.connectTimeout = budget?.limit(15_000) ?: 15_000
                c.readTimeout = budget?.limit(30_000) ?: 30_000
                if (original && headers != null) for (k in headers.keys()) {
                    require(k.lowercase() !in setOf("host", "range", "content-length", "transfer-encoding"))
                    c.setRequestProperty(k, headers.getString(k))
                }
                c.setRequestProperty("Accept-Encoding", "identity")
                val status = c.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val next = URL(url, c.getHeaderField("Location") ?: error("Missing redirect URL"))
                    original = original && url.host.equals(next.host, true) && url.portOrDefault == next.portOrDefault
                    url = next
                    continue
                }
                require(status in 200..299 && status !in listOf(204, 205, 206) && c.getHeaderField("Content-Range") == null) { "HTTP $status, need a complete file" }
                val length = c.getHeaderField("Content-Length")?.let { it.toLongOrNull() ?: error("Bad response length") }
                require(length == null || length in 1..max) { "Empty or oversized response" }
                require(c.contentEncoding == null || c.contentEncoding.equals("identity", true)) { "Expected an unencoded file" }
                val type = c.contentType.orEmpty().substringBefore(';').trim().lowercase().ifEmpty { "application/octet-stream" }
                val file = File.createTempFile("download", ".part", cache)
                try {
                    var bytes = 0L
                    c.inputStream.use { input ->
                        file.outputStream().use { out ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                bytes += n
                                require(bytes <= max) { "Download exceeds maxBytes" }
                                out.write(buffer, 0, n)
                            }
                        }
                    }
                    require(bytes > 0 && (length == null || length == bytes)) { "Incomplete response" }
                    checkType(type, expected, path, file.inputStream().use { it.readNBytes(512) })
                    ensureActive()
                    publish(path, file, overwrite)
                    return@withContext JSONObject().put("status", status).put("contentType", type).put("bytes", bytes).put("path", path).toString()
                } finally { file.delete() }
            } finally { ends.cancel() }
        }
        error("Too many redirects")
    }

    private val URL.portOrDefault get() = if (port < 0) defaultPort else port

    private fun checkType(type: String, expected: String, path: String, prefix: ByteArray) {
        val head = String(prefix, Charsets.ISO_8859_1)
        val actual = when {
            head.startsWith("\u0089PNG\r\n\u001a\n") -> "image/png"
            head.startsWith("\u00ff\u00d8\u00ff") -> "image/jpeg"
            head.startsWith("GIF87a") || head.startsWith("GIF89a") -> "image/gif"
            head.startsWith("RIFF") && head.startsWith("WEBP", 8) -> "image/webp"
            head.startsWith("%PDF-") -> "application/pdf"
            else -> null
        }
        val known = mapOf("pdf" to "application/pdf", "png" to "image/png", "gif" to "image/gif",
            "webp" to "image/webp", "jpg" to "image/jpeg", "jpeg" to "image/jpeg")
        val extension = known[path.substringAfterLast('.').lowercase()]
        val mime = if (type == "application/octet-stream") actual ?: type else type
        require(expected.isEmpty() || mime == expected || expected.endsWith("/*") && mime.startsWith(expected.dropLast(1))) { "Unexpected response type: $type" }
        require((extension == null || extension == mime) && (mime !in known.values || actual == mime)) { "File signature doesn't match the type" }
        require(type !in listOf("text/html", "application/xhtml+xml") && !Regex("(?i)<(?:!doctype html|html|head|body|form)\\b").containsMatchIn(head)) { "Got an HTML page instead of a file" }
    }
}
