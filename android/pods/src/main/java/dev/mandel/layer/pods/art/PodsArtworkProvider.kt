package dev.mandel.layer.pods.art

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.mandel.layer.pods.PodsApp
import dev.mandel.layer.pods.model.DownloadState
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Read-only [ContentProvider] serving cached (and on-demand fetched) show/episode artwork to
 * Android Auto (`com.google.android.projection.gearhead`), SystemUI, and Nightstand via
 * `content://dev.mandel.layer.pods.artwork/art/<sha256>?size=<px>` URIs.
 *
 * Security invariants:
 * - Strictly read-only (`openFile` rejects any mode other than `"r"`; `insert`/`update`/`delete` throw).
 * - URIs carry ONLY an opaque 64-char lowercase SHA-256 hex key mapped from registered local/DB
 *   podcast artwork URLs — never raw URLs, filesystem paths, DB IDs, or PII.
 * - Rejects path traversal (`..`, encoded dots/slashes, backslashes, null bytes) and arbitrary sizes.
 * - Enforces a strict [FETCH_TIMEOUT_MS] (5 s) network ceiling via [ArtworkCache.getCachedFileBlocking]
 *   so slow podcast CDNs can never stall Android Auto artwork threads.
 */
class PodsArtworkProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? =
        if (parseUriString(uri.toString()) != null) MIME_TYPE_WEBP else null

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            throw SecurityException("PodsArtworkProvider is read-only")
        }
        val req = parseUriString(uri.toString())
            ?: throw FileNotFoundException("Invalid artwork URI")
        val ctx = context?.applicationContext
            ?: throw FileNotFoundException("Application context unavailable")
        val url = resolveUrlForHash(ctx, req.sha256)
            ?: throw FileNotFoundException("Unknown artwork key")
        val cache = ArtworkCache.get(ctx)
        val file = cache.getCachedFileBlocking(
            url = url,
            size = req.size,
            timeoutMs = FETCH_TIMEOUT_MS,
        ) ?: throw FileNotFoundException("Artwork fetch failed or timed out")
        if (!isPathInsideCacheDir(cache.cacheDirFile, file)) {
            throw SecurityException("Resolved artwork path outside cache directory")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        throw UnsupportedOperationException("PodsArtworkProvider is read-only")
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        throw UnsupportedOperationException("PodsArtworkProvider is read-only")
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int {
        throw UnsupportedOperationException("PodsArtworkProvider is read-only")
    }

    private fun resolveUrlForHash(ctx: Context, sha256: String): String? {
        urlRegistry[sha256]?.let { return it }
        // Cold-start fallback: if Android Auto held a content:// URI across a process restart,
        // re-index known artwork URLs from SQLite without ever accepting external URLs from the URI.
        val repo = (ctx as? PodsApp)?.repo ?: return null
        runCatching {
            for (feed in repo.getAllFeeds(includeArchived = true)) {
                registerUrl(feed.imageUrl)
            }
            for (ep in repo.getInProgressEpisodes(limit = 50)) {
                registerUrl(ep.imageUrl)
            }
            for (ep in repo.getEpisodesByDownloadStates(listOf(DownloadState.DOWNLOADED))) {
                registerUrl(ep.imageUrl)
            }
            for (ep in repo.getRecentEpisodes(limit = 150)) {
                registerUrl(ep.imageUrl)
            }
        }
        return urlRegistry[sha256]
    }

    data class ArtworkRequest(
        val sha256: String,
        val size: Int,
    )

    companion object {
        const val AUTHORITY = "dev.mandel.layer.pods.artwork"
        const val PATH_SEGMENT = "art"
        const val MIME_TYPE_WEBP = "image/webp"
        const val FETCH_TIMEOUT_MS = ArtworkCache.PROVIDER_TIMEOUT_MS
        private const val MAX_REGISTRY_ENTRIES = 16_384

        val ALLOWED_SIZES: Set<Int> = setOf(ArtworkCache.SIZE, ArtworkCache.TILE, ArtworkCache.LARGE)

        private val SHA256_HEX = Regex("^[0-9a-f]{64}$")
        private val urlRegistry = ConcurrentHashMap<String, String>()

        /** Computes the lowercase 64-char SHA-256 hex digest of [input]. */
        fun sha256Hex(input: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        /** Only well-formed `http://` or `https://` artwork URLs may be registered and served. */
        fun isAllowedArtworkUrl(url: String?): Boolean {
            if (url.isNullOrBlank()) return false
            val trimmed = url.trim()
            if (trimmed.length > 2048) return false
            if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return false
            val lower = trimmed.lowercase()
            return (lower.startsWith("https://") && trimmed.length > 8) ||
                (lower.startsWith("http://") && trimmed.length > 7)
        }

        /** Maps a requested pixel dimension onto one of the fixed cache sizes. */
        fun normalizeSize(size: Int): Int = when {
            size <= ArtworkCache.SIZE -> ArtworkCache.SIZE
            size <= ArtworkCache.TILE -> ArtworkCache.TILE
            else -> ArtworkCache.LARGE
        }

        /** Registers an allowed artwork URL and returns its opaque SHA-256 key, or null if invalid. */
        fun registerUrl(imageUrl: String?): String? {
            if (!isAllowedArtworkUrl(imageUrl)) return null
            val trimmed = imageUrl!!.trim()
            val hash = sha256Hex(trimmed)
            if (urlRegistry.size >= MAX_REGISTRY_ENTRIES && !urlRegistry.containsKey(hash)) {
                // Keep registry bounded without clearing active hashes aggressively
                val it = urlRegistry.keys.iterator()
                var dropped = 0
                while (it.hasNext() && dropped < MAX_REGISTRY_ENTRIES / 4) {
                    it.next()
                    it.remove()
                    dropped++
                }
            }
            urlRegistry[hash] = trimmed
            return hash
        }

        /** Looks up a previously registered artwork URL by its opaque SHA-256 key. */
        fun lookupRegisteredUrl(sha256: String): String? =
            if (SHA256_HEX.matches(sha256)) urlRegistry[sha256] else null

        /** Clears in-memory URL mappings (for tests). */
        internal fun clearRegistryForTest() {
            urlRegistry.clear()
        }

        /**
         * Registers [imageUrl] and returns its opaque `content://` URI string for Android Auto,
         * or null when [imageUrl] is blank or disallowed.
         */
        fun uriStringFor(imageUrl: String?, size: Int = ArtworkCache.TILE): String? {
            val hash = registerUrl(imageUrl) ?: return null
            val normSize = normalizeSize(size)
            return "content://$AUTHORITY/$PATH_SEGMENT/$hash?size=$normSize"
        }

        /** Registers [imageUrl] and returns its `content://` [Uri], or null when invalid. */
        fun uriFor(imageUrl: String?, size: Int = ArtworkCache.TILE): Uri? =
            uriStringFor(imageUrl, size)?.let(Uri::parse)

        /**
         * Strictly validates and parses a `content://dev.mandel.layer.pods.artwork/art/<sha256>[?size=<px>]`
         * URI string. Rejects path traversal (`..`, `%2e`, `%2f`, `\`, null bytes), arbitrary paths,
         * unknown query parameters, and non-whitelisted sizes.
         */
        fun parseUriString(rawUri: String?): ArtworkRequest? {
            if (rawUri.isNullOrBlank()) return null
            if (rawUri.any { it.code < 0x20 || it.code == 0x7F }) return null
            val lower = rawUri.lowercase()
            if (".." in rawUri || "\\" in rawUri || "#" in rawUri ||
                "%2e" in lower || "%2f" in lower || "%5c" in lower || "%00" in lower
            ) {
                return null
            }
            val prefix = "content://$AUTHORITY/"
            if (!rawUri.startsWith(prefix)) return null
            val remainder = rawUri.substring(prefix.length)
            val qIdx = remainder.indexOf('?')
            val pathPart: String
            val queryPart: String?
            if (qIdx >= 0) {
                if (remainder.indexOf('?', qIdx + 1) >= 0) return null
                pathPart = remainder.substring(0, qIdx)
                queryPart = remainder.substring(qIdx + 1)
            } else {
                pathPart = remainder
                queryPart = null
            }
            val segments = pathPart.split('/')
            if (segments.size != 2 || segments[0] != PATH_SEGMENT) return null
            val hash = segments[1]
            if (!SHA256_HEX.matches(hash)) return null

            val size = if (queryPart == null) {
                ArtworkCache.TILE
            } else {
                val eqIdx = queryPart.indexOf('=')
                if (eqIdx <= 0 || '&' in queryPart) return null
                val key = queryPart.substring(0, eqIdx)
                val value = queryPart.substring(eqIdx + 1)
                if (key != "size") return null
                val parsed = value.toIntOrNull() ?: return null
                if (parsed !in ALLOWED_SIZES) return null
                parsed
            }
            return ArtworkRequest(sha256 = hash, size = size)
        }

        /** Defense-in-depth check ensuring a served file stays strictly inside [cacheDir]. */
        internal fun isPathInsideCacheDir(cacheDir: File, candidate: File): Boolean = runCatching {
            val root = cacheDir.canonicalPath.trimEnd(File.separatorChar) + File.separatorChar
            candidate.canonicalPath.startsWith(root)
        }.getOrDefault(false)
    }
}
