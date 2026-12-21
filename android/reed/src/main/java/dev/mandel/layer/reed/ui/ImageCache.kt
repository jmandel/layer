package dev.mandel.layer.reed.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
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
    private val dir = File(context.cacheDir, "reed_img").apply { mkdirs() }
    private val mem = object : LruCache<String, ImageBitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap): Int =
            (value.width * value.height * 4).coerceAtLeast(1024)
    }

    fun peek(url: String?, maxDim: Int = 960): ImageBitmap? =
        if (url.isNullOrBlank()) null else mem.get(memKey(url, maxDim)) ?: mem.get(url)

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

    private fun memKey(url: String, maxDim: Int): String = if (maxDim <= 960) url else "$url#$maxDim"

    private fun fetchBytes(url: String): ByteArray? {
        val file = File(dir, hashKey(url))
        return if (file.exists() && file.length() > 0L) {
            runCatching { file.readBytes() }.getOrNull()
        } else {
            runCatching {
                val req = Request.Builder().url(url).get().build()
                http.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use null
                    val data = res.body?.bytes() ?: return@use null
                    if (data.size <= 12 * 1024 * 1024) {
                        runCatching {
                            val tmp = File.createTempFile("${file.name}.", ".tmp", dir)
                            try {
                                tmp.writeBytes(data)
                                if (!tmp.renameTo(file)) tmp.delete()
                            } catch (t: Throwable) {
                                tmp.delete()
                                throw t
                            }
                        }
                    }
                    data
                }
            }.getOrNull()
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
