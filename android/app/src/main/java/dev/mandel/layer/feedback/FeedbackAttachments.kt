package dev.mandel.layer.feedback

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Immutable
import dev.mandel.layer.client.feedback.CapturePolicy
import dev.mandel.layer.client.feedback.FeedbackCapture
import dev.mandel.layer.client.feedback.FeedbackCaptureProvider
import dev.mandel.layer.client.feedback.FeedbackRedactor
import dev.mandel.layer.client.feedback.LogSummary
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64

/** Which debug attachment part a chip or viewer represents. */
enum class AttachmentKind { SHOT, STATE, LOG }

/** In-memory load state for one debug attachment part inside `FeedbackActivity`. */
@Immutable
sealed interface AttachmentPartState<out T> {
    data object Pending : AttachmentPartState<Nothing>
    data class Ready<T>(val value: T) : AttachmentPartState<T>
    data object Unavailable : AttachmentPartState<Nothing>
}

/** Validated WebP screenshot bytes and dimensions. */
@Immutable
data class FeedbackScreenshot(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
    val mime: String = FeedbackAttachments.WEBP_MIME,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FeedbackScreenshot) return false
        return width == other.width && height == other.height && mime == other.mime && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + mime.hashCode()
        return result
    }
}

/**
 * Compact attachment summary stored in a single `att` field on `layer.feedback/<id>`:
 * `{"v":1, "shot":[w,h,bytes], "state":bytes, "log":lines, "err":errCount}`
 */
@Immutable
data class FeedbackAttachmentSummary(
    val version: Int = FeedbackAttachments.BLOB_VERSION,
    val shotWidth: Int = 0,
    val shotHeight: Int = 0,
    val shotBytes: Int = 0,
    val stateBytes: Int = 0,
    val logLines: Int = 0,
    val logErrCount: Int = 0,
) {
    val hasScreenshot: Boolean get() = shotBytes > 0 && shotWidth > 0 && shotHeight > 0
    val hasState: Boolean get() = stateBytes > 0
    val hasLog: Boolean get() = logLines > 0
    val isEmpty: Boolean get() = !hasScreenshot && !hasState && !hasLog

    fun encodeJson(): JSONObject = JSONObject().apply {
        put("v", version)
        if (hasScreenshot) {
            put("shot", JSONArray().put(shotWidth).put(shotHeight).put(shotBytes))
        }
        if (hasState) {
            put("state", stateBytes)
        }
        if (hasLog) {
            put("log", logLines)
            put("err", logErrCount.coerceAtLeast(0))
        }
    }

    companion object {
        fun decodeJson(json: JSONObject): FeedbackAttachmentSummary? {
            val version = json.optInt("v", FeedbackAttachments.BLOB_VERSION)
            var shotW = 0
            var shotH = 0
            var shotBytes = 0
            val shotArr = json.optJSONArray("shot")
            if (shotArr != null && shotArr.length() >= 3) {
                shotW = shotArr.optInt(0, 0).coerceAtLeast(0)
                shotH = shotArr.optInt(1, 0).coerceAtLeast(0)
                shotBytes = shotArr.optInt(2, 0).coerceAtLeast(0)
            }
            val stateBytes = json.optInt("state", 0).coerceAtLeast(0)
            val logLines = json.optInt("log", 0).coerceAtLeast(0)
            val logErrCount = json.optInt("err", 0).coerceAtLeast(0)
            val summary = FeedbackAttachmentSummary(
                version = version,
                shotWidth = shotW,
                shotHeight = shotH,
                shotBytes = shotBytes,
                stateBytes = stateBytes,
                logLines = logLines,
                logErrCount = logErrCount,
            )
            return if (summary.isEmpty) null else summary
        }
    }
}

/** Full in-memory debug attachment payload stored in `layer.feedback.blob/<id>`. */
@Immutable
data class FeedbackAttachmentPayload(
    val screenshot: FeedbackScreenshot? = null,
    val state: Map<String, String> = emptyMap(),
    val log: String? = null,
) {
    val isEmpty: Boolean get() = screenshot == null && state.isEmpty() && log.isNullOrBlank()
}

/** Verified capture URIs extracted from a Shake-to-Feedback launch Intent. */
@Immutable
data class ValidatedCaptureUris(
    val token: String,
    val appPackage: String,
    val shot: Uri?,
    val state: Uri?,
    val log: Uri?,
) {
    val hasAny: Boolean get() = shot != null || state != null || log != null
}

/**
 * Receiver-side validation, off-main loading, redaction re-enforcement, WebP header parsing,
 * and `<= 180 KB` sidecar JSON blob encoding/decoding for Shake-to-Feedback debug attachments.
 */
object FeedbackAttachments {
    const val BLOB_VERSION = 1
    const val WEBP_MIME = "image/webp"
    const val MAX_BLOB_JSON_BYTES = 180 * 1024
    const val MAX_IMAGE_DIM_PX = 4096

    private val UUID_TOKEN_REGEX = Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
    )

    fun isValidToken(token: String?): Boolean =
        token != null && UUID_TOKEN_REGEX.matches(token)

    /** Extracts all URIs from [intent]'s `ClipData` (used with `FLAG_GRANT_READ_URI_PERMISSION`). */
    fun extractClipUris(intent: Intent?): List<Uri> {
        val clip = intent?.clipData ?: return emptyList()
        val out = ArrayList<Uri>(clip.itemCount)
        for (i in 0 until clip.itemCount) {
            clip.getItemAt(i)?.uri?.let(out::add)
        }
        return out
    }

    /**
     * Validates incoming capture URIs against [appPackage] and [token].
     *
     * Wall 4 defense: refuses immediately for any package outside the strict 3-package allowlist
     * (`Layer`, `Pods`, `Scroll`), invalid token, wrong authority, or mismatched path.
     */
    fun validateCaptureUris(
        appPackage: String,
        token: String?,
        clipUris: List<Uri>,
    ): ValidatedCaptureUris? {
        val pkg = appPackage.trim()
        if (pkg.isEmpty() || !CapturePolicy.isCaptureAllowed(pkg)) return null
        if (!isValidToken(token) || token == null) return null
        val expectedAuthority = FeedbackCaptureProvider.authorityFor(pkg)

        var shot: Uri? = null
        var state: Uri? = null
        var log: Uri? = null

        for (uri in clipUris) {
            if (!"content".equals(uri.scheme, ignoreCase = true)) continue
            if (uri.authority != expectedAuthority) continue
            val segs = uri.pathSegments
            if (segs.size != 2 || segs[0] != token) continue
            when (segs[1]) {
                FeedbackCaptureProvider.PART_SHOT -> shot = uri
                FeedbackCaptureProvider.PART_STATE -> state = uri
                FeedbackCaptureProvider.PART_LOG -> log = uri
            }
        }
        val validated = ValidatedCaptureUris(
            token = token,
            appPackage = pkg,
            shot = shot,
            state = state,
            log = log,
        )
        return if (validated.hasAny) validated else null
    }

    /** Pure string-URI overload for JVM unit testing without Android `Uri.parse`. */
    internal fun validateCaptureUriStrings(
        appPackage: String,
        token: String?,
        uriStrings: List<String>,
    ): Map<String, String> {
        val pkg = appPackage.trim()
        if (pkg.isEmpty() || !CapturePolicy.isCaptureAllowed(pkg)) return emptyMap()
        if (!isValidToken(token) || token == null) return emptyMap()
        val expectedPrefix = "content://${FeedbackCaptureProvider.authorityFor(pkg)}/$token/"
        val out = LinkedHashMap<String, String>()
        for (raw in uriStrings) {
            if (!raw.startsWith(expectedPrefix)) continue
            val part = raw.removePrefix(expectedPrefix)
            if (part == FeedbackCaptureProvider.PART_SHOT ||
                part == FeedbackCaptureProvider.PART_STATE ||
                part == FeedbackCaptureProvider.PART_LOG
            ) {
                out[part] = raw
            }
        }
        return out
    }

    // ---- Off-main part loaders (re-enforce all caps & redaction) ----

    /** Loads and validates a WebP screenshot from [uri] off-main. Returns `null` if invalid or over cap. */
    fun loadScreenshot(context: Context, uri: Uri): FeedbackScreenshot? = runCatching {
        val bytes = readBoundedBytes(context, uri, FeedbackCapture.MAX_SHOT_BYTES) ?: return null
        decodeValidatedWebp(bytes)
    }.getOrNull()

    /** Loads, re-redacts (rules 1–8), and re-bounds app state JSON from [uri] off-main. */
    fun loadState(context: Context, uri: Uri): Map<String, String>? = runCatching {
        val bytes = readBoundedBytes(context, uri, FeedbackCapture.MAX_STATE_BYTES * 2) ?: return null
        val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
        val rawMap = LinkedHashMap<String, String>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k == "_dropped") continue
            val v = json.opt(k)?.toString() ?: continue
            rawMap[k] = v
        }
        sanitizeAndBoundState(rawMap).takeIf { it.isNotEmpty() }
    }.getOrNull()

    /** Loads, re-redacts (rules 1–9), and re-trims logcat tail from [uri] off-main. */
    fun loadLogs(context: Context, uri: Uri): String? = runCatching {
        val bytes = readBoundedBytes(context, uri, FeedbackCapture.MAX_LOG_BYTES * 2) ?: return null
        sanitizeAndBoundLogs(String(bytes, StandardCharsets.UTF_8))
    }.getOrNull()

    private fun readBoundedBytes(context: Context, uri: Uri, maxBytes: Int): ByteArray? {
        val stream = context.contentResolver.openInputStream(uri) ?: return null
        return stream.use { input ->
            val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) return@use null
                out.write(buf, 0, n)
            }
            out.toByteArray().takeIf { it.isNotEmpty() }
        }
    }

    /** Re-applies state redaction & bounds, returning an ordered `Map<String, String>` ready for UI & storage. */
    fun sanitizeAndBoundState(raw: Map<String, String>): Map<String, String> {
        val obj = FeedbackCapture.encodeStateJson(raw) ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = obj.opt(k)?.toString().orEmpty()
        }
        return out
    }

    /** Re-applies log redaction & tail bounds. Returns `null` if blank or redactor fails. */
    fun sanitizeAndBoundLogs(raw: String): String? = runCatching {
        val redacted = FeedbackRedactor.redactLogs(raw)
        val trimmed = FeedbackRedactor.trimLogTail(
            redacted,
            FeedbackCapture.MAX_LOG_LINES,
            FeedbackCapture.MAX_LOG_BYTES,
        )
        trimmed.takeIf { it.isNotBlank() }
    }.getOrNull()

    fun summarizeLogs(log: String): LogSummary = FeedbackRedactor.summarizeLogs(log)

    // ---- Pure WebP header & dimension validation ----

    fun isValidWebp(bytes: ByteArray): Boolean = parseWebpDimensions(bytes) != null

    /**
     * Parses width and height from a RIFF WebP container (`VP8 `, `VP8L`, or `VP8X`) without
     * allocating pixels. Rejects malformed headers or dimensions outside `1..MAX_IMAGE_DIM_PX`.
     */
    fun parseWebpDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 30) return null
        if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
            bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte()
        ) return null
        if (bytes[8] != 'W'.code.toByte() || bytes[9] != 'E'.code.toByte() ||
            bytes[10] != 'B'.code.toByte() || bytes[11] != 'P'.code.toByte()
        ) return null

        val chunk = String(bytes, 12, 4, StandardCharsets.US_ASCII)
        val dims: Pair<Int, Int>? = when (chunk) {
            "VP8 " -> {
                // Lossy bitstream: frame tag (3 bytes) + start code 0x9d 0x01 0x2a at offset 23..25
                if (bytes.size < 30) null
                else if ((bytes[23].toInt() and 0xFF) != 0x9D ||
                    (bytes[24].toInt() and 0xFF) != 0x01 ||
                    (bytes[25].toInt() and 0xFF) != 0x2A
                ) null
                else {
                    val w = ((bytes[26].toInt() and 0xFF) or ((bytes[27].toInt() and 0xFF) shl 8)) and 0x3FFF
                    val h = ((bytes[28].toInt() and 0xFF) or ((bytes[29].toInt() and 0xFF) shl 8)) and 0x3FFF
                    w to h
                }
            }
            "VP8L" -> {
                // Lossless bitstream: signature 0x2f at offset 20, 14-bit w-1 & h-1 at 21..24
                if (bytes.size < 25 || (bytes[20].toInt() and 0xFF) != 0x2F) null
                else {
                    val b0 = bytes[21].toInt() and 0xFF
                    val b1 = bytes[22].toInt() and 0xFF
                    val b2 = bytes[23].toInt() and 0xFF
                    val b3 = bytes[24].toInt() and 0xFF
                    val w = 1 + (b0 or ((b1 and 0x3F) shl 8))
                    val h = 1 + (((b1 and 0xC0) ushr 6) or (b2 shl 2) or ((b3 and 0x0F) shl 10))
                    w to h
                }
            }
            "VP8X" -> {
                // Extended WebP: 24-bit little-endian (width - 1) at 24..26 and (height - 1) at 27..29
                if (bytes.size < 30) null
                else {
                    val w = 1 + ((bytes[24].toInt() and 0xFF) or
                        ((bytes[25].toInt() and 0xFF) shl 8) or
                        ((bytes[26].toInt() and 0xFF) shl 16))
                    val h = 1 + ((bytes[27].toInt() and 0xFF) or
                        ((bytes[28].toInt() and 0xFF) shl 8) or
                        ((bytes[29].toInt() and 0xFF) shl 16))
                    w to h
                }
            }
            else -> null
        }
        val (w, h) = dims ?: return null
        if (w !in 1..MAX_IMAGE_DIM_PX || h !in 1..MAX_IMAGE_DIM_PX) return null
        return w to h
    }

    fun decodeValidatedWebp(bytes: ByteArray): FeedbackScreenshot? {
        if (bytes.isEmpty() || bytes.size > FeedbackCapture.MAX_SHOT_BYTES) return null
        val (w, h) = parseWebpDimensions(bytes) ?: return null
        return FeedbackScreenshot(bytes = bytes, width = w, height = h, mime = WEBP_MIME)
    }

    // ---- Blob payload JSON codec (<= 180 KB hard cap) ----

    /**
     * Encodes [payload] into the sidecar `payload` JSON object and matching [FeedbackAttachmentSummary],
     * guaranteeing the wrapped record `{"payload": ...}` is `<= MAX_BLOB_JSON_BYTES` (180 KB UTF-8).
     *
     * If over budget: halves the log repeatedly (dropping oldest lines / truncating single huge line),
     * then drops the screenshot, then drops state. Returns `null` if nothing fits.
     */
    fun encodeBlobPayload(
        payload: FeedbackAttachmentPayload,
        maxRecordBytes: Int = MAX_BLOB_JSON_BYTES,
    ): Pair<JSONObject, FeedbackAttachmentSummary>? {
        if (payload.isEmpty) return null

        var shot = payload.screenshot?.takeIf {
            it.bytes.size <= FeedbackCapture.MAX_SHOT_BYTES && isValidWebp(it.bytes)
        }
        var stateJson = if (payload.state.isNotEmpty()) {
            FeedbackCapture.encodeStateJson(payload.state)
        } else {
            null
        }
        var log = payload.log?.takeIf { it.isNotBlank() }?.let { sanitizeAndBoundLogs(it) }

        fun buildPair(): Pair<JSONObject, FeedbackAttachmentSummary>? {
            if (shot == null && stateJson == null && log.isNullOrBlank()) return null
            val obj = JSONObject().put("v", BLOB_VERSION)
            var shotW = 0
            var shotH = 0
            var shotBytes = 0
            shot?.let { s ->
                val b64 = Base64.getEncoder().encodeToString(s.bytes)
                obj.put(
                    "shot",
                    JSONObject()
                        .put("mime", s.mime)
                        .put("w", s.width)
                        .put("h", s.height)
                        .put("b64", b64),
                )
                shotW = s.width
                shotH = s.height
                shotBytes = s.bytes.size
            }
            var stateBytes = 0
            stateJson?.let { sj ->
                obj.put("state", sj)
                stateBytes = sj.toString().toByteArray(StandardCharsets.UTF_8).size
            }
            var logLines = 0
            var logErrCount = 0
            log?.takeIf { it.isNotBlank() }?.let { l ->
                obj.put("log", l)
                val sum = summarizeLogs(l)
                logLines = sum.lines
                logErrCount = sum.warnErrorCount
            }
            val summary = FeedbackAttachmentSummary(
                version = BLOB_VERSION,
                shotWidth = shotW,
                shotHeight = shotH,
                shotBytes = shotBytes,
                stateBytes = stateBytes,
                logLines = logLines,
                logErrCount = logErrCount,
            )
            return if (summary.isEmpty) null else (obj to summary)
        }

        fun encodedSize(obj: JSONObject): Int =
            JSONObject().put("payload", obj).toString().toByteArray(StandardCharsets.UTF_8).size

        var candidate = buildPair() ?: return null
        if (encodedSize(candidate.first) <= maxRecordBytes) return candidate

        // Step 1: Halve log until it fits or runs out.
        while (encodedSize(candidate.first) > maxRecordBytes) {
            val curLog = log
            if (curLog.isNullOrBlank()) break
            log = halveLog(curLog)
            candidate = buildPair() ?: break
        }
        if (encodedSize(candidate.first) <= maxRecordBytes) return candidate

        // Step 2: Drop screenshot and re-check.
        if (shot != null) {
            shot = null
            candidate = buildPair() ?: return null
            if (encodedSize(candidate.first) <= maxRecordBytes) return candidate
        }

        // Step 3: Drop state if somehow still over budget.
        if (stateJson != null) {
            stateJson = null
            candidate = buildPair() ?: return null
            if (encodedSize(candidate.first) <= maxRecordBytes) return candidate
        }

        return null
    }

    private fun halveLog(log: String): String? {
        val lines = log.lineSequence().filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty()) return null
        if (lines.size == 1) {
            val single = lines[0]
            if (single.length <= 64) return null
            return single.substring(single.length / 2)
        }
        val header = lines.firstOrNull()?.takeIf { it.startsWith("# last_exit=") }
        val body = if (header != null) lines.drop(1) else lines
        if (body.size <= 1) {
            return if (header != null && body.isEmpty()) null else body.firstOrNull()?.let { s ->
                if (s.length <= 64) null else s.substring(s.length / 2)
            }
        }
        val kept = body.takeLast(body.size / 2)
        return buildList {
            if (header != null) add(header)
            addAll(kept)
        }.joinToString("\n")
    }

    /** Decodes the `payload` JSON object from `layer.feedback.blob/<id>` safely. */
    fun decodeBlobPayload(payloadJson: JSONObject): FeedbackAttachmentPayload? {
        val shot = payloadJson.optJSONObject("shot")?.let { s ->
            val b64 = s.optString("b64", "")
            if (b64.isEmpty()) null
            else runCatching {
                val bytes = Base64.getDecoder().decode(b64)
                decodeValidatedWebp(bytes)
            }.getOrNull()
        }

        val state = LinkedHashMap<String, String>()
        payloadJson.optJSONObject("state")?.let { st ->
            val keys = st.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                state[k] = st.opt(k)?.toString().orEmpty()
            }
        }

        val log = if (payloadJson.has("log") && !payloadJson.isNull("log")) {
            payloadJson.optString("log", "").takeIf { it.isNotBlank() }
        } else {
            null
        }

        val payload = FeedbackAttachmentPayload(screenshot = shot, state = state, log = log)
        return if (payload.isEmpty) null else payload
    }
}
