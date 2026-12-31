package dev.mandel.layer.scroll.ai

import dev.mandel.layer.scroll.model.ImageInsight
import dev.mandel.layer.scroll.model.Post

data class OcrLine(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(1)
}

data class OcrBlock(
    val lines: List<OcrLine>,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/**
 * Pure paragraph-reflow formatter for OCR block/line geometry and saved-archive search matching.
 *
 * Reflows wrapped prose lines (articles, books, essays) into clean paragraphs with de-hyphenation,
 * while preserving explicit paragraph spacing, bullet/numbered lists, indented lines, and headings.
 */
object OcrReflow {

    private val LIST_PREFIX = Regex("""^([•●◦▪▸►\-*—–]|(\(?\d{1,3}[.)])|([a-zA-Z][.)])|(\[[ xX]\]))\s+.*""")
    private val SENTENCE_END = Regex("""[.!?:"”’)\]]\s*$""")
    private val CODE_END = Regex("""[{};]\s*$""")

    fun reflow(blocks: List<OcrBlock>): String {
        val nonEmpty = blocks.mapNotNull { b ->
            val cleaned = b.lines
                .mapNotNull { l -> l.text.trim().takeIf { it.isNotEmpty() }?.let { l.copy(text = it) } }
                .sortedWith(compareBy<OcrLine> { it.top }.thenBy { it.left })
            if (cleaned.isEmpty()) null else b.copy(lines = cleaned)
        }
        if (nonEmpty.isEmpty()) return ""

        val allHeights = nonEmpty.flatMap { b -> b.lines.map { it.height } }.sorted()
        val globalMedH = allHeights[allHeights.size / 2].coerceAtLeast(1)

        // Sort blocks primarily top-to-bottom; blocks on virtually the same baseline sort left-to-right.
        val sortedBlocks = nonEmpty.sortedWith { a, b ->
            val dy = a.top - b.top
            if (kotlin.math.abs(dy) <= (globalMedH * 0.5f).toInt()) a.left.compareTo(b.left)
            else dy
        }

        val paragraphs = ArrayList<String>(sortedBlocks.size)
        for (block in sortedBlocks) {
            val formatted = reflowBlock(block.lines)
            if (formatted.isNotBlank()) paragraphs += formatted
        }
        return paragraphs.joinToString("\n\n").trim()
    }

    private fun reflowBlock(lines: List<OcrLine>): String {
        if (lines.isEmpty()) return ""
        if (lines.size == 1) return lines[0].text

        val heights = lines.map { it.height }.sorted()
        val medH = heights[heights.size / 2].coerceAtLeast(1)
        val minLeft = lines.minOf { it.left }
        val maxRight = lines.maxOf { it.right }
        val blockWidth = (maxRight - minLeft).coerceAtLeast(1)

        val out = StringBuilder(lines[0].text)
        for (i in 1 until lines.size) {
            val prev = lines[i - 1]
            val cur = lines[i]
            val vGap = cur.top - prev.bottom
            val curIndent = cur.left - minLeft
            val prevWidthRatio = prev.width.toFloat() / blockWidth.toFloat()

            val isListLine = LIST_PREFIX.matches(cur.text) || cur.text.startsWith("> ")
            val isParagraphGap = vGap > medH * 0.65f
            val isIndented = curIndent > medH * 1.15f && prev.left - minLeft <= medH * 0.6f
            val isShortSentenceEnd = prevWidthRatio < 0.78f && SENTENCE_END.containsMatchIn(prev.text)
            val isShortHeading = prevWidthRatio < 0.52f && !prev.text.endsWith(",") && !prev.text.endsWith("-")
            val isCodeLine = CODE_END.containsMatchIn(prev.text)

            val shouldBreak = isListLine || isParagraphGap || isIndented ||
                isShortSentenceEnd || isShortHeading || isCodeLine

            if (shouldBreak) {
                if (isParagraphGap) out.append("\n\n") else out.append('\n')
                out.append(cur.text)
            } else if (shouldDehyphenate(prev.text, cur.text)) {
                out.setLength(out.length - 1)
                out.append(cur.text)
            } else {
                out.append(' ').append(cur.text)
            }
        }
        return out.toString().trim()
    }

    private fun shouldDehyphenate(prev: String, cur: String): Boolean {
        if (prev.length < 3 || cur.isEmpty()) return false
        if (!prev.endsWith('-')) return false
        val beforeHyphen = prev[prev.length - 2]
        return beforeHyphen.isLetter() && cur[0].isLowerCase()
    }

    /**
     * Deduplicates overlapping lines (up to 8 lines) between consecutive scrolling screenshots
     * so 2-4 image carousels read continuously without repeated sentences.
     */
    fun dedupePageOverlap(prevPage: String, nextPage: String): String {
        if (prevPage.isBlank() || nextPage.isBlank()) return nextPage
        val prevLines = prevPage.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val nextLines = nextPage.lines()
        val nextNonEmptyIdx = nextLines.indices.filter { nextLines[it].isNotBlank() }
        if (prevLines.isEmpty() || nextNonEmptyIdx.isEmpty()) return nextPage

        val maxCheck = minOf(8, prevLines.size, nextNonEmptyIdx.size)
        var bestOverlap = 0
        for (k in maxCheck downTo 1) {
            var matched = true
            for (j in 0 until k) {
                val a = normalizeLine(prevLines[prevLines.size - k + j])
                val b = normalizeLine(nextLines[nextNonEmptyIdx[j]])
                if (a.isEmpty() || a != b) {
                    matched = false
                    break
                }
            }
            if (matched) {
                bestOverlap = k
                break
            }
        }
        if (bestOverlap == 0) return nextPage
        val dropThrough = nextNonEmptyIdx[bestOverlap - 1]
        return nextLines.drop(dropThrough + 1).joinToString("\n").trimStart()
    }

    private fun normalizeLine(line: String): String =
        line.lowercase().replace(Regex("""\s+"""), " ").trim()

    /** Matches a Saved post against post copy, author, alt text, cached OCR text, and Gemini Nano description. */
    fun matchesSavedQuery(
        post: Post,
        query: String,
        insights: Map<String, ImageInsight>,
    ): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        if (post.text.lowercase().contains(q)) return true
        if (post.author.name.lowercase().contains(q)) return true
        if (post.author.handle.lowercase().contains(q)) return true
        if (post.quote?.text?.lowercase()?.contains(q) == true) return true
        for (m in post.media) {
            if (!m.alt.isNullOrBlank() && m.alt.lowercase().contains(q)) return true
            val insight = insights[m.url] ?: continue
            if (!insight.ocrText.isNullOrBlank() && insight.ocrText.lowercase().contains(q)) return true
            if (!insight.aiDescription.isNullOrBlank() && insight.aiDescription.lowercase().contains(q)) return true
        }
        return false
    }
}
