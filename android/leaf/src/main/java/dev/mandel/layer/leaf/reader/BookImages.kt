package dev.mandel.layer.leaf.reader

import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.PictureDrawable
import android.net.Uri
import android.util.Base64
import com.caverock.androidsvg.SVG
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.util.RelativeUrl

internal class ImageHit(val page: String, val source: String, val svg: Boolean = false, val alt: String = "")

private const val maxBytes = 32 * 1024 * 1024
private const val maxInline = 4 * 1024 * 1024

// Paths are relative to the archive. Never pass an absolute URL to the publication.
internal fun imagePath(page: String, source: String): String? = runCatching {
    val base = URI(page)
    val ref = URI(source.trim().replace(" ", "%20"))
    require(!base.isAbsolute && !ref.isAbsolute && ref.rawAuthority == null)
    require(ref.rawPath.isNotEmpty() && !ref.rawPath.startsWith("//"))
    val full = if (ref.rawPath.startsWith("/publication/")) ref.rawPath.removePrefix("/publication/")
        else {
            require(!ref.rawPath.startsWith('/'))
            base.resolve(ref).normalize().rawPath
        }
    val path = URI(full).path
    require(path.isNotBlank() && !path.startsWith('/') && ':' !in path && '\\' !in path)
    require(path.split('/').none { it == ".." || it == "." } && path.none { it.isISOControl() })
    path
}.getOrNull()

private fun dataImage(uri: String): ByteArray {
    val header = uri.substringBefore(',').lowercase()
    require(header.startsWith("data:image/") && ',' in uri && uri.length <= maxInline)
    val data = Uri.decode(uri.substringAfter(','))
    return if (header.endsWith(";base64")) Base64.decode(data, Base64.DEFAULT) else data.toByteArray()
}

internal suspend fun Publication.image(hit: ImageHit): Drawable = withContext(Dispatchers.IO) {
    val page = readingOrder.asSequence().map { it.url().removeQuery().removeFragment() }
        .firstOrNull { it is RelativeUrl && Uri.decode(it.toString()) == Uri.decode(hit.page) }
        ?: error("Unknown page")
    val bytes = when {
        hit.svg -> hit.source.also { require(it.length <= maxInline) }.toByteArray()
        hit.source.startsWith("data:", true) -> dataImage(hit.source)
        else -> {
            val path = requireNotNull(imagePath(page.toString(), hit.source))
            val link = resources.firstOrNull {
                val url = it.url().removeQuery().removeFragment()
                url is RelativeUrl && it.mediaType?.type == "image" && Uri.decode(url.toString()) == path
            } ?: error("Unknown image")
            val resource = requireNotNull(get(link.url().removeQuery().removeFragment()))
            try {
                require((resource.length().getOrNull() ?: 0L) <= maxBytes)
                resource.read(0L..maxBytes.toLong()).getOrNull() ?: error("Unreadable image")
            } finally { resource.close() }
        }
    }
    require(bytes.size in 1..maxBytes)
    decodeImage(bytes)
}

private fun decodeImage(bytes: ByteArray): Drawable {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    if (options.outWidth > 0 && options.outHeight > 0) {
        // Decode originals at native size unless they exceed the display bitmap budget.
        options.inJustDecodeBounds = false
        val budget = minOf(80L shl 20, Runtime.getRuntime().maxMemory() / 4)
        var sample = 1
        while ((options.outWidth.toLong() / sample) * (options.outHeight / sample) > budget / 4 ||
            maxOf(options.outWidth, options.outHeight) / sample > 16384) sample *= 2
        options.inSampleSize = sample
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
        return BitmapDrawable(null, bitmap)
    }
    require(bytes.size <= maxInline)
    // AndroidSVG has no external file resolver. Render vector commands locally at every zoom.
    SVG.setInternalEntitiesEnabled(false)
    val svg = SVG.getFromString(bytes.decodeToString())
    val box = svg.documentViewBox
    val picture = if (box != null && svg.documentWidth <= 0) {
        require(box.width() > 0 && box.height() > 0)
        val scale = 2048f / maxOf(box.width(), box.height())
        svg.renderToPicture((box.width() * scale).toInt().coerceAtLeast(1),
            (box.height() * scale).toInt().coerceAtLeast(1))
    } else svg.renderToPicture()
    require(picture.width > 0 && picture.height > 0)
    return PictureDrawable(picture)
}
