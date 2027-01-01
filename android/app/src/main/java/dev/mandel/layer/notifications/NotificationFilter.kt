package dev.mandel.layer.notifications

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal const val CLIENT = "dev.mandel.layer.helm"
internal const val MAX = 65536

internal fun sha(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

private val denied =
    setOf(
        CLIENT,
        "dev.mandel.layer",
        "dev.mandel.layer.pass",
        "dev.mandel.layer.totp",
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator",
    )

internal fun sourceAllowed(pkg: String) = pkg !in denied && pkg.length <= 255 && pkg.matches(Regex("""[A-Za-z]\w*(\.[A-Za-z]\w*)+"""))

private val whitespace = Regex("""[\s\p{Z}]+""")

private fun normalized(s: String) = Normalizer.normalize(s, Normalizer.Form.NFC).replace(whitespace, " ").trim()

private fun String.cap(max: Int): String {
    val bytes = toByteArray()
    if (bytes.size <= max) return this
    var end = max
    while ((bytes[end].toInt() and 192) == 128) end--
    return String(bytes, 0, end, Charsets.UTF_8)
}

internal data class Post(
    val pkg: String,
    val key: String,
    val channel: String?,
    val category: String?,
    val title: String,
    val text: String,
    val posted: Long,
    val ongoing: Boolean,
    val summary: Boolean,
    val messages: List<JSONObject> = emptyList(),
    val lines: List<String> = emptyList(),
    val actions: List<JSONObject> = emptyList(),
) {
    fun safe(extra: String = ""): Post? {
        if (!sourceAllowed(pkg)) return null
        val t = normalized(title).cap(256)
        val body = normalized(text).cap(2048)
        val safeLines = lines.map { normalized(it).cap(256) }.filter { it.isNotEmpty() }.take(16)
        if (t.isEmpty() && body.isEmpty() && messages.isEmpty() && safeLines.isEmpty() && actions.isEmpty()) return null
        return copy(title = t, text = body, lines = safeLines)
    }

    val hash by lazy {
        val lastMsg = messages.lastOrNull()?.optString("text").orEmpty()
        sha(JSONArray(listOf(pkg, channel, category, title, text, lastMsg)).toString())
    }
    val keyHash by lazy { sha(key) }

    fun json(at: Long) =
        JSONObject()
            .put("observedAt", at)
            .put("postedAt", posted)
            .put("notificationKey", keyHash)
            .put("contentHash", hash)
            .put("packageName", pkg)
            .put("channelId", channel ?: JSONObject.NULL)
            .put("category", category ?: JSONObject.NULL)
            .put("title", title)
            .put("text", text)
            .apply {
                if (messages.isNotEmpty()) put("messages", JSONArray(messages))
                if (lines.isNotEmpty()) put("lines", JSONArray(lines))
                if (actions.isNotEmpty()) put("actions", JSONArray(actions))
            }
}

internal class Subscription(val json: JSONObject) {
    private fun field(k: String): String? = if (json.has(k)) term(json.get(k)) else null

    private fun term(value: Any) = (value as String).also { require(it.isNotBlank() && it.length <= 128) }

    private fun number(k: String) =
        json.get(k).let {
            require(it is Int || it is Long)
            (it as Number).toLong()
        }

    val id = requireNotNull(field("id"))
    val pkg = json.get("packageName") as String
    val epoch = number("epoch")
    val expires = if (json.has("expiresAt")) number("expiresAt") else Long.MAX_VALUE
    private val channel = field("channelId")
    private val category = field("category")
    private val title = field("titleContains")?.lowercase(Locale.ROOT)
    private val text = field("textContains")?.lowercase(Locale.ROOT)
    private val ongoing = if (json.has("ignoreOngoing")) json.get("ignoreOngoing") as Boolean else true
    private val summary = if (json.has("ignoreGroupSummary")) json.get("ignoreGroupSummary") as Boolean else true
    private val exclude =
        if (!json.has("exclude")) emptyList()
        else
            json.getJSONArray("exclude").let { a ->
                require(a.length() <= 8)
                List(a.length()) { term(a.get(it)).lowercase(Locale.ROOT) }
            }

    init {
        require(id.matches(Regex("""(?:watch/w-)?[a-fA-F0-9]{8}-[a-fA-F0-9]{4}(?:-[a-fA-F0-9]{4}-[a-fA-F0-9]{4}-[a-fA-F0-9]{12})?/[1-9]\d*""")))
        require(sourceAllowed(pkg) && epoch > 0 && expires > 0)
        val keys =
            setOf(
                "id",
                "packageName",
                "epoch",
                "channelId",
                "category",
                "titleContains",
                "textContains",
                "ignoreOngoing",
                "ignoreGroupSummary",
                "expiresAt",
                "exclude")
        require(json.keys().asSequence().all { it in keys })
    }

    val canonical
        get() = JSONObject().apply { json.keys().asSequence().sorted().forEach { put(it, json.get(it)) } }.toString()

    val canonicalWithoutExpiry
        get() = JSONObject().apply { json.keys().asSequence().filter { it != "expiresAt" }.sorted().forEach { put(it, json.get(it)) } }.toString()

    fun matches(p: Post, at: Long): Boolean {
        if (p.pkg != pkg ||
            at >= expires ||
            ongoing && p.ongoing ||
            summary && p.summary ||
            channel != null && channel != p.channel ||
            category != null && category != p.category)
            return false
        val t = p.title.lowercase(Locale.ROOT)
        val b = p.text.lowercase(Locale.ROOT)
        return (title == null || title in t) && (text == null || text in b) && exclude.none { it in t || it in b }
    }
}

internal class Baseline {
    private val hashes = mutableMapOf<String, String>()

    fun connect(posts: List<Post>) {
        hashes.clear()
        posts.forEach { changed(it) }
    }

    fun changed(post: Post) = hashes.put(post.keyHash, post.hash) != post.hash

    fun removed(key: String) {
        hashes.remove(sha(key))
    }
}
