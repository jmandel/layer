package dev.mandel.layer.pass

internal data class Folder(val name: String, val entries: List<Entry>)

internal fun folders(entries: List<Entry>): List<Folder> =
    entries.groupBy { it.folder }.map { (name, group) ->
        Folder(name, group.sortedWith(compareBy<Entry> { it.name.lowercase() }.thenBy { it.id }))
    }.sortedWith(compareBy<Folder> { it.name.lowercase() }.thenBy { it.name })

/** Return offsets in the original string, even when case conversion changes length. */
internal fun matchRanges(text: String, query: String): List<IntRange> = buildList {
    for (token in query.split(' ').filterNot { it.isBlank() }.distinct()) {
        var start = 0
        while (start < text.length) {
            val hit = text.indexOf(token, start, ignoreCase = true)
            if (hit < 0) break
            add(hit until hit + token.length)
            start = hit + token.length
        }
    }
}

internal data class Results(val term: String, val groups: List<Folder>)

internal fun searchResults(entries: List<Entry>, term: String) =
    Results(term, listOf(Folder("", Search.filter(entries, term))))
