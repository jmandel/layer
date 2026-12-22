package dev.mandel.layer.pods.transcript

import dev.mandel.layer.pods.db.TranscriptRepository
import dev.mandel.layer.pods.model.EpisodeTranscriptMeta
import dev.mandel.layer.pods.model.TranscriptSource
import dev.mandel.layer.pods.model.TranscriptStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.util.Locale

sealed interface PublisherFetchResult {
    data class Success(val meta: EpisodeTranscriptMeta, val source: TranscriptSource) : PublisherFetchResult
    data class NotModified(val meta: EpisodeTranscriptMeta) : PublisherFetchResult
    data class Failed(val message: String, val preservedExisting: Boolean) : PublisherFetchResult
    data object NoSources : PublisherFetchResult
}

/**
 * Publisher-first transcript resolution & bounded OkHttp fetcher (works 100% standalone without Layer).
 *
 * Resolution order:
 * 1. Requested language match before format order.
 * 2. `text/vtt` > `application/x-subrip` (`application/srt`) > `application/json` > `text/plain`.
 * 3. Falls through to the next source if a URL fails or yields invalid text; preserves any
 *    previously cached transcript on refresh failure.
 */
class TranscriptResolver(
    private val transcriptRepo: TranscriptRepository,
    private val http: OkHttpClient,
) {
    suspend fun fetchPublisherTranscript(
        feedId: String,
        epId: String,
        preferredSourceUrl: String? = null,
        preferredLanguage: String = "en",
        durationMs: Long? = null,
        forceRefresh: Boolean = false,
    ): PublisherFetchResult = withContext(Dispatchers.IO) {
        val sources = transcriptRepo.getTranscriptSources(feedId, epId)
        if (sources.isEmpty()) return@withContext PublisherFetchResult.NoSources

        val existing = transcriptRepo.getTranscriptMeta(feedId, epId)
        val ordered = if (!preferredSourceUrl.isNullOrBlank()) {
            val chosen = sources.firstOrNull { it.url == preferredSourceUrl }
            val rest = rankSources(sources.filterNot { it.url == preferredSourceUrl }, preferredLanguage)
            if (chosen != null) listOf(chosen) + rest else rankSources(sources, preferredLanguage)
        } else {
            rankSources(sources, preferredLanguage)
        }

        // Only flip DB status to FETCHING if there isn't already a ready cached transcript we want to preserve visibly.
        if (existing == null || existing.status != TranscriptStatus.READY) {
            transcriptRepo.updateStatus(
                feedId = feedId,
                epId = epId,
                status = TranscriptStatus.FETCHING,
                sourceKey = ordered.first().url,
            )
        }

        val job = currentCoroutineContext()[Job]
        var lastError: String? = null
        for (src in ordered) {
            if (job?.isCancelled == true) throw CancellationException("Transcript fetch cancelled")
            val scheme = runCatching { java.net.URI(src.url).scheme?.lowercase(Locale.ROOT) }.getOrNull()
            if (scheme != "http" && scheme != "https") {
                lastError = "Unsupported transcript URL scheme"
                continue
            }
            val reqBuilder = Request.Builder().url(src.url)
            if (!forceRefresh && existing != null && existing.status == TranscriptStatus.READY && existing.sourceKey == src.url) {
                src.etag?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("If-None-Match", it) }
                src.lastModified?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("If-Modified-Since", it) }
            }
            val call = http.newCall(reqBuilder.build())
            val handle = job?.invokeOnCompletion { if (job.isCancelled) call.cancel() }
            try {
                call.execute().use { resp ->
                    val finalScheme = resp.request.url.scheme.lowercase(Locale.ROOT)
                    if (finalScheme != "http" && finalScheme != "https") {
                        lastError = "Unsafe redirect scheme"
                        return@use
                    }
                    if (resp.code == 304 && existing != null && existing.status == TranscriptStatus.READY) {
                        return@withContext PublisherFetchResult.NotModified(existing)
                    }
                    if (!resp.isSuccessful) {
                        lastError = "HTTP ${resp.code}"
                        return@use
                    }
                    val body = resp.body ?: run {
                        lastError = "Empty transcript response"
                        return@use
                    }
                    val contentLength = body.contentLength()
                    if (contentLength > PublisherTranscriptParser.MAX_INPUT_BYTES) {
                        lastError = "Transcript file too large"
                        return@use
                    }
                    val bytes = readBoundedBytes(body.byteStream(), PublisherTranscriptParser.MAX_INPUT_BYTES) {
                        job?.isCancelled == true
                    }
                    if (bytes == null) {
                        lastError = "Transcript exceeds 8 MiB limit"
                        return@use
                    }
                    val effectiveMime = resp.header("Content-Type")
                        ?.substringBefore(';')
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() && !it.equals("application/octet-stream", ignoreCase = true) }
                        ?: src.mime
                    val parsed = PublisherTranscriptParser.parse(
                        rawText = bytes.toString(Charsets.UTF_8),
                        mime = if (src.mime.isNotBlank()) src.mime else effectiveMime,
                        language = src.language,
                    )
                    if (parsed.cues.isEmpty()) {
                        lastError = "Transcript contained no readable cues"
                        return@use
                    }
                    val saved = transcriptRepo.replacePublisherTranscriptAtomic(
                        feedId = feedId,
                        epId = epId,
                        sourceKey = src.url,
                        language = parsed.language ?: src.language,
                        timed = parsed.timed,
                        durationMs = durationMs,
                        cues = parsed.cues,
                    )
                    transcriptRepo.updateSourceCacheHeaders(
                        feedId = feedId,
                        epId = epId,
                        url = src.url,
                        etag = resp.header("ETag"),
                        lastModified = resp.header("Last-Modified"),
                    )
                    return@withContext PublisherFetchResult.Success(saved, src)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (job?.isCancelled == true) throw CancellationException("Transcript fetch cancelled", t)
                lastError = t.message?.takeIf { it.isNotBlank() }?.take(120) ?: "Couldn't fetch transcript"
            } finally {
                handle?.dispose()
            }
        }

        val errMsg = lastError ?: "Couldn't load publisher transcript"
        val preserved = existing != null && existing.status == TranscriptStatus.READY
        if (!preserved) {
            transcriptRepo.updateStatus(
                feedId = feedId,
                epId = epId,
                status = TranscriptStatus.FAILED,
                lastError = errMsg,
                sourceKey = ordered.first().url,
            )
        }
        PublisherFetchResult.Failed(errMsg, preservedExisting = preserved)
    }

    private fun readBoundedBytes(
        stream: java.io.InputStream,
        maxBytes: Int,
        isCancelled: () -> Boolean,
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            if (isCancelled()) throw CancellationException("Transcript download cancelled")
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    companion object {
        /**
         * Ranks publisher transcript sources matching requested language first, then format priority:
         * `text/vtt` > `application/x-subrip`/`application/srt` > `application/json` > `text/plain`.
         */
        fun rankSources(
            sources: List<TranscriptSource>,
            preferredLanguage: String = "en",
        ): List<TranscriptSource> {
            val prefFull = preferredLanguage.trim().replace('_', '-').lowercase(Locale.ROOT)
            val prefPrimary = prefFull.substringBefore('-')
            return sources.sortedWith(
                compareBy<TranscriptSource> { languageRank(it.language, prefFull, prefPrimary) }
                    .thenBy { formatRank(it.mime) }
                    .thenBy { if (it.rel == "captions") 1 else 0 }
                    .thenBy { it.url },
            )
        }

        internal fun languageRank(lang: String?, prefFull: String, prefPrimary: String): Int {
            val norm = lang?.trim()?.replace('_', '-')?.lowercase(Locale.ROOT).orEmpty()
            if (norm.isEmpty()) return 2
            if (norm == prefFull) return 0
            if (norm.substringBefore('-') == prefPrimary) return 1
            return 3
        }

        internal fun formatRank(mime: String): Int = when (mime.substringBefore(';').trim().lowercase(Locale.ROOT)) {
            "text/vtt" -> 0
            "application/x-subrip", "application/srt", "text/srt" -> 1
            "application/json" -> 2
            "text/plain" -> 3
            else -> 4
        }
    }
}
