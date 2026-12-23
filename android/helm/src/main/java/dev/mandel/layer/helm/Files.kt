package dev.mandel.layer.helm

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A file the owner gave with a message. What it holds is kept beside the chats as att-<id>. */
data class Attached(
    val id: String,
    val name: String,
    val mime: String,
    val size: Long,
    /** How many pictures of it the model gets: itself, or a PDF's first pages. Kept as att-<id>.p<n>.webp. */
    val pictures: Int = 0,
    /** Pages in a PDF. */
    val pages: Int = 0,
) {
    /** What the names of its files begin with. */
    val key get() = "att-$id"
    fun picture(n: Int) = "$key.p$n"

    /** Where the shell and js tools find it. */
    val path get() = "$SHELL_HOME/$inShell"
    val inShell get() = "in/$id-" + name.replace(Regex("[^A-Za-z0-9._-]+"), "_").takeLast(60)

    val isText get() = mime.startsWith("text/") || mime in TEXT

    fun encode(): JSONObject = JSONObject().put("id", id).put("name", name).put("mime", mime).put("size", size).put("pictures", pictures).put("pages", pages)

    companion object {
        const val SHELL_HOME = "/data/local/tmp/helm"
        const val PDF_PAGES = 4
        private const val SIDE = 1600
        private const val SIZE_MAX = 200L * 1024 * 1024
        private val TEXT = setOf("application/json", "application/xml", "application/javascript", "application/x-sh", "application/yaml")

        fun decode(a: JSONArray?): List<Attached> = List(a?.length() ?: 0) {
            val o = a!!.getJSONObject(it)
            Attached(o.getString("id"), o.optString("name"), o.optString("mime"), o.optLong("size"), o.optInt("pictures"), o.optInt("pages"))
        }

        /** Copies [uri] in, since the right to read it doesn't last, and makes the pictures the model will see. */
        fun take(ctx: Context, chats: Chats, uri: Uri): Attached {
            val cr = ctx.contentResolver
            val id = newId()
            val mime = cr.getType(uri) ?: "application/octet-stream"
            val name = runCatching {
                cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
            val f = chats.attachment(id)
            try {
                cr.openInputStream(uri)!!.use { input ->
                    f.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var n = 0L
                        while (true) {
                            val r = input.read(buf)
                            if (r < 0) break
                            n += r
                            require(n <= SIZE_MAX) { "$name is over 200 MB" }
                            out.write(buf, 0, r)
                        }
                    }
                }
                val a = Attached(id, name, mime, f.length())
                return when {
                    mime.startsWith("image/") -> runCatching {
                        chats.savePicture(a.picture(0), ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { d, info, _ ->
                            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                            val k = SIDE.toFloat() / maxOf(info.size.width, info.size.height)
                            if (k < 1) d.setTargetSize((info.size.width * k).toInt().coerceAtLeast(1), (info.size.height * k).toInt().coerceAtLeast(1))
                        })
                        a.copy(pictures = 1)
                    }.getOrDefault(a)
                    mime == "application/pdf" -> runCatching { pdf(a, f, chats) }.getOrDefault(a)
                    else -> a
                }
            } catch (e: Exception) {
                f.delete()
                throw e
            }
        }

        private fun pdf(a: Attached, f: File, chats: Chats): Attached =
            PdfRenderer(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)).use { r ->
                val n = minOf(r.pageCount, PDF_PAGES)
                for (i in 0 until n) r.openPage(i).use { p ->
                    val k = SIDE.toFloat() / maxOf(p.width, p.height)
                    val b = Bitmap.createBitmap((p.width * k).toInt().coerceAtLeast(1), (p.height * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    b.eraseColor(android.graphics.Color.WHITE)
                    p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    chats.savePicture(a.picture(i), b)
                }
                a.copy(pictures = n, pages = r.pageCount)
            }

        fun sizeText(n: Long) = when {
            n >= 1_000_000 -> "%.1f MB".format(java.util.Locale.US, n / 1e6)
            n >= 1_000 -> "${n / 1000} KB"
            else -> "$n bytes"
        }
    }
}
