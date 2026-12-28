package dev.mandel.layer.helm

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.ui.geometry.Rect
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.Reader

internal const val HELM_FILE_PREFIX = "helm:file/"
private val fileId = Regex("[A-Za-z0-9_-]{1,128}")

internal fun parseHelmFileLink(url: String): String? =
    if (url.startsWith(HELM_FILE_PREFIX)) url.removePrefix(HELM_FILE_PREFIX).takeIf(fileId::matches) else null

internal fun safeFileName(raw: String): String =
    raw.substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("""[\p{Cc}\p{Cf}:*?"<>|]"""), "_").takeLast(80).trim { it.isWhitespace() || it == '.' }.ifEmpty { "file" }

internal fun inferMime(name: String, explicit: String? = null): String {
    val type = explicit?.substringBefore(';')?.trim()?.lowercase()
    if (!type.isNullOrEmpty() && type != "application/octet-stream") {
        require(type.matches(Regex("""[a-z0-9.+_-]+/[a-z0-9.+_-]+"""))) { "Invalid MIME type" }
        return type
    }
    return when (name.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html"
        "txt", "log" -> "text/plain"
        "md" -> "text/markdown"
        "csv" -> "text/csv"
        "tsv" -> "text/tab-separated-values"
        "json" -> "application/json"
        "xml" -> "application/xml"
        "pdf" -> "application/pdf"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "xls" -> "application/vnd.ms-excel"
        "doc" -> "application/msword"
        "ppt" -> "application/vnd.ms-powerpoint"
        "zip" -> "application/zip"
        "svg" -> "image/svg+xml"
        "jpg", "jpeg" -> "image/jpeg"
        "png", "webp", "gif" -> "image/" + name.substringAfterLast('.').lowercase()
        "mp4" -> "video/mp4"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        else -> "application/octet-stream"
    }
}

internal fun fileBadge(file: Attached): String = if (file.isHtml) "HTML" else
    file.name.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,6}")) }?.uppercase()
        ?: when (file.mime) {
            "application/pdf" -> "PDF"
            "text/plain" -> "TXT"
            else -> "FILE"
        }

private val externalResources = listOf("script" to "src", "link" to "href", "img" to "src").associate { (tag, attr) ->
    tag to Regex("""<$tag\b[^<>]*?\s$attr\s*=\s*["']?\s*https?://""", RegexOption.IGNORE_CASE)
}

internal fun scanHtmlWarnings(html: String) = scanHtmlWarnings(html.reader())

// Keep scanning large reports (including data URIs) without holding a whole second copy in memory.
internal fun scanHtmlWarnings(reader: Reader): List<String> {
    val found = mutableSetOf<String>()
    val buffer = CharArray(32768)
    var tail = ""
    while (found.size < externalResources.size) {
        val count = reader.read(buffer)
        if (count < 0) break
        val chunk = tail + String(buffer, 0, count)
        for ((tag, pattern) in externalResources) if (pattern.containsMatchIn(chunk)) found += tag
        tail = chunk.takeLast(2048)
    }
    return found.map { "External <$it> resource may fail offline. Embed it in the HTML." }
}

private fun stage(ctx: Context, chats: Chats, file: Attached): File {
    require(fileId.matches(file.id))
    val root = File(ctx.cacheDir, "handoff")
    val now = System.currentTimeMillis()
    root.listFiles()?.filter { it.lastModified() < now - 86_400_000L }?.forEach { it.deleteRecursively() }
    val dir = File(root, file.id).apply { mkdirs() }
    val target = File(dir, safeFileName(file.name))
    if (!target.exists()) {
        val tmp = File.createTempFile("copy", ".tmp", dir)
        try {
            chats.attachment(file.id).copyTo(tmp, overwrite = true)
            check(tmp.renameTo(target))
        } finally {
            tmp.delete()
        }
    }
    dir.setLastModified(now)
    return target
}

private fun handoff(ctx: Context, chats: Chats, file: Attached, action: String) {
    CoroutineScope(Dispatchers.Main).launch {
        try {
            val uri = withContext(Dispatchers.IO) {
                FileProvider.getUriForFile(ctx, "dev.mandel.layer.helm.files", stage(ctx, chats, file))
            }
            val intent = Intent(action).apply {
                if (action == Intent.ACTION_VIEW) setDataAndType(uri, file.mime)
                else {
                    type = file.mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                }
                clipData = ClipData.newRawUri(file.displayTitle, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(Intent.createChooser(intent, file.displayTitle))
        } catch (_: Exception) {
            Toast.makeText(ctx, "Couldn’t open ${file.name}", Toast.LENGTH_SHORT).show()
        }
    }
}

internal fun openExternalFile(ctx: Context, chats: Chats, attached: Attached) = handoff(ctx, chats, attached, Intent.ACTION_VIEW)
internal fun shareFile(ctx: Context, chats: Chats, attached: Attached) = handoff(ctx, chats, attached, Intent.ACTION_SEND)

internal fun sniffMagicMime(head: ByteArray): String? = when {
    head.size >= 8 && head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() &&
        head[2] == 'N'.code.toByte() && head[3] == 'G'.code.toByte() -> "image/png"
    head.size >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte() -> "image/jpeg"
    head.size >= 6 && String(head, 0, 6, Charsets.US_ASCII).let { it == "GIF87a" || it == "GIF89a" } -> "image/gif"
    head.size >= 12 && String(head, 0, 4, Charsets.US_ASCII) == "RIFF" &&
        String(head, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
    head.size >= 5 && String(head, 0, 5, Charsets.US_ASCII) == "%PDF-" -> "application/pdf"
    else -> null
}

/** True when [sample] contains NUL bytes or a high ratio of non-whitespace control bytes. */
internal fun isLikelyBinary(sample: ByteArray): Boolean {
    if (sample.isEmpty()) return false
    var control = 0
    val limit = minOf(sample.size, 8192)
    for (i in 0 until limit) {
        val b = sample[i].toInt() and 0xFF
        if (b == 0) return true
        if (b < 0x20 && b != '\t'.code && b != '\n'.code && b != '\r'.code && b != 0x0C) control++
    }
    return control * 100 / limit >= 15
}

internal fun openStagedFile(ctx: Context, staged: File, title: String, mime: String, action: String = Intent.ACTION_VIEW): Boolean = runCatching {
    val uri = FileProvider.getUriForFile(ctx, "dev.mandel.layer.helm.files", staged)
    val intent = Intent(action).apply {
        if (action == Intent.ACTION_VIEW) setDataAndType(uri, mime)
        else {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
        }
        clipData = ClipData.newRawUri(title, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(intent, title))
    true
}.getOrDefault(false)

internal fun pdfPageCount(file: File): Int = runCatching {
    android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
        android.graphics.pdf.PdfRenderer(pfd).use { it.pageCount }
    }
}.getOrDefault(0)

internal fun saveToDownloads(ctx: Context, chats: Chats, attached: Attached) =
    saveToDownloads(ctx, attached.name, attached.mime) { out ->
        chats.attachment(attached.id).inputStream().use { it.copyTo(out) }
    }

internal fun saveToDownloads(ctx: Context, name: String, mime: String, write: suspend (java.io.OutputStream) -> Unit) {
    val app = ctx.applicationContext
    CoroutineScope(Dispatchers.Main).launch {
        val message = try {
            withContext(Dispatchers.IO) {
                val resolver = app.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safeFileName(name))
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
                try {
                    checkNotNull(resolver.openOutputStream(uri)).use { out ->
                        write(out)
                    }
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    check(resolver.update(uri, values, null, null) == 1)
                } catch (e: Exception) {
                    resolver.delete(uri, null, null)
                    throw e
                }
            }
            "Saved to Downloads"
        } catch (_: Exception) {
            "Couldn’t save $name"
        }
        Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
    }
}

internal fun openChatFile(
    ctx: Context, agent: Agent, chatId: String, file: Attached, onView: (Viewing) -> Unit,
    onOpenHtml: ((String, Attached) -> Unit)? = null, onTextPreview: ((Attached) -> Unit)? = null,
    gallery: Viewing? = null,
) {
    val original = agent.chats.attachment(file.id)
    when {
        file.purpose == FilePurpose.CHART_DATA -> return
        !original.isFile -> Toast.makeText(ctx, "File unavailable", Toast.LENGTH_SHORT).show()
        file.isHtml && onOpenHtml != null -> onOpenHtml(chatId, file)
        gallery != null -> onView(gallery)
        file.pages > 0 -> onView(Viewing(List(file.pages) { i ->
            Shot("${file.displayTitle}, page ${i + 1}", original, i) { Rect.Zero }
        }, 0))
        file.mime.startsWith("image/") && file.mime != "image/svg+xml" ->
            onView(Viewing(listOf(Shot(file.displayTitle, original) { Rect.Zero }), 0))
        file.isText && !file.isHtml && onTextPreview != null -> onTextPreview(file)
        else -> openExternalFile(ctx, agent.chats, file)
    }
}

internal fun List<Entry>.visibleFile(index: Int, id: String): Attached? =
    subList(0, index + 1).asReversed().firstNotNullOfOrNull { entry ->
        entry.files.find { it.id == id && it.purpose != FilePurpose.CHART_DATA }
    }

// Entry.turn identifies a single model response. One owner question can span several of those.
internal fun deliveryRows(path: List<Entry>): Map<String, List<Attached>> = buildMap {
    var start = 0
    for (i in path.indices) {
        if (i < path.lastIndex && path[i + 1].kind != Entry.Kind.OWNER) continue
        val turn = path.subList(start, i + 1)
        start = i + 1
        val answered = turn.any { it.kind == Entry.Kind.SAY }
        val seen = mutableSetOf<String>()
        for (step in turn) {
            if (step.kind != Entry.Kind.TOOL) continue
            val files = step.files.filter { it.purpose == FilePurpose.DELIVERABLE && seen.add(it.id) }
            if (files.isEmpty()) continue
            val row = if (answered) path[i].id else step.id
            put(row, get(row).orEmpty() + files)
        }
    }
}
