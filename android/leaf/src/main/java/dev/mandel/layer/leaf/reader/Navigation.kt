@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf.reader

import dev.mandel.layer.leaf.core.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import org.readium.r2.navigator.Decoration
import org.readium.r2.shared.publication.Link
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.services.search.search

data class Target(val locator: Locator, val passage: Passage? = null, val label: String = "",
                  val depth: Int = 0, val mark: Mark? = null) {
    val quote get() = passage?.quote ?: locator.text.highlight.orEmpty()

    // Titles and publication-wide estimates can change without moving the anchor.
    fun bookmarks(place: Locator) = mark?.ink == -1 && locator.href == place.href &&
        locator.locations.copy(totalProgression = null) == place.locations.copy(totalProgression = null)
}

fun Reader.contents(): List<Target> = buildList {
    fun addLinks(links: List<Link>, depth: Int) {
        for (link in links) {
            pub.locatorFromLink(link)?.let { add(Target(it, label = link.title ?: it.title.orEmpty(), depth = depth)) }
            addLinks(link.children, depth + 1)
        }
    }
    addLinks(pub.tableOfContents.ifEmpty { pub.readingOrder }, 0)
}

fun Reader.target(mark: Mark): Target? = runCatching {
    Locator.fromJSON(JSONObject(mark.locator))?.takeIf { loc -> positions.any { it.href == loc.href } }
        ?.let { Target(it, mark.passage, mark.label, mark = mark) }
}.getOrNull()

suspend fun Reader.find(query: String, update: (List<Target>, Int) -> Unit) {
    val results = mutableListOf<Target>()
    if (pdf != null) {
        for ((index, loc) in positions.withIndex()) {
            currentCoroutineContext().ensureActive()
            val text = pdf.file.text(index)
            var start = 0
            while (start < text.length) {
                val at = text.indexOf(query, start, ignoreCase = true)
                if (at < 0) break
                start = at + query.length
                val snippet = text.substring(maxOf(0, at - 48), minOf(text.length, start + 64))
                results.add(Target(loc, Passage(index, at, start, text.substring(at, start)),
                    snippet.replace(Regex("\\s+"), " ")))
            }
            if (index % 8 == 0) update(results.toList(), index + 1)
        }
    } else {
        val iterator = pub.search(query) ?: error("Unavailable")
        try {
            var page = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val hits = iterator.next().getOrNull() ?: break
                for (hit in hits.locators) {
                    val text = hit.text
                    val before = text.before.orEmpty()
                    val after = text.after.orEmpty()
                    val snippet = buildString {
                        if (before.length > 40) append("…")
                        append(before.takeLast(40))
                        append(text.highlight.orEmpty())
                        append(after.take(52))
                        if (after.length > 52) append("…")
                    }
                    results.add(Target(hit, label = snippet.replace(Regex("\\s+"), " ")))
                }
                page++
                if (page % 5 == 1) update(results.toList(), page)
            }
        } finally { iterator.close() }
    }
    update(results, 0)
}

fun Target.decoration(id: String, color: Int) = Decoration(id, locator, Decoration.Style.Highlight(color))
