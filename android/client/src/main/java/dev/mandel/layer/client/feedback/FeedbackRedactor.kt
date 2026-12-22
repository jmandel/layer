package dev.mandel.layer.client.feedback

import java.nio.charset.StandardCharsets

/** Compact summary of redacted logcat output for `layer.feedback` metadata and triage. */
data class LogSummary(
    val lines: Int,
    val warnErrorCount: Int,
    val topSignatures: List<String>,
)

/**
 * Pure, deterministic secret redactor for Shake-to-Feedback logs and app state.
 *
 * Runs both in the sending app (before bytes leave the process) and again in Layer's
 * `FeedbackActivity` (so outdated apps still get current rules). All regex quantifiers are
 * bounded and input lines are capped at [MAX_LINE_CHARS] to prevent runaway backtracking.
 */
object FeedbackRedactor {
    const val MAX_LINE_CHARS = 4096
    const val MAX_SIGNATURE_CHARS = 120
    const val MAX_SIGNATURES = 2

    private val PEM_COMPLETE = Regex(
        "-----BEGIN [A-Z0-9 ]{1,40}-----[\\s\\S]{0,16384}?-----END [A-Z0-9 ]{1,40}-----",
    )
    private val PEM_BEGIN_LINE = Regex("-----BEGIN [A-Z0-9 ]{1,40}-----")
    private val PEM_END_LINE = Regex("-----END [A-Z0-9 ]{1,40}-----")
    private val PEM_BODY_LINE = Regex("^[A-Za-z0-9+/=]{20,120}$")

    // Rule 2: Sensitive HTTP headers (to end of line).
    private val SENSITIVE_HEADER = Regex(
        "(?i)\\b(Authorization|Proxy-Authorization|Cookie|Set-Cookie|X-Api-Key|X-Layer-Sig|DPoP)\\s*:\\s*[^\\r\\n]{0,4096}",
    )

    // Rule 3: Auth scheme tokens (Bearer, Basic, DPoP).
    private val AUTH_SCHEME_TOKEN = Regex(
        "(?i)\\b(Bearer|Basic|DPoP)\\s+(?!<redacted>)[A-Za-z0-9._~+/=-]{4,1024}",
    )

    // Rule 4: Sensitive URI schemes (otpauth://, layer://).
    private val SENSITIVE_SCHEME_URI = Regex(
        "(?i)\\b(otpauth|layer)://[^\\s\"'<>()\\]]{1,2048}",
    )

    // Rule 5: http(s) / ws(s) URLs.
    private val WEB_URL = Regex(
        "(?i)\\b(https?|wss?)://[^\\s\"'<>()\\]]{1,2048}",
    )

    // Rule 6: Sensitive key/value pairs (JSON string, quoted value, or unquoted value).
    private const val SENSITIVE_KEY_SUFFIX =
        "(?:token|secret|password|passwd|passphrase|api_?key|secret_access_key|access_key|private_key|session|sessionid|ct0|csrf|jwt|signature|sig|credential|code_verifier|otp)"

    private val KV_JSON_STRING = Regex(
        "(?i)(\"[A-Za-z0-9_.-]{0,48}$SENSITIVE_KEY_SUFFIX\"\\s*:\\s*)\"(?:\\\\.|[^\"\\\\\\r\\n]){0,512}\"",
    )
    private val KV_QUOTED = Regex(
        "(?i)(\\b[A-Za-z0-9_.-]{0,48}$SENSITIVE_KEY_SUFFIX\\s*[:=]\\s*)([\"'])(?!<redacted>)[^\"'\\r\\n]{0,512}\\2",
    )
    private val KV_UNQUOTED = Regex(
        "(?i)(\\b[A-Za-z0-9_.-]{0,48}$SENSITIVE_KEY_SUFFIX\\s*[:=]\\s*)(?!<redacted>)(?![\"'])[^\\s,;)}\\]\"'<>]{1,512}",
    )

    // Rule 7: Known token formats.
    private val KNOWN_TOKENS = Regex(
        listOf(
            "\\beyJ[A-Za-z0-9_-]{4,512}\\.[A-Za-z0-9_-]{4,1024}\\.[A-Za-z0-9_-]{0,1024}",
            "\\bsk-[A-Za-z0-9_-]{12,256}\\b",
            "\\bgh[pousr]_[A-Za-z0-9_]{16,256}\\b",
            "\\bgithub_pat_[A-Za-z0-9_]{16,256}\\b",
            "\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b",
            "\\bAIza[0-9A-Za-z_-]{20,64}\\b",
            "\\bya29\\.[0-9A-Za-z._-]{16,256}\\b",
            "(?<![A-Za-z0-9/])1//[0-9A-Za-z_-]{16,256}\\b",
            "\\bxox[a-zA-Z]-[0-9A-Za-z-]{10,256}\\b",
            "\\bglpat-[0-9A-Za-z_-]{12,256}\\b",
            "\\btskey-[0-9A-Za-z_-]{12,256}\\b",
            "\\bAGE-SECRET-KEY-1[0-9A-Za-z]{20,128}\\b",
        ).joinToString("|"),
    )

    // Rule 8: Emails, MAC addresses, IPv4 (except 127.0.0.1).
    private val EMAIL = Regex("\\b[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,128}\\.[A-Za-z]{2,24}\\b")
    private val MAC = Regex("\\b(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}\\b")
    private val IPV4 = Regex("\\b(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\b")

    // Rule 9: High-entropy fallback (logs only, never state values; trailing '=' padding only).
    private val OPAQUE_CANDIDATE = Regex("[A-Za-z0-9+/_-]{32,4096}={0,2}")

    // Threadtime logcat line parser: `12-21 14:04:58.201  1234  5678 W Tag: message`
    private val THREADTIME_LINE = Regex(
        "^\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\s+\\d+\\s+\\d+\\s+([VDIWEFA])\\s+([^:]+):\\s*(.*)$",
    )
    private val DIGITS = Regex("\\d+")
    private val MULTI_SPACE = Regex("\\s+")

    /** Redacts a full multi-line log tail using rules 1–9. */
    fun redactLogs(raw: String): String = redact(raw, applyOpaqueFallback = true)

    /** Redacts a single state value using rules 1–8 (omitting rule 9 so chosen IDs survive). */
    fun redactStateValue(raw: String): String = redact(raw, applyOpaqueFallback = false)

    private fun redact(raw: String, applyOpaqueFallback: Boolean): String {
        if (raw.isEmpty()) return ""
        // Cap individual lines first so every downstream pass runs on bounded chunks.
        val capped = raw.lineSequence()
            .joinToString("\n") { line ->
                val clean = line.trimEnd('\r')
                if (clean.length > MAX_LINE_CHARS) clean.substring(0, MAX_LINE_CHARS) else clean
            }

        // Rule 1: Multi-line PEM blocks (including truncated blocks missing BEGIN or END).
        var text = redactPemBlocks(capped)

        // Apply line-oriented rules 2–9 line by line to keep regex bounds tight.
        text = text.lineSequence().joinToString("\n") { line ->
            var s = line
            // Rule 2: Sensitive HTTP headers
            s = SENSITIVE_HEADER.replace(s) { m -> "${m.groupValues[1]}: <redacted>" }
            // Rule 3: Auth schemes
            s = AUTH_SCHEME_TOKEN.replace(s) { m -> "${m.groupValues[1]} <redacted>" }
            // Rule 4: otpauth:// and layer://
            s = SENSITIVE_SCHEME_URI.replace(s) { m -> "${m.groupValues[1]}://<redacted>" }
            // Rule 5: http(s)/ws(s) URLs
            s = WEB_URL.replace(s) { m -> sanitizeWebUrl(m.value) }
            // Rule 6: Key-value secrets
            s = KV_JSON_STRING.replace(s) { m -> "${m.groupValues[1]}\"<redacted>\"" }
            s = KV_QUOTED.replace(s) { m -> "${m.groupValues[1]}${m.groupValues[2]}<redacted>${m.groupValues[2]}" }
            s = KV_UNQUOTED.replace(s) { m -> "${m.groupValues[1]}<redacted>" }
            // Rule 7: Known token formats
            s = KNOWN_TOKENS.replace(s, "<token>")
            // Rule 8: Emails, MACs, IPv4 (preserve 127.0.0.1)
            s = EMAIL.replace(s, "<email>")
            s = MAC.replace(s, "<mac>")
            s = IPV4.replace(s) { m -> if (m.value == "127.0.0.1") "127.0.0.1" else "<ip>" }
            // Rule 9: High-entropy fallback (logs only)
            if (applyOpaqueFallback) {
                s = OPAQUE_CANDIDATE.replace(s) { m ->
                    val token = m.value
                    if (isOpaqueSecret(token)) "<opaque:${token.length}>" else token
                }
            }
            s
        }
        return text
    }

    private fun redactPemBlocks(input: String): String {
        var text = PEM_COMPLETE.replace(input, "<pem>")
        if (!text.contains("-----BEGIN ") && !text.contains("-----END ")) {
            return text
        }
        val lines = text.split('\n').toMutableList()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (PEM_BEGIN_LINE.containsMatchIn(line)) {
                lines[i] = PEM_BEGIN_LINE.replace(line, "<pem>")
                var j = i + 1
                while (j < lines.size && isPemBodyLine(lines[j])) {
                    lines.removeAt(j)
                }
                i++
            } else if (PEM_END_LINE.containsMatchIn(line)) {
                // Handle PEM blocks whose BEGIN line was truncated off the top of the log tail.
                lines[i] = PEM_END_LINE.replace(line, "<pem>")
                var k = i - 1
                while (k >= 0 && isPemBodyLine(lines[k])) {
                    lines.removeAt(k)
                    k--
                    i--
                }
                i++
            } else {
                i++
            }
        }
        return lines.joinToString("\n")
    }

    private fun isPemBodyLine(line: String): Boolean {
        val trimmed = line.trim()
        if (PEM_BODY_LINE.matches(trimmed)) return true
        // Also strip threadtime-prefixed PEM body lines in logcat output (`... D Tag: MIIEvQIBADAN...`).
        val m = THREADTIME_LINE.matchEntire(trimmed)
        if (m != null) {
            val msg = m.groupValues[3].trim()
            if (PEM_BODY_LINE.matches(msg)) return true
        }
        return false
    }

    private fun sanitizeWebUrl(rawUrl: String): String {
        val schemeEnd = rawUrl.indexOf("://")
        if (schemeEnd < 0) return rawUrl
        val scheme = rawUrl.substring(0, schemeEnd)
        var rest = rawUrl.substring(schemeEnd + 3)

        // Preserve any trailing sentence punctuation outside the URL if attached, after stripping query/fragment.
        val cutQuery = rest.indexOf('?')
        val cutFrag = rest.indexOf('#')
        val cut = when {
            cutQuery >= 0 && cutFrag >= 0 -> minOf(cutQuery, cutFrag)
            cutQuery >= 0 -> cutQuery
            cutFrag >= 0 -> cutFrag
            else -> -1
        }
        if (cut >= 0) {
            rest = rest.substring(0, cut)
        }

        val slash = rest.indexOf('/')
        val authority = if (slash >= 0) rest.substring(0, slash) else rest
        val path = if (slash >= 0) rest.substring(slash) else ""

        // Strip userinfo (`user:pass@host` -> `host`).
        val at = authority.lastIndexOf('@')
        val cleanAuthority = if (at >= 0) authority.substring(at + 1) else authority

        if (path.isEmpty()) {
            return "$scheme://$cleanAuthority"
        }

        // Scrub long path segments (>= 20 chars containing a digit), e.g. private RSS feed tokens.
        val cleanPath = path.split('/').joinToString("/") { seg ->
            if (seg.length >= 20 && seg.any { it.isDigit() }) "<id>" else seg
        }
        return "$scheme://$cleanAuthority$cleanPath"
    }

    private fun isOpaqueSecret(token: String): Boolean {
        if (token.length < 32) return false
        var hasUpper = false
        var hasLower = false
        var hasDigit = false
        var allHex = true
        var firstChar = token[0]
        var distinctChars = 1
        for (ch in token) {
            if (ch != firstChar) distinctChars++
            when (ch) {
                in 'A'..'Z' -> {
                    hasUpper = true
                    if (ch > 'F') allHex = false
                }
                in 'a'..'z' -> {
                    hasLower = true
                    if (ch > 'f') allHex = false
                }
                in '0'..'9' -> hasDigit = true
                else -> allHex = false
            }
        }
        if (hasUpper && hasLower && hasDigit) return true
        // >= 32 hex chars (requiring at least 2 distinct chars avoids false-matching degenerate repeats like 4096 'a's).
        if (allHex && distinctChars >= 2) return true
        return false
    }

    /**
     * Trims [log] to at most [maxLines] lines and [maxBytes] UTF-8 bytes, dropping oldest
     * whole lines first while preserving a leading `# last_exit=...` header line when present.
     */
    fun trimLogTail(
        log: String,
        maxLines: Int = FeedbackCapture.MAX_LOG_LINES,
        maxBytes: Int = FeedbackCapture.MAX_LOG_BYTES,
    ): String {
        if (log.isBlank() || maxLines <= 0 || maxBytes <= 0) return ""
        val allLines = log.lineSequence()
            .map { it.trimEnd('\r') }
            .filter { it.isNotEmpty() }
            .toList()
        if (allLines.isEmpty()) return ""

        val header = allLines.firstOrNull()?.takeIf { it.startsWith("# last_exit=") }
        val body = if (header != null) allLines.drop(1) else allLines
        val maxBodyLines = if (header != null) (maxLines - 1).coerceAtLeast(0) else maxLines
        val tailLines = if (body.size > maxBodyLines) body.takeLast(maxBodyLines) else body

        val headerBytes = if (header != null) header.toByteArray(StandardCharsets.UTF_8).size else 0
        val keptReversed = ArrayList<String>(tailLines.size)
        var usedBytes = headerBytes

        for (i in tailLines.lastIndex downTo 0) {
            val line = tailLines[i]
            val lineBytes = line.toByteArray(StandardCharsets.UTF_8).size
            val separator = if (keptReversed.isNotEmpty() || header != null) 1 else 0
            if (usedBytes + separator + lineBytes > maxBytes) {
                break
            }
            keptReversed.add(line)
            usedBytes += separator + lineBytes
        }

        keptReversed.reverse()
        val result = ArrayList<String>(keptReversed.size + if (header != null) 1 else 0)
        if (header != null && headerBytes <= maxBytes) {
            result.add(header)
        }
        result.addAll(keptReversed)
        return result.joinToString("\n")
    }

    /**
     * Computes line count, warning/error count (`W`, `E`, `F`, `A` non-stack-frame entries),
     * and up to [MAX_SIGNATURES] distinct normalized signatures (`<= 120` chars each).
     */
    fun summarizeLogs(log: String): LogSummary {
        if (log.isBlank()) return LogSummary(lines = 0, warnErrorCount = 0, topSignatures = emptyList())
        val lines = log.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }.toList()
        var warnErrorCount = 0

        data class SigBucket(val display: String, var count: Int, val firstIndex: Int)
        val buckets = LinkedHashMap<String, SigBucket>()

        for ((idx, line) in lines.withIndex()) {
            val m = THREADTIME_LINE.matchEntire(line) ?: continue
            val level = m.groupValues[1]
            if (level != "W" && level != "E" && level != "F" && level != "A") continue
            val tag = m.groupValues[2].trim()
            val msg = m.groupValues[3].trim()
            if (msg.isEmpty() || isStackContinuation(msg)) continue

            warnErrorCount++
            val normMsg = MULTI_SPACE.replace(DIGITS.replace(msg, ""), " ").trim()
            val key = "$tag|$normMsg"
            val existing = buckets[key]
            if (existing != null) {
                existing.count++
            } else {
                val rawDisplay = sanitizeSingleLine("$tag: $msg")
                val clipped = if (rawDisplay.length > MAX_SIGNATURE_CHARS) {
                    rawDisplay.substring(0, MAX_SIGNATURE_CHARS - 1) + "…"
                } else {
                    rawDisplay
                }
                buckets[key] = SigBucket(display = clipped, count = 1, firstIndex = idx)
            }
        }

        val top = buckets.values
            .sortedWith(compareByDescending<SigBucket> { it.count }.thenBy { it.firstIndex })
            .take(MAX_SIGNATURES)
            .map { bucket ->
                val prefix = "${bucket.count}x "
                val maxBody = (MAX_SIGNATURE_CHARS - prefix.length).coerceAtLeast(1)
                val body = if (bucket.display.length > maxBody) {
                    bucket.display.substring(0, maxBody - 1) + "…"
                } else {
                    bucket.display
                }
                prefix + body
            }

        return LogSummary(
            lines = lines.size,
            warnErrorCount = warnErrorCount,
            topSignatures = top,
        )
    }

    private fun isStackContinuation(msg: String): Boolean =
        msg.startsWith("at ") || msg.startsWith("\tat ") || msg.startsWith("... ")

    private fun sanitizeSingleLine(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when {
                ch == '\n' || ch == '\r' || ch == '\t' -> sb.append(' ')
                ch.code < 0x20 || ch.code == 0x7F -> Unit
                else -> sb.append(ch)
            }
        }
        return MULTI_SPACE.replace(sb.toString().trim(), " ")
    }
}
