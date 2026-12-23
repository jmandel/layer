package dev.mandel.layer.scroll.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/** Lightweight memory + disk image cache for avatars and post media (no extra deps). */
class ImageCache(
    context: Context,
    private val http: OkHttpClient,
) {
    private val dir by lazy { File(context.cacheDir, "scroll_img").apply { mkdirs() } }
    private val locks = Array(32) { kotlinx.coroutines.sync.Mutex() }
    private val writes = java.util.concurrent.atomic.AtomicInteger()
    private val mem = object : LruCache<String, ImageBitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap): Int =
            (value.width * value.height * 4).coerceAtLeast(1024)
    }

    fun peek(url: String?, maxDim: Int = 960): ImageBitmap? =
        if (url.isNullOrBlank()) null else mem.get(memKey(url, maxDim))

    suspend fun load(url: String, maxDim: Int = 960): ImageBitmap? = withContext(Dispatchers.IO) {
        val key = memKey(url, maxDim)
        mem.get(key)?.let { return@withContext it }
        val fetchUrl = if (maxDim > 1024) fullResUrl(url) else url
        val bytes = fetchBytes(fetchUrl) ?: if (fetchUrl != url) fetchBytes(url) else null
        if (bytes == null) return@withContext null
        val bmp = decodeBounded(bytes, maxDim, Bitmap.Config.RGB_565) ?: return@withContext null
        bmp.prepareToDraw()
        val img = bmp.asImageBitmap()
        mem.put(key, img)
        img
    }

    /**
     * Loads a raw ARGB_8888 Android [Bitmap] at full resolution from the shared disk cache
     * (upgrading X `pbs.twimg.com/media/` URLs to `name=large`) for crisp ML Kit OCR & Gemini Nano.
     * Never pollutes the UI thumbnail memory cache; caller must recycle when done.
     */
    suspend fun loadBitmap(url: String, maxDim: Int = 2560): Bitmap? = withContext(Dispatchers.IO) {
        val fetchUrl = fullResUrl(url)
        val bytes = fetchBytes(fetchUrl) ?: if (fetchUrl != url) fetchBytes(url) else null
        if (bytes == null) return@withContext null
        decodeBounded(bytes, maxDim, Bitmap.Config.ARGB_8888)
    }

    /** Ensures the full-resolution image is cached on disk and returns its [File] for zero-copy FD handoff to Layer. */
    suspend fun ensureCachedFile(url: String): File? = withContext(Dispatchers.IO) {
        val fetchUrl = fullResUrl(url)
        val primary = File(dir, hashKey(fetchUrl))
        if (primary.exists() && primary.length() > 0L) return@withContext primary
        val bytes = fetchBytes(fetchUrl)
        if (bytes != null && primary.exists() && primary.length() > 0L) return@withContext primary
        if (fetchUrl != url) {
            val fallback = File(dir, hashKey(url))
            if (fallback.exists() && fallback.length() > 0L) return@withContext fallback
            fetchBytes(url)
            if (fallback.exists() && fallback.length() > 0L) return@withContext fallback
        }
        null
    }

    private fun memKey(url: String, maxDim: Int): String = "$url#$maxDim"

    private suspend fun fetchBytes(url: String): ByteArray? {
        val lock = locks[url.hashCode() and (locks.size - 1)]
        return lock.withLock {
            val file = File(dir, hashKey(url))
            try {
                if (!file.exists()) {
                    val request = Request.Builder().url(url).build()
                    val tmp = File.createTempFile("img", ".tmp", dir)
                    try {
                        http.newCall(request).execute().use { res ->
                            if (!res.isSuccessful) return null
                            val input = res.body?.byteStream() ?: return null
                            tmp.outputStream().use { dst ->
                                val buffer = ByteArray(16384)
                                var total = 0
                                while (true) {
                                    kotlin.coroutines.coroutineContext.ensureActive()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    total += n
                                    if (total > 32 * 1024 * 1024) return null
                                    dst.write(buffer, 0, n)
                                }
                            }
                        }
                        if (!tmp.renameTo(file)) return null
                    } finally {
                        tmp.delete()
                    }
                    if (writes.incrementAndGet() % 32 == 0) trim()
                }
                file.readBytes()
            } catch (_: java.io.IOException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    private fun trim() {
        var bytes = 0L
        for (file in dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }) {
            if (file.name.endsWith(".tmp")) continue
            bytes += file.length()
            if (bytes > 256L * 1024 * 1024) file.delete()
        }
    }

    private fun decodeBounded(bytes: ByteArray, maxDim: Int, config: Bitmap.Config): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val w = opts.outWidth
        val h = opts.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (w / sample > maxDim || h / sample > maxDim) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = config
        }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) }.getOrNull()
    }

    private fun hashKey(url: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return d.take(16).joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val TWIMG_NAME = Regex("""([?&])name=[^&]+""")

        /** Upgrades X `pbs.twimg.com/media/...` thumbnail URLs to `name=large` for zoom & OCR. */
        fun fullResUrl(url: String): String {
            if (!url.contains("pbs.twimg.com/media/", ignoreCase = true)) return url
            if (TWIMG_NAME.containsMatchIn(url)) {
                return TWIMG_NAME.replace(url, "$1name=large")
            }
            val sep = if ('?' in url) '&' else '?'
            return "${url}${sep}name=large"
        }
    }
}
