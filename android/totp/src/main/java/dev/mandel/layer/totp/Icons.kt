package dev.mandel.layer.totp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import org.json.JSONObject

/**
 * Offline issuer logos from assets/icons (built by totp/tools/build-icons.sh
 * from aegis-icons). Nothing is fetched at runtime.
 *
 * assets/icons/index.json maps a normalised alias (lowercase, a-z0-9 only)
 * to an icon file name in the same directory.
 */
object Icons {
    private const val DIR = "icons"

    @Volatile private var index: Map<String, String>? = null
    private val cache by lazy { LruCache<String, Bitmap>(128) }
    private val broken = HashSet<String>()

    fun iconFor(context: Context, issuer: String, label: String): Bitmap? {
        val file = matchIcon(index(context), issuer, label) ?: return null
        cache.get(file)?.let { return it }
        synchronized(this) {
            if (file in broken) return null
            val bmp = try {
                context.applicationContext.assets.open("$DIR/$file").use { BitmapFactory.decodeStream(it) }
            } catch (_: Exception) {
                null
            }
            if (bmp == null) broken += file else cache.put(file, bmp)
            return bmp
        }
    }

    private val decoded = LruCache<String, Bitmap>(64)

    /** A base64 image from the layer's `totp.logo` collection. */
    fun decode(b64: String): Bitmap? {
        val key = b64.length.toString() + ":" + b64.hashCode()
        decoded.get(key)?.let { return it }
        return runCatching {
            val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()?.also { decoded.put(key, it) }
    }

    private fun index(context: Context): Map<String, String> {
        index?.let { return it }
        synchronized(this) {
            index?.let { return it }
            val loaded = try {
                val text = context.applicationContext.assets.open("$DIR/index.json")
                    .bufferedReader().use { it.readText() }
                val json = JSONObject(text)
                val m = HashMap<String, String>(json.length() * 2)
                for (k in json.keys()) m[k] = json.getString(k)
                m
            } catch (_: Exception) {
                emptyMap<String, String>()
            }
            index = loaded
            return loaded
        }
    }
}

/** Lowercase and keep only a-z0-9, matching the index keys written by build_icons.py. */
fun normalizeIssuer(s: String): String =
    buildString { for (c in s.lowercase()) if (c in 'a'..'z' || c in '0'..'9') append(c) }

private val DOMAIN = Regex("^(?:[a-z0-9-]+\\.)+[a-z]{2,}$")
private val WORD_SUFFIX = Regex("[\\s,._-]+(?:inc\\.?|llc|ltd\\.?|corp\\.?|accounts?|login|log in|sign[\\s-]?in)$")
private val TLD_SUFFIX = Regex("\\.(?:com|net|org|io|co|app|dev|me)$")
private val WORD_PREFIX = Regex("^(?:www|accounts?|login)[\\s.]+")

/**
 * Email domains that say nothing about which service an account belongs to:
 * "me@gmail.com" on an unknown issuer must not get a Google logo.
 */
private val MAILBOX_PROVIDERS = setOf(
    "gmail", "googlemail", "outlook", "hotmail", "live", "msn", "icloud", "me", "mac",
    "yahoo", "ymail", "aol", "proton", "protonmail", "pm", "fastmail", "gmx", "mail",
    "zoho", "hey", "tutanota", "tuta", "duck", "yandex", "qq", "163",
)

/** Second-level label of a domain: "accounts.google.com" -> "google", "bbc.co.uk" -> "bbc". */
private fun secondLevel(domain: String): String {
    val labels = domain.removePrefix("www.").split('.')
    if (labels.size < 2) return labels[0]
    if (labels.size >= 3 && labels.last().length == 2 &&
        labels[labels.size - 2] in setOf("co", "com", "org", "net", "ac", "gov")
    ) return labels[labels.size - 3]
    return labels[labels.size - 2]
}

/**
 * Pick an icon file for an account. Pure (no Android APIs) so it can be
 * unit-tested on the JVM. Order:
 *  1. exact normalised issuer
 *  2. issuer without www./accounts./login prefixes, Inc/LLC/Ltd/account(s)/login
 *     suffixes and a trailing .com/.net/...; for domain-like issuers also the
 *     second-level label ("accounts.google.com" -> "google")
 *  3. first word of the issuer (3+ characters)
 *  4. domain of the label if the account part is an email address
 *     ("me@company.com" -> "company"), skipping generic mailbox providers
 * If the issuer is blank, the "Issuer:" prefix of the label is used instead.
 */
fun matchIcon(index: Map<String, String>, issuer: String, label: String): String? {
    val account = label.substringAfter(':', label).trim()
    val iss = issuer.trim().ifEmpty { if (':' in label) label.substringBefore(':').trim() else "" }

    fun lookup(key: String): String? = if (key.isEmpty()) null else index[key]

    if (iss.isNotEmpty()) {
        lookup(normalizeIssuer(iss))?.let { return it }

        var s = iss.lowercase()
        while (true) {
            val next = s.replace(WORD_PREFIX, "").replace(WORD_SUFFIX, "").replace(TLD_SUFFIX, "").trim()
            if (next == s || next.isEmpty()) break
            s = next
        }
        lookup(normalizeIssuer(s))?.let { return it }
        val lower = iss.lowercase()
        if (DOMAIN.matches(lower)) lookup(normalizeIssuer(secondLevel(lower)))?.let { return it }

        val first = iss.split(Regex("[^\\p{L}\\p{N}]+")).firstOrNull { it.isNotEmpty() }
        // Short first words ("HP", "ID", "My") are too ambiguous to guess from.
        if (first != null && first.length >= 3) lookup(normalizeIssuer(first))?.let { return it }
    }

    // The account's email domain only says something when the issuer is unknown:
    // A service you sign in to with a work address isn't your employer's account.
    val at = account.lastIndexOf('@')
    if (iss.isEmpty() && at > 0) {
        val domain = account.substring(at + 1).trim().lowercase()
        if (DOMAIN.matches(domain)) {
            val sld = secondLevel(domain)
            if (sld !in MAILBOX_PROVIDERS) {
                lookup(normalizeIssuer(domain))?.let { return it }
                lookup(normalizeIssuer(sld))?.let { return it }
            }
        }
    }
    return null
}
