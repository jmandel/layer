package dev.mandel.layer.totp

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * One TOTP account, as stored in the layer collection `totp.account`:
 *
 *   {issuer, label, sealed, algo, digits, period, added, icon}
 *
 * [sealed] is the secret sealed with the Codes vault key (core/codes:
 * "codes1.<vault id>.<AES-256-GCM>", bound to the account id). [secret] is
 * the base32 secret in memory: opened from [sealed] once unlocked, or ""
 * while locked. In the layer, `secret` holds a plaintext secret only for
 * accounts written before the vault existed (or by an older Codes); the
 * [Sealer] seals those and clears the field to "".
 */
data class Account(
    val id: String,
    val issuer: String,
    val label: String,
    val secret: String, // base32, "" when not known (locked)
    val algo: String = "SHA1",
    val digits: Int = 6,
    val period: Int = 30,
    val added: Long = 0,
    val icon: String? = null, // base64 image carried over from Aegis, if any
    val sealed: String = "",
) {
    val title get() = issuer.ifBlank { label }
    val subtitle get() = if (issuer.isBlank()) "" else label
    /** The code can be shown: the secret is known. */
    val readable get() = Otp.valid(secret)

    /** Everything but the secret: what's written besides `sealed`. */
    fun plainJson(): JSONObject = JSONObject()
        .put("issuer", issuer).put("label", label)
        .put("algo", algo).put("digits", digits).put("period", period).put("added", added)
        .apply { icon?.let { put("icon", it) } }

    companion object {
        /** From a layer record; [secret] is the record's plaintext field ("" once sealed). */
        fun fromJson(id: String, o: JSONObject) = Account(
            id = id,
            issuer = o.optString("issuer"),
            label = o.optString("label"),
            secret = o.optString("secret"),
            algo = o.optString("algo", "SHA1").ifBlank { "SHA1" },
            digits = o.optInt("digits", 6),
            period = o.optInt("period", 30),
            added = o.optLong("added", 0),
            icon = o.optString("icon").ifBlank { null },
            sealed = o.optString("sealed"),
        )
    }
}

object Otp {
    private const val B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun base32Decode(s: String): ByteArray {
        val clean = s.uppercase(Locale.ROOT).filter { it != '=' && !it.isWhitespace() && it != '-' }
        val out = ByteArray(clean.length * 5 / 8)
        var buf = 0
        var bits = 0
        var i = 0
        for (c in clean) {
            val v = B32.indexOf(c)
            require(v >= 0) { "invalid base32 character '$c'" }
            buf = (buf shl 5) or v
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out[i++] = (buf shr bits).toByte()
            }
        }
        return out
    }

    fun base32Encode(b: ByteArray): String {
        val sb = StringBuilder()
        var buf = 0
        var bits = 0
        for (x in b) {
            buf = (buf shl 8) or (x.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                sb.append(B32[(buf shr bits) and 31])
            }
        }
        if (bits > 0) sb.append(B32[(buf shl (5 - bits)) and 31])
        return sb.toString()
    }

    fun hotp(secret: ByteArray, counter: Long, digits: Int, algo: String): String {
        val mac = Mac.getInstance("Hmac" + algo.uppercase(Locale.ROOT).replace("-", ""))
        mac.init(SecretKeySpec(secret, "RAW"))
        val h = mac.doFinal(ByteBuffer.allocate(8).putLong(counter).array())
        val o = h[h.size - 1].toInt() and 0xf
        val bin = ((h[o].toInt() and 0x7f) shl 24) or ((h[o + 1].toInt() and 0xff) shl 16) or
            ((h[o + 2].toInt() and 0xff) shl 8) or (h[o + 3].toInt() and 0xff)
        var mod = 1L
        repeat(digits) { mod *= 10 }
        return (bin % mod).toString().padStart(digits, '0')
    }

    fun code(a: Account, nowMs: Long, step: Int = 0): String =
        hotp(base32Decode(a.secret), nowMs / 1000 / a.period + step, a.digits, a.algo)

    /** Seconds left in the current period (1..period). */
    fun remaining(a: Account, nowMs: Long): Int = a.period - ((nowMs / 1000) % a.period).toInt()

    fun valid(secret: String): Boolean = runCatching { base32Decode(secret).size >= 10 }.getOrDefault(false)
}

/**
 * Cleans up the issuer/label pairs other apps leave behind:
 * blank issuer with "GitHub:jmandel" → GitHub / jmandel; the issuer repeated in
 * the label ("GitHub:GitHub:jmandel"); a label naming a more specific issuer
 * ("Slack (Workspace):me" under Slack); "Initech me@example.com" with no issuer.
 */
object Names {
    private val PAREN = Regex("^([^()]+?)\\s*\\(([^()]+)\\)$")
    private val TRAILING_EMAIL = Regex("^(.+?)\\s+(\\S+@\\S+)$")

    fun tidy(issuer0: String, label0: String): Pair<String, String> {
        var issuer = issuer0.trim()
        var label = label0.trim()
        if (issuer.isEmpty() && ':' in label) {
            issuer = label.substringBefore(':').trim()
            label = label.substringAfter(':').trim()
        }
        while (':' in label) {
            val head = label.substringBefore(':').trim()
            when {
                head.equals(issuer, ignoreCase = true) -> label = label.substringAfter(':').trim()
                issuer.isNotEmpty() && head.startsWith(issuer, ignoreCase = true) -> {
                    issuer = head; label = label.substringAfter(':').trim()
                }
                else -> break
            }
        }
        if (issuer.isEmpty()) {
            val m = TRAILING_EMAIL.find(label)
            if (m != null) { issuer = m.groupValues[1]; label = m.groupValues[2] } else { issuer = label; label = "" }
        }
        // "Slack (Workspace)" → Slack, with the workspace leading the label, so
        // several accounts at one service share its name and logo.
        PAREN.find(issuer)?.let { m ->
            issuer = m.groupValues[1].trim()
            label = listOf(m.groupValues[2].trim(), label).filter { it.isNotEmpty() }.joinToString(" · ")
        }
        return issuer to label
    }

    fun tidy(a: Account): Account = tidy(a.issuer, a.label).let { (i, l) -> if (i == a.issuer && l == a.label) a else a.copy(issuer = i, label = l) }
}

/** Ways accounts arrive: otpauth:// links, Google Authenticator exports, Aegis exports. */
object Import {
    fun newId(): String = UUID.randomUUID().toString()

    /** otpauth://totp/Issuer:label?secret=..&issuer=..&algorithm=..&digits=..&period=.. */
    fun otpauth(uri: String, now: Long): Account {
        require(uri.startsWith("otpauth://", ignoreCase = true)) { "not an otpauth:// link" }
        val rest = uri.substringAfter("://")
        val type = rest.substringBefore('/').lowercase(Locale.ROOT)
        require(type == "totp") { "only time-based (TOTP) codes are supported, not $type" }
        val path = dec(rest.substringAfter('/').substringBefore('?'))
        val q = rest.substringAfter('?', "").split('&').filter { it.contains('=') }
            .associate { it.substringBefore('=').lowercase(Locale.ROOT) to dec(it.substringAfter('=')) }
        val secret = q["secret"]?.uppercase(Locale.ROOT)?.replace(" ", "") ?: error("link has no secret")
        require(Otp.valid(secret)) { "secret is not valid base32" }
        val issuer = q["issuer"] ?: path.substringBefore(':', "")
        val label = if (path.contains(':')) path.substringAfter(':').trim() else path.trim()
        return Names.tidy(Account(
            id = newId(), issuer = issuer.trim(), label = label, secret = secret,
            algo = q["algorithm"]?.uppercase(Locale.ROOT) ?: "SHA1",
            digits = q["digits"]?.toIntOrNull() ?: 6,
            period = q["period"]?.toIntOrNull() ?: 30,
            added = now,
        ))
    }

    private fun dec(s: String) = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")

    /** Google Authenticator "Transfer accounts" QR: otpauth-migration://offline?data=<base64 protobuf>. */
    fun migration(uri: String, now: Long): List<Account> {
        val data = dec(uri.substringAfter("data=").substringBefore('&'))
        val bytes = Base64.getDecoder().decode(data.replace('-', '+').replace('_', '/'))
        val out = mutableListOf<Account>()
        Proto(bytes).fields { field, v ->
            if (field == 1 && v is ByteArray) {
                var secret = ByteArray(0); var name = ""; var issuer = ""
                var algo = "SHA1"; var digits = 6; var type = 2L
                Proto(v).fields { f, x ->
                    when (f) {
                        1 -> secret = x as ByteArray
                        2 -> name = String(x as ByteArray)
                        3 -> issuer = String(x as ByteArray)
                        4 -> algo = when (x as Long) { 2L -> "SHA256"; 3L -> "SHA512"; else -> "SHA1" }
                        5 -> digits = if (x as Long == 2L) 8 else 6
                        6 -> type = x as Long
                    }
                }
                if (type == 2L) {
                    val label = if (issuer.isNotEmpty() && name.startsWith("$issuer:")) name.substringAfter(':') else name
                    out += Names.tidy(Account(newId(), issuer, label.trim(), Otp.base32Encode(secret), algo, digits, 30, now))
                }
            }
        }
        return out
    }

    /** Minimal protobuf reader: varints and length-delimited fields only. */
    private class Proto(val b: ByteArray) {
        var i = 0
        fun varint(): Long {
            var r = 0L; var s = 0
            while (true) {
                val x = b[i++].toInt() and 0xff
                r = r or ((x and 0x7f).toLong() shl s)
                if (x < 0x80) return r
                s += 7
            }
        }
        fun fields(f: (Int, Any) -> Unit) {
            while (i < b.size) {
                val key = varint()
                when ((key and 7).toInt()) {
                    0 -> f((key shr 3).toInt(), varint())
                    2 -> { val n = varint().toInt(); f((key shr 3).toInt(), b.copyOfRange(i, i + n)); i += n }
                    1 -> i += 8
                    5 -> i += 4
                    else -> error("unsupported protobuf wire type")
                }
            }
        }
    }

    class NeedsPassword : Exception("this Aegis export is encrypted")

    /**
     * Aegis vault export (aegis-export*.json), plain or password-encrypted.
     * Returns the TOTP entries, keeping Aegis's UUIDs as IDs so re-importing
     * the same export doesn't create duplicates.
     */
    fun aegis(json: String, password: CharArray?, now: Long): Pair<List<Account>, Int> {
        val root = JSONObject(json)
        val header = root.getJSONObject("header")
        val db: JSONObject = if (header.isNull("slots")) {
            root.getJSONObject("db")
        } else {
            if (password == null) throw NeedsPassword()
            JSONObject(String(decryptAegis(header, root.getString("db"), password)))
        }
        val entries = db.getJSONArray("entries")
        val out = mutableListOf<Account>()
        var skipped = 0
        for (k in 0 until entries.length()) {
            val e = entries.getJSONObject(k)
            if (e.optString("type") != "totp") { skipped++; continue }
            val info = e.getJSONObject("info")
            out += Names.tidy(Account(
                id = e.optString("uuid").ifBlank { newId() },
                issuer = e.optString("issuer").trim(),
                label = e.optString("name").trim(),
                secret = info.getString("secret").uppercase(Locale.ROOT),
                algo = info.optString("algo", "SHA1"),
                digits = info.optInt("digits", 6),
                period = info.optInt("period", 30),
                added = now,
                icon = e.optString("icon").takeIf { it.isNotBlank() && it != "null" },
            ))
        }
        return out to skipped
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private fun gcm(key: ByteArray, nonce: ByteArray, data: ByteArray, tag: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        return c.doFinal(data + tag)
    }

    private fun decryptAegis(header: JSONObject, db: String, password: CharArray): ByteArray {
        val slots: JSONArray = header.getJSONArray("slots")
        val pw = String(password).toByteArray(Charsets.UTF_8)
        var master: ByteArray? = null
        for (k in 0 until slots.length()) {
            val s = slots.getJSONObject(k)
            if (s.getInt("type") != 1) continue // 1 = password slot
            val derived = Scrypt.derive(pw, hex(s.getString("salt")), s.getInt("n"), s.getInt("r"), s.getInt("p"), 32)
            val kp = s.getJSONObject("key_params")
            master = runCatching { gcm(derived, hex(kp.getString("nonce")), hex(s.getString("key")), hex(kp.getString("tag"))) }
                .getOrNull()
            if (master != null) break
        }
        pw.fill(0)
        master ?: throw IllegalArgumentException("wrong Aegis password")
        val p = header.getJSONObject("params")
        return gcm(master, hex(p.getString("nonce")), Base64.getDecoder().decode(db), hex(p.getString("tag")))
    }
}

/** scrypt (RFC 7914), for Aegis password slots. */
object Scrypt {
    fun derive(pw: ByteArray, salt: ByteArray, n: Int, r: Int, p: Int, len: Int): ByteArray {
        require(n > 1 && n and (n - 1) == 0) { "N must be a power of 2" }
        val b = pbkdf2(pw, salt, p * 128 * r)
        val xy = IntArray(64 * r)
        val v = IntArray(32 * r * n)
        for (i in 0 until p) smix(b, i * 128 * r, r, n, v, xy)
        return pbkdf2(pw, b, len)
    }

    /** PBKDF2-HMAC-SHA256 with one iteration, as scrypt uses it. */
    private fun pbkdf2(pw: ByteArray, salt: ByteArray, len: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(hmacKey(pw))
        val out = ByteArray(len)
        var block = 1
        var off = 0
        while (off < len) {
            mac.update(salt)
            mac.update(ByteBuffer.allocate(4).putInt(block++).array())
            val u = mac.doFinal()
            val n = minOf(u.size, len - off)
            System.arraycopy(u, 0, out, off, n)
            off += n
        }
        return out
    }

    // SecretKeySpec rejects empty keys, but HMAC allows them (RFC 7914 vector 1).
    private fun hmacKey(pw: ByteArray): java.security.Key =
        if (pw.isNotEmpty()) SecretKeySpec(pw, "HmacSHA256")
        else object : javax.crypto.SecretKey {
            override fun getAlgorithm() = "HmacSHA256"
            override fun getFormat() = "RAW"
            override fun getEncoded() = ByteArray(0)
        }

    private fun smix(b: ByteArray, bi: Int, r: Int, n: Int, v: IntArray, xy: IntArray) {
        val x = IntArray(32 * r)
        for (k in 0 until 32 * r) x[k] = le(b, bi + 4 * k)
        for (i in 0 until n) {
            System.arraycopy(x, 0, v, i * 32 * r, 32 * r)
            blockMix(x, r, xy)
        }
        for (i in 0 until n) {
            val j = x[(2 * r - 1) * 16] and (n - 1)
            for (k in 0 until 32 * r) x[k] = x[k] xor v[j * 32 * r + k]
            blockMix(x, r, xy)
        }
        for (k in 0 until 32 * r) putLe(b, bi + 4 * k, x[k])
    }

    private fun blockMix(b: IntArray, r: Int, y: IntArray) {
        val x = b.copyOfRange((2 * r - 1) * 16, 2 * r * 16)
        for (i in 0 until 2 * r) {
            for (k in 0 until 16) x[k] = x[k] xor b[i * 16 + k]
            salsa8(x)
            System.arraycopy(x, 0, y, i * 16, 16)
        }
        for (i in 0 until r) System.arraycopy(y, (2 * i) * 16, b, i * 16, 16)
        for (i in 0 until r) System.arraycopy(y, (2 * i + 1) * 16, b, (i + r) * 16, 16)
    }

    private fun salsa8(b: IntArray) {
        val x = b.copyOf()
        fun r(a: Int, s: Int) = (a shl s) or (a ushr (32 - s))
        repeat(4) {
            x[4] = x[4] xor r(x[0] + x[12], 7); x[8] = x[8] xor r(x[4] + x[0], 9)
            x[12] = x[12] xor r(x[8] + x[4], 13); x[0] = x[0] xor r(x[12] + x[8], 18)
            x[9] = x[9] xor r(x[5] + x[1], 7); x[13] = x[13] xor r(x[9] + x[5], 9)
            x[1] = x[1] xor r(x[13] + x[9], 13); x[5] = x[5] xor r(x[1] + x[13], 18)
            x[14] = x[14] xor r(x[10] + x[6], 7); x[2] = x[2] xor r(x[14] + x[10], 9)
            x[6] = x[6] xor r(x[2] + x[14], 13); x[10] = x[10] xor r(x[6] + x[2], 18)
            x[3] = x[3] xor r(x[15] + x[11], 7); x[7] = x[7] xor r(x[3] + x[15], 9)
            x[11] = x[11] xor r(x[7] + x[3], 13); x[15] = x[15] xor r(x[11] + x[7], 18)
            x[1] = x[1] xor r(x[0] + x[3], 7); x[2] = x[2] xor r(x[1] + x[0], 9)
            x[3] = x[3] xor r(x[2] + x[1], 13); x[0] = x[0] xor r(x[3] + x[2], 18)
            x[6] = x[6] xor r(x[5] + x[4], 7); x[7] = x[7] xor r(x[6] + x[5], 9)
            x[4] = x[4] xor r(x[7] + x[6], 13); x[5] = x[5] xor r(x[4] + x[7], 18)
            x[11] = x[11] xor r(x[10] + x[9], 7); x[8] = x[8] xor r(x[11] + x[10], 9)
            x[9] = x[9] xor r(x[8] + x[11], 13); x[10] = x[10] xor r(x[9] + x[8], 18)
            x[12] = x[12] xor r(x[15] + x[14], 7); x[13] = x[13] xor r(x[12] + x[15], 9)
            x[14] = x[14] xor r(x[13] + x[12], 13); x[15] = x[15] xor r(x[14] + x[13], 18)
        }
        for (k in 0 until 16) b[k] += x[k]
    }

    private fun le(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
        ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)

    private fun putLe(b: ByteArray, o: Int, v: Int) {
        b[o] = v.toByte(); b[o + 1] = (v shr 8).toByte(); b[o + 2] = (v shr 16).toByte(); b[o + 3] = (v shr 24).toByte()
    }
}
