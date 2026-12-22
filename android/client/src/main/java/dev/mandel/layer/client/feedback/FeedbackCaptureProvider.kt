package dev.mandel.layer.client.feedback

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.FileNotFoundException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * In-memory `ContentProvider` for zero-temp-file Shake-to-Feedback debug attachment handoff.
 *
 * Declared once in `:client`'s manifest (`${applicationId}.layerfeedback`, `exported="false"`,
 * `grantUriPermissions="true"`) and stripped from Pass and Codes manifests via `tools:node="remove"`.
 *
 * Holds at most ONE active capture (random UUID token + three bounded futures: `shot`, `state`, `log`).
 * `openFile` awaits the requested future up to [OPEN_TIMEOUT_MS] and streams bytes over a pipe.
 * Captures auto-expire after [TTL_MS] (10 minutes) or when replaced by the next shake.
 */
class FeedbackCaptureProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? {
        val segs = uri.pathSegments
        if (segs.size != 2) return null
        return when (segs[1]) {
            PART_SHOT -> MIME_SHOT
            PART_STATE -> MIME_STATE
            PART_LOG -> MIME_LOG
            else -> null
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            throw SecurityException("FeedbackCaptureProvider is read-only")
        }
        val segs = uri.pathSegments
        if (segs.size != 2) throw FileNotFoundException("Invalid capture URI")
        val token = segs[0]
        val part = segs[1]
        val mime = when (part) {
            PART_SHOT -> MIME_SHOT
            PART_STATE -> MIME_STATE
            PART_LOG -> MIME_LOG
            else -> throw FileNotFoundException("Unknown capture part: $part")
        }

        val bytes = awaitBytes(token, part)
            ?: throw FileNotFoundException("Capture part unavailable: $part")

        return openPipeHelper(uri, mime, null, bytes) { output, _, _, _, data ->
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(output).use { os ->
                    if (data != null) os.write(data)
                }
            }
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        const val AUTHORITY_SUFFIX = ".layerfeedback"
        const val PART_SHOT = "shot"
        const val PART_STATE = "state"
        const val PART_LOG = "log"

        const val MIME_SHOT = "image/webp"
        const val MIME_STATE = "application/json"
        const val MIME_LOG = "text/plain"

        const val OPEN_TIMEOUT_MS = 1_500L
        const val TTL_MS = 10L * 60L * 1_000L

        private data class Entry(
            val token: String,
            val createdElapsedMs: Long,
            val shot: CompletableFuture<ByteArray?>,
            val state: CompletableFuture<ByteArray?>,
            val log: CompletableFuture<ByteArray?>,
        )

        @Volatile
        private var current: Entry? = null

        fun authorityFor(appPackage: String): String = "$appPackage$AUTHORITY_SUFFIX"

        fun uriFor(appPackage: String, token: String, part: String): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(authorityFor(appPackage))
                .appendPath(token)
                .appendPath(part)
                .build()

        internal fun put(
            token: String,
            shot: CompletableFuture<ByteArray?>,
            state: CompletableFuture<ByteArray?>,
            log: CompletableFuture<ByteArray?>,
            nowElapsedMs: Long = elapsedMs(),
        ) {
            current = Entry(
                token = token,
                createdElapsedMs = nowElapsedMs,
                shot = shot,
                state = state,
                log = log,
            )
        }

        internal fun clear() {
            current = null
        }

        internal fun awaitBytes(
            token: String,
            part: String,
            timeoutMs: Long = OPEN_TIMEOUT_MS,
            nowElapsedMs: Long = elapsedMs(),
        ): ByteArray? {
            val entry = current ?: return null
            if (nowElapsedMs - entry.createdElapsedMs > TTL_MS) {
                current = null
                return null
            }
            if (entry.token != token) return null
            val future = when (part) {
                PART_SHOT -> entry.shot
                PART_STATE -> entry.state
                PART_LOG -> entry.log
                else -> return null
            }
            val bytes = runCatching { future.get(timeoutMs, TimeUnit.MILLISECONDS) }.getOrNull()
            return bytes?.takeIf { it.isNotEmpty() }
        }

        private fun elapsedMs(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
    }
}
