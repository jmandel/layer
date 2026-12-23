package dev.mandel.layer.leaf.core

data class Spreads(val pages: Int, val paired: Boolean) {
    init { require(pages > 0) }
    val step = if (paired) 2 else 1
    val count = (pages + step - 1) / step
    fun group(page: Int) = page / step
    fun indices(group: Int) = group * step until minOf(pages, (group + 1) * step)
    fun turn(page: Int, delta: Int) = ((group(page) + delta) * step).takeIf { it in 0 until pages }
}

data class Passage(val page: Int, val start: Int, val end: Int, val quote: String) {
    fun matches(text: String) = start >= 0 && end in (start + 1)..text.length && text.substring(start, end) == quote
}

fun selectWords(page: Int, text: String, a: Int, b: Int): Passage? {
    if (a !in text.indices || b !in text.indices) return null
    var start = minOf(a, b)
    var end = maxOf(a, b) + 1
    while (start > 0 && text[start - 1].isLetterOrDigit()) start--
    while (end < text.length && text[end].isLetterOrDigit()) end++
    val quote = text.substring(start, end)
    return if (quote.isBlank()) null else Passage(page, start, end, quote)
}

fun pageTurn(fraction: Float, rtl: Boolean): Int {
    val direction = if (rtl) -1 else 1
    return when {
        fraction < .3f -> -direction
        fraction > .7f -> direction
        else -> 0
    }
}
