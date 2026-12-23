package dev.mandel.layer.leaf.core

import java.security.MessageDigest

typealias Fields = Map<String, String>
typealias Vector = Map<String, Long>

fun Vector.advance(writer: String, others: List<Vector> = emptyList()): Vector {
    val next = toMutableMap()
    for (clock in others) for ((key, value) in clock) next[key] = maxOf(value, next[key] ?: 0)
    next[writer] = (next[writer] ?: 0) + 1
    return next
}

fun Vector.dominates(other: Vector) =
    other.all { (k, n) -> getOrDefault(k, 0L) >= n } && any { (k, n) -> n > other.getOrDefault(k, 0L) }

data class Branch(val writer: String, val value: String, val time: Long, val vector: Vector, val progress: Double = 0.0)

fun heads(branches: List<Branch>, writer: String) = branches
    .filter { a -> branches.none { b -> b.vector.dominates(a.vector) } }
    .sortedWith(compareByDescending<Branch> { it.writer == writer }.thenByDescending { it.time }.thenBy { it.writer })

data class Book(
    val id: String, val title: String, val author: String, val format: String, val added: Long,
    val local: Boolean, val finished: Boolean, val labels: Set<String>, val places: List<Branch>,
    val source: String = "",
) {
    val current get() = places.firstOrNull()
    val status get() = if (finished) "Finished" else if (current == null) "Unread" else "Reading"
    val percent get() = if (finished) 100 else ((current?.progress ?: 0.0) * 100).toInt().coerceIn(0, 100)
}

data class Filter(val query: String = "", val state: String = "", val label: String = "",
                  val format: String = "", val local: Boolean = false, val order: String = "Recent") {
    fun apply(all: List<Book>): List<Book> {
        val comparator = when (order) {
            "Author" -> compareBy<Book> { it.author.lowercase() }
            "Title" -> compareBy { it.title.lowercase() }
            "Added" -> compareByDescending { it.added }
            "Progress" -> compareByDescending { it.percent }
            else -> compareByDescending { it.current?.time ?: it.added }
        }
        return all.filter {
            (!local || it.local) && (label.isEmpty() || label in it.labels) &&
                (state.isEmpty() || it.status == state) && (format.isEmpty() || it.format == format) &&
                (query.isBlank() || "${it.title} ${it.author} ${it.labels.joinToString()}".contains(query.trim(), true))
        }.sortedWith(comparator.thenBy { it.id })
    }
}

data class Mark(val id: String, val book: String, val locator: String, val unit: Int, val label: String,
                val quote: String, val ink: Int, val passage: Passage?, val notes: List<Branch>)

val inks = listOf("Gold" to 0xffffc441.toInt(), "Mint" to 0xff42c998.toInt(),
    "Sky" to 0xff4ca4ff.toInt(), "Rose" to 0xffff7092.toInt())

fun markdown(book: Book, marks: List<Mark>): String = buildString {
    fun safe(text: String) = text.replace("\r", "").replace(Regex("""[\\`*_{}\[\]()<>#+.!|~-]""")) { "\\" + it.value }
    appendLine("# ${safe(book.title)}")
    appendLine(safe(book.author))
    for (mark in marks) {
        appendLine()
        appendLine("## ${safe(mark.label)} · ${inks.getOrNull(mark.ink)?.first ?: "Bookmark"}")
        if (mark.quote.isNotBlank()) safe(mark.quote).lines().forEach { appendLine("> $it") }
        mark.notes.filter { it.value.isNotBlank() }.forEach { appendLine(); appendLine(safe(it.value)) }
    }
}

fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).hex()

data class Hinge(val vertical: Boolean, val start: Int, val end: Int)
data class Layout(val spread: Boolean, val side: Boolean, val table: Boolean, val gap: Int, val split: Int)

fun layout(width: Int, height: Int, scale: Float, hinge: Hinge?, single: Boolean): Layout {
    val table = hinge?.vertical == false
    val gap = maxOf(16, (hinge?.let { it.end - it.start } ?: 0) + 16)
    val split = if (hinge != null) (hinge.start + hinge.end) / 2 else width / 2
    val enough = minOf(split, width - split) - gap / 2 - 24 >= 280
    val side = !table && (hinge != null || width >= 664 && height >= 480)
    val spread = side && enough && !single && (scale <= 1.5f || width >= 800)
    return Layout(spread, side, table, gap, split)
}
