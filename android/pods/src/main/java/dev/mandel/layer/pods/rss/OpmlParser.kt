package dev.mandel.layer.pods.rss

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.util.Locale

data class OpmlEntry(val url: String, val title: String)

object OpmlParser {
    fun parseOpml(xml: String): List<OpmlEntry> {
        val parser = RssParser.newPullParser(namespaceAware = false)
        parser.setInput(StringReader(xml))
        val out = mutableListOf<OpmlEntry>()
        val seen = mutableSetOf<String>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name?.lowercase(Locale.ROOT) == "outline") {
                val url = (parser.getAttributeValue(null, "xmlUrl")
                    ?: parser.getAttributeValue(null, "xmlurl")
                    ?: "").trim()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    if (seen.add(url)) {
                        val title = (parser.getAttributeValue(null, "title")
                            ?: parser.getAttributeValue(null, "text")
                            ?: url).trim()
                        out += OpmlEntry(url, title)
                    }
                }
            }
            event = parser.next()
        }
        return out
    }

    /** Parses tab-separated `title\turl` or `url\ttitle` lines (e.g. `feeds.tsv`). */
    fun parseTsv(tsv: String): List<OpmlEntry> {
        val out = mutableListOf<OpmlEntry>()
        val seen = mutableSetOf<String>()
        for (rawLine in tsv.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val cols = line.split('\t').map { it.trim() }.filter { it.isNotEmpty() }
            val urlIdx = cols.indexOfFirst { it.startsWith("http://") || it.startsWith("https://") }
            if (urlIdx < 0) continue
            val url = cols[urlIdx]
            if (!seen.add(url)) continue
            val title = cols.indices.firstOrNull { it != urlIdx && !cols[it].all { ch -> ch.isDigit() } }
                ?.let { cols[it] } ?: url
            out += OpmlEntry(url, title)
        }
        return out
    }
}
