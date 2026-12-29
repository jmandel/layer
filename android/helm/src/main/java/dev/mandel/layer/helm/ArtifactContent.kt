package dev.mandel.layer.helm

import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer

internal const val TEXT_LIMIT = 2 * 1024 * 1024

/** Leave an incomplete final code point in the input buffer only when the file continues. */
internal fun artifactText(bytes: ByteArray, truncated: Boolean): String? {
    if (isLikelyBinary(bytes) || 0.toByte() in bytes) return null
    val output = CharBuffer.allocate(bytes.size)
    val result = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes), output, !truncated)
    return if (result.isError) null else output.flip().toString().removePrefix("\uFEFF")
}

internal enum class FileFormat { Html, Markdown, Table, Plain, Code, Binary }

internal data class ArtifactContent(
    val disk: File, val file: Attached, val format: FileFormat, val pages: Int,
    val text: String?, val lines: List<String>, val table: List<List<String>>, val blocks: List<Block>,
    val origin: String?, val review: ReviewDocument?,
)

internal fun readArtifact(disk: File, metadata: Attached): ArtifactContent {
    check(disk.isFile)
    val size = disk.length()
    val head = disk.inputStream().use { it.readNBytes(8192) }
    val mime = sniffMagicMime(head) ?: resolvedMime(metadata, disk)
    val pages = if (mime == "application/pdf") pdfPageCount(disk) else 0
    val file = metadata.copy(size = size, mime = mime)
    val ext = file.name.substringAfterLast('.', "").lowercase()
    val textual = isTextMime(mime) || mime.endsWith("+xml") || mime.endsWith("+json") ||
        mime == "application/octet-stream" || file.isHtml || ext in setOf("md", "csv", "tsv")
    val text = if (textual && !isLikelyBinary(head)) {
        val bytes = if (size <= head.size) head else disk.inputStream().use { it.readNBytes(TEXT_LIMIT) }
        artifactText(bytes, size > TEXT_LIMIT)
    } else null
    val format = when {
        text == null -> FileFormat.Binary
        file.isHtml -> FileFormat.Html
        ext == "md" || mime == "text/markdown" -> FileFormat.Markdown
        ext == "csv" || ext == "tsv" || mime in setOf("text/csv", "text/tab-separated-values", "text/tsv") -> FileFormat.Table
        mime in setOf("text/plain", "application/octet-stream") && ext in setOf("", "txt", "text", "log") -> FileFormat.Plain
        else -> FileFormat.Code
    }
    val table = if (format == FileFormat.Table) {
        val tsv = ext == "tsv" || mime in setOf("text/tab-separated-values", "text/tsv")
        parseDelimited(text.orEmpty(), if (tsv) '\t' else ',')
    } else emptyList()
    val blockLines = mutableListOf<Int>()
    val blocks = if (format == FileFormat.Markdown) parseMarkdown(text.orEmpty(), blockLines) else emptyList()
    val lines = text?.let(::artifactLines).orEmpty()
    val review = text?.let { ReviewDocument(artifactFingerprint(disk), lines, blocks, blockLines, it) }
    return ArtifactContent(disk, file, format, pages, text, lines, table, blocks,
        if (format == FileFormat.Html) artifactOrigin(file.id) else null, review)
}

// Keep minified JSON and long data URIs within Compose text layout limits.
internal fun artifactLines(text: String): List<String> = buildList {
    for (line in text.lineSequence()) {
        var start = 0
        while (line.length - start > 1024) {
            var end = start + 1024
            if (line[end - 1].isHighSurrogate()) end--
            add(line.substring(start, end))
            start = end
        }
        add(line.substring(start))
    }
}

/** Quoted fields may contain separators, escaped quotes and embedded newlines. */
internal fun parseDelimited(text: String, delimiter: Char): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val cell = StringBuilder()
    var quoted = false
    var i = 0
    fun field() {
        row.add(cell.toString())
        cell.clear()
    }
    while (i < text.length) {
        // Fall back to virtualized raw text for pathological dimensions.
        if (row.size >= 128 || rows.size >= 50000 || cell.length > 4096) return emptyList()
        val c = text[i++]
        when {
            c == '"' && quoted && text.getOrNull(i) == '"' -> { cell.append('"'); i++ }
            c == '"' && (quoted || cell.isEmpty()) -> quoted = !quoted
            quoted -> cell.append(c)
            c == delimiter -> field()
            c == '\n' || c == '\r' -> {
                if (c == '\r' && text.getOrNull(i) == '\n') i++
                field()
                rows.add(row)
                row = mutableListOf()
            }
            else -> cell.append(c)
        }
    }
    if (row.isNotEmpty() || cell.isNotEmpty() || text.endsWith('"')) {
        field()
        rows.add(row)
    }
    return rows
}
