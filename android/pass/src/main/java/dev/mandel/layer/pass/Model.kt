package dev.mandel.layer.pass

import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Records, as in core/pass (docs/proposals/password-manager.md):
 *
 *   pass.entry/<random id>   {path, url, body (sealed), prev (sealed), changed, test}
 *   pass.wrap/<member id>    {kind, vault, blob, member, name, by, created, test}
 *   pass.member/<member id>  {name, kind, recipient, created, test}: a device's pass identity, public half
 */
object Colls {
    const val ENTRY = "pass.entry"
    const val WRAP = "pass.wrap"
    const val MEMBER = "pass.member"
}

data class Entry(
    val id: String, val path: String, val url: String = "", val body: String = "",
    val prev: String = "", val changed: Long = 0, val test: Boolean = true,
) {
    val name get() = path.substringAfterLast('/')
    val folder get() = path.substringBeforeLast('/', "")

    fun toJson(): JSONObject = JSONObject().put("path", path).put("url", url).put("body", body)
        .put("prev", prev).put("changed", changed).put("test", test)

    companion object {
        fun from(id: String, o: JSONObject) = Entry(
            id, o.optString("path"), o.optString("url"), o.optString("body"),
            o.optString("prev"), o.optLong("changed"), o.optBoolean("test"),
        )
    }
}

data class Wrap(
    val id: String, val kind: String, val vault: String, val blob: String, val member: String,
    val name: String, val by: String = "", val created: Long = 0, val test: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().put("kind", kind).put("vault", vault).put("blob", blob)
        .put("member", member).put("name", name).put("by", by).put("created", created).put("test", test)

    companion object {
        fun from(id: String, o: JSONObject) = Wrap(
            id, o.optString("kind"), o.optString("vault"), o.optString("blob"), o.optString("member"),
            o.optString("name"), o.optString("by"), o.optLong("created"), o.optBoolean("test"),
        )
    }
}

/**
 * A device's pass identity, public half. [removed]: its access was revoked
 * or its request denied. The record stays (rather than being deleted) so the
 * device can tell that apart from a wipe; it asks again only when the person
 * taps "Ask for access", which writes removed = false.
 */
data class Member(
    val id: String, val name: String, val kind: String, val recipient: String,
    val created: Long = 0, val test: Boolean = true, val removed: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("kind", kind).put("recipient", recipient)
        .put("created", created).put("test", test).put("removed", removed)

    companion object {
        fun from(id: String, o: JSONObject) = Member(
            id, o.optString("name"), o.optString("kind"), o.optString("recipient"), o.optLong("created"), o.optBoolean("test"),
            o.optBoolean("removed"),
        )
    }
}

/** The vault as this phone sees it: who has access and what this phone can do. */
data class Access(val vault: String, val wraps: List<Wrap>, val members: List<Member>, val me: String) {
    /** No vault anywhere yet: this phone may create one. */
    val noVault get() = vault.isEmpty()
    val mine get() = wraps.firstOrNull { it.vault == vault && it.member == me }
    /** This phone's member record in any state; null after a wipe or before setup. */
    val myRecord get() = members.firstOrNull { it.id == me }
    /** This phone is asking (not removed or denied). */
    val myRequest get() = myRecord?.takeIf { !it.removed }
    /** This phone was removed from the vault, or its request was denied. */
    val removed get() = myRecord?.removed == true
    /** Devices asking to open the vault: a member record, not removed, no wrap yet. */
    val pending get() = members.filter { m -> m.id != me && !m.removed && wraps.none { it.vault == vault && it.member == m.id } }

    companion object {
        /** The vault in use: most wraps, oldest on a tie (two phones that each made one while apart). */
        fun currentVault(wraps: List<Wrap>): String = wraps.groupBy { it.vault }
            .entries.sortedWith(compareByDescending<Map.Entry<String, List<Wrap>>> { it.value.size }
                .thenBy { e -> e.value.minOf { it.created } }.thenBy { it.key })
            .firstOrNull()?.key.orEmpty()
    }
}

/** Keys whose first line is shown as the username (as APS reads them). */
private val USER = arrayOf("login", "username", "user", "email")

/** A decrypted entry in pass format: password on the first line, then free lines. */
@JvmInline
value class Body(val text: String) {
    val lines get() = text.split('\n').map { it.trimEnd('\r') }
    val password get() = lines.firstOrNull().orEmpty()
    /**
     * Everything after the password except the lines shown as their own
     * fields: the line the username came from, the url line, otpauth lines.
     */
    val extra: String get() {
        val shown = setOf(fieldLine(*USER), fieldLine("url"))
        return lines.withIndex().drop(1)
            .filter { (i, l) -> i !in shown && !l.trim().startsWith("otpauth://") }
            .joinToString("\n") { it.value }.trim()
    }

    /** Index of the first "key: value" line (after the password) with one of [keys], or -1. */
    private fun fieldLine(vararg keys: String): Int {
        for ((n, l) in lines.withIndex()) {
            if (n == 0) continue
            val i = l.indexOf(':')
            if (i <= 0) continue
            val k = l.substring(0, i).trim()
            if (keys.any { it.equals(k, ignoreCase = true) }) return n
        }
        return -1
    }

    fun field(vararg keys: String): String =
        fieldLine(*keys).takeIf { it > 0 }?.let { lines[it].substringAfter(':').trim() }.orEmpty()

    val username get() = field(*USER)
    val url get() = field("url")
    val otpauth get() = lines.map { it.trim() }.firstOrNull { it.startsWith("otpauth://") }
}

object Search {
    /** Every word of the query occurs in path or url (case-insensitive). */
    fun matches(e: Entry, query: String): Boolean {
        val hay = (e.path + " " + e.url).lowercase(Locale.ROOT)
        return query.lowercase(Locale.ROOT).split(' ').filter { it.isNotBlank() }.all { it in hay }
    }

    fun filter(entries: List<Entry>, query: String) =
        if (query.isBlank()) entries else entries.filter { matches(it, query) }
}

object Generator {
    const val LOWER = "abcdefghijklmnopqrstuvwxyz"
    const val UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    const val DIGITS = "0123456789"
    const val SYMBOLS = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"
    private val rng = SecureRandom()

    data class Options(val length: Int = 24, val lower: Boolean = true, val upper: Boolean = true, val digits: Boolean = true, val symbols: Boolean = true) {
        val classes get() = listOfNotNull(LOWER.takeIf { lower }, UPPER.takeIf { upper }, DIGITS.takeIf { digits }, SYMBOLS.takeIf { symbols })
    }

    /** A password of [Options.length] with at least one character of each chosen class. */
    fun generate(o: Options): String {
        val classes = o.classes
        require(classes.isNotEmpty()) { "choose at least one kind of character" }
        require(o.length >= classes.size) { "too short for the chosen kinds" }
        val all = classes.joinToString("")
        while (true) {
            val p = String(CharArray(o.length) { all[rng.nextInt(all.length)] })
            if (classes.all { c -> p.any { it in c } }) return p
        }
    }
}

/** TOTP from an otpauth://totp URL (RFC 6238). */
object Totp {
    data class Params(val secret: ByteArray, val digits: Int, val period: Int, val algo: String)

    fun parse(url: String): Params? {
        val u = runCatching { android.net.Uri.parse(url) }.getOrNull()
        return parse(url, u?.getQueryParameter("secret"), u?.getQueryParameter("digits"), u?.getQueryParameter("period"), u?.getQueryParameter("algorithm"), u?.host)
    }

    /** JVM-testable core of [parse]. */
    fun parse(url: String, secret: String?, digits: String?, period: String?, algo: String?, host: String?): Params? {
        if (!url.startsWith("otpauth://") || host != "totp" || secret.isNullOrBlank()) return null
        val key = runCatching { base32(secret) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        val d = digits?.toIntOrNull()?.takeIf { it in 6..10 } ?: 6
        val p = period?.toIntOrNull()?.takeIf { it > 0 } ?: 30
        val a = (algo ?: "SHA1").uppercase(Locale.ROOT).takeIf { it in setOf("SHA1", "SHA256", "SHA512") } ?: return null
        return Params(key, d, p, a)
    }

    fun code(p: Params, nowMs: Long): String {
        val mac = Mac.getInstance("Hmac" + p.algo)
        mac.init(SecretKeySpec(p.secret, "RAW"))
        val h = mac.doFinal(ByteBuffer.allocate(8).putLong(nowMs / 1000 / p.period).array())
        val o = h[h.size - 1].toInt() and 0xf
        val bin = ((h[o].toInt() and 0x7f) shl 24) or ((h[o + 1].toInt() and 0xff) shl 16) or
            ((h[o + 2].toInt() and 0xff) shl 8) or (h[o + 3].toInt() and 0xff)
        var mod = 1L
        repeat(p.digits) { mod *= 10 }
        return (bin % mod).toString().padStart(p.digits, '0')
    }

    fun remaining(p: Params, nowMs: Long) = p.period - ((nowMs / 1000) % p.period).toInt()

    private fun base32(s: String): ByteArray {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        val clean = s.uppercase(Locale.ROOT).filter { it != '=' && !it.isWhitespace() }
        val out = ByteArray(clean.length * 5 / 8)
        var buf = 0; var bits = 0; var i = 0
        for (c in clean) {
            val v = alphabet.indexOf(c)
            require(v >= 0)
            buf = (buf shl 5) or v; bits += 5
            if (bits >= 8) { bits -= 8; out[i++] = (buf shr bits).toByte() }
        }
        return out
    }
}

/** Autofill matching: does an entry belong to this app package or web domain? */
object Match {
    fun host(url: String): String = url.trim().lowercase(Locale.ROOT)
        .removePrefix("https://").removePrefix("http://").substringBefore('/').substringBefore(':').removePrefix("www.")

    /** [origin] is a package name ("com.example.app") or a web domain ("login.example.com"). */
    fun matches(e: Entry, origin: String, isWeb: Boolean): Boolean {
        val o = origin.lowercase(Locale.ROOT).removePrefix("www.")
        val h = host(e.url)
        if (h.isNotEmpty() && (h == o || (isWeb && (o.endsWith(".$h") || h.endsWith(".$o"))))) return true
        // Fall back to the path's last part naming the site ("example/bank.example.com").
        val leaf = e.name.lowercase(Locale.ROOT)
        return isWeb && leaf.contains('.') && (o == leaf || o.endsWith(".$leaf"))
    }
}
