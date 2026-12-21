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

    fun peek(url: String?): ImageBitmap? = if (url.isNullOrBlank()) null else mem.get(url)

    suspend fun load(url: String, maxDim: Int = 960): ImageBitmap? = withContext(Dispatchers.IO) {
        mem.get(url)?.let { return@withContext it }
        val file = File(dir, hashKey(url))
        val bytes = if (file.exists() && file.length() > 0L) {
            runCatching { file.readBytes() }.getOrNull()
        } else {
            runCatching {
                val req = Request.Builder().url(url).get().build()
                http.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) return@use null
                    val data = res.body?.bytes() ?: return@use null
                    if (data.size <= 12 * 1024 * 1024) {
                        runCatching {
                            val tmp = File(dir, "${file.name}.tmp")
                            tmp.writeBytes(data)
                            if (!tmp.renameTo(file)) tmp.delete()
                        }
                    }
                    data
                }
            }.getOrNull()
        } ?: return@withContext null

        val bmp = decodeBounded(bytes, maxDim) ?: return@withContext null
        bmp.prepareToDraw()
        val img = bmp.asImageBitmap()
        mem.put(url, img)
        img
    }

    private fun decodeBounded(bytes: ByteArray, maxDim: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val w = opts.outWidth
        val h = opts.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (w / sample > maxDim || h / sample > maxDim) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) }.getOrNull()
    }

    private fun hashKey(url: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return d.take(16).joinToString("") { "%02x".format(it) }
    }
}
