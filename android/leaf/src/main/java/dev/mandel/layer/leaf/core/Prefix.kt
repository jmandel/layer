package dev.mandel.layer.leaf.core

import java.text.BreakIterator
import java.util.Locale

// A live selection is separate from the strictly earlier text. A saved mark is never a cut.
data class Boundary(val unit: Int, val earlier: String = "", val selection: String = "",
                    val chapter: String = "", val nearby: String = "") {
    init { require(unit >= 0) }
    companion object {
        fun pdf(page: Int, text: String, range: Passage): Boundary? {
            if (page != range.page || !range.matches(text)) return null
            val iterator = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(text) }
            if (!iterator.isBoundary(range.start) || !iterator.isBoundary(range.end)) return null
            // A PDF text stream can jump columns. Never authorize a same-page prefix with offsets.
            return Boundary(page, selection = range.quote)
        }
    }
}

enum class Starter(val label: String, val question: String) {
    Explain("Explain", "What does this passage mean?"),
    Define("Define", "What does this mean in context?"),
    Origin("Origin / context", "Where does this expression come from, and how is it used here?"),
    Translate("Translate", "Translate this passage into English."),
    Recap("Recap so far", "Recap what has happened so far in reading order, using only the earlier passages provided."),
    Themes("Key themes", "What themes should I pay attention to at this point in the book?");

    companion object {
        fun options(selected: Boolean) = if (selected) listOf(Explain, Define, Origin, Translate)
            else listOf(Recap, Themes)
    }
}

data class Block(val edition: String, val unit: Int, val index: Int, val text: String)
data class Prompt(val body: String, val output: Int)

data class MarginDraft(val question: String = "", val includeBook: Boolean = true, val recap: Boolean = false) {
    val ready get() = question.isNotBlank() && (!recap || includeBook)
    fun choose(starter: Starter) = copy(question = starter.question, recap = starter == Starter.Recap)
    fun edit(text: String) = copy(question = text, recap = false)
    fun usesHistory(cut: Boundary) = includeBook && recap && cut.selection.isEmpty()

    fun prompt(book: Book, cut: Boundary, context: Int?, outputLimit: Int?, history: List<Block> = emptyList()): Prompt? {
        val output = minOf(outputLimit ?: 384, 384)
        if (!ready || output < 32) return null
        // Conservative UTF-8 budget. Never truncate the question or the selection.
        val limit = minOf(16_000, context?.let { (it * .75).toInt() - output } ?: 4096)
        val selected = cut.selection.isNotEmpty()
        val opening = buildString {
            append("Answer the user's question")
            when {
                selected -> append(" about the highlighted passage from the book")
                usesHistory(cut) -> append(" using only the earlier passages")
                includeBook -> append(" about the book")
            }
            append(". Do not spoil later events or the ending.\n\n")
            if (includeBook) {
                val unit = if (book.format == "PDF") "Page" else "Section"
                val chapter = cut.chapter.ifBlank { "$unit ${cut.unit + 1}" }
                appendLine("<book>")
                appendLine("<title>${book.title.xmlText()}</title>")
                if (book.author.isNotBlank()) appendLine("<author>${book.author.xmlText()}</author>")
                appendLine("<chapter>${chapter.xmlText()}</chapter>")
                append("</book>\n\n")
            }
        }
        val request = buildString {
            if (selected) append("<highlighted_passage>\n${cut.selection.xmlText()}\n</highlighted_passage>\n\n")
            append("<question>\n${question.xmlText()}\n</question>")
        }
        val room = limit - (opening + request).toByteArray().size
        if (room < 0) return null
        val extra = when {
            usesHistory(cut) -> recapText(book.id, cut, history, room) ?: return null
            includeBook && selected && cut.nearby.isNotBlank() -> {
                val lead = cut.nearby.takeLast(240).dropWhile { it.isLowSurrogate() }.trim()
                "<context_before>\n${lead.xmlText()}\n</context_before>\n\n".takeIf { it.toByteArray().size <= room }.orEmpty()
            }
            else -> ""
        }
        return Prompt(opening + extra + request, output)
    }
}

// Values only appear in element text. Leave quotation marks and apostrophes intact.
private fun String.xmlText() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

// Sample only the verified prefix for the explicit recap starter. Prefer recent
// text and the beginning, then fill gaps and restore reading order.
private fun recapText(edition: String, cut: Boundary, history: List<Block>, room: Int): String? {
    val previous = history.filter { it.edition == edition && it.unit in 0 until cut.unit }
        .distinctBy { it.unit to it.index }.sortedWith(compareBy({ it.unit }, { it.index }))
    val texts = (previous.map { it.text } + cut.earlier.chunked(1500))
        .filterNot { it.contains("Project Gutenberg", true) &&
            (it.contains("This eBook is for the use", true) || it.contains("Gutenberg License", true)) }
        .map { it.trim().take(320).dropLastWhile { ch -> ch.isHighSurrogate() } }.filter { it.isNotEmpty() }
    val order = listOf(texts.lastIndex, 0) + (1..11).map { texts.size * it / 12 }
    val start = "<earlier_passages>\n"
    val end = "</earlier_passages>\n\n"
    var remaining = room - start.length - end.length
    val chosen = sortedMapOf<Int, String>()
    for (i in order.distinct()) {
        val text = texts.getOrNull(i) ?: continue
        val passage = "<passage>${text.xmlText()}</passage>\n"
        val cost = passage.toByteArray().size
        if (cost <= remaining) {
            chosen[i] = passage
            remaining -= cost
        }
    }
    if (chosen.isEmpty()) return null
    return chosen.values.joinToString("", prefix = start, postfix = end)
}
