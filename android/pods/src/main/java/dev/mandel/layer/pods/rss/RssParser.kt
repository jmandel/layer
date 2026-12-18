package dev.mandel.layer.pods.rss

import dev.mandel.layer.pods.model.Chapter
import dev.mandel.layer.pods.sync.Keys
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.io.Reader
import java.io.StringReader
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

data class ParsedFeed(
    val title: String,
    val author: String,
    val description: String,
    val imageUrl: String,
    val episodes: List<ParsedEpisode>,
)

data class ParsedEpisode(
    val id: String,
    val guid: String?,
    val mediaUrl: String,
    val title: String,
    val summary: String,
    val showNotesHtml: String = "",
    val imageUrl: String,
    val publishedAt: Long,
    val durationMs: Long,
    val fileSizeBytes: Long,
    val chapters: List<Chapter>,
    val season: Int? = null,
    val episodeNumber: Int? = null,
)

/**
 * Lightweight zero-codegen podcast RSS 2.0 / Atom parser using `XmlPullParser`.
 * Supports iTunes (`itunes:*`), Podlove Simple Chapters (`psc:chapters`), HTML stripping,
 * RFC 2822 / ISO-8601 dates, and `HH:MM:SS` / `MM:SS` / seconds durations.
 */
object RssParser {
    private val HTML_TAG = Regex("<[^>]+>")
    private val NUMERIC_ENTITY = Regex("&#(?:x([0-9a-fA-F]+)|([0-9]+));")
    private val WHITESPACE = Regex("\\s+")

    private val EXTRA_DATE_FORMATS = listOf(
        DateTimeFormatter.RFC_1123_DATE_TIME,
        DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US),
        DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss zzz", Locale.US),
        DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US),
        DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.US),
        DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm Z", Locale.US),
        DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm:ss Z", Locale.US),
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US),
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US),
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US),
    )

    fun parse(input: InputStream): ParsedFeed = parse(input.bufferedReader(Charsets.UTF_8))

    fun parse(xml: String): ParsedFeed = parse(StringReader(xml))

    internal fun newPullParser(namespaceAware: Boolean): XmlPullParser {
        val factory = runCatching { XmlPullParserFactory.newInstance() }.getOrNull()
        if (factory != null) {
            factory.isNamespaceAware = namespaceAware
            factory.newPullParser()?.let { return it }
        }
        val kxml = Class.forName("org.kxml2.io.KXmlParser").getDeclaredConstructor().newInstance() as XmlPullParser
        kxml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, namespaceAware)
        return kxml
    }

    fun parse(reader: Reader): ParsedFeed {
        val parser = newPullParser(namespaceAware = true)
        parser.setInput(reader)

        var feedTitle = ""
        var feedAuthor = ""
        var feedDescription = ""
        var feedImageUrl = ""
        val episodes = mutableListOf<ParsedEpisode>()

        var inItem = false
        var inChannelImage = false
        var depth = 0

        // Current item fields
        var itemGuid: String? = null
        var itemMediaUrl = ""
        var itemTitle = ""
        var itemSummary = ""
        var itemSummaryRaw = ""
        var itemDescription = ""
        var itemDescriptionRaw = ""
        var itemContentEncodedRaw = ""
        var itemImageUrl = ""
        var itemPubDate = 0L
        var itemDurationMs = 0L
        var itemSizeBytes = 0L
        var itemSeason: Int? = null
        var itemEpisodeNumber: Int? = null
        var itemChapters = mutableListOf<Chapter>()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    depth++
                    val local = parser.name?.lowercase(Locale.ROOT).orEmpty()
                    val prefix = parser.prefix?.lowercase(Locale.ROOT).orEmpty()

                    if (local == "item" || local == "entry") {
                        inItem = true
                        itemGuid = null
                        itemMediaUrl = ""
                        itemTitle = ""
                        itemSummary = ""
                        itemSummaryRaw = ""
                        itemDescription = ""
                        itemDescriptionRaw = ""
                        itemContentEncodedRaw = ""
                        itemImageUrl = ""
                        itemPubDate = 0L
                        itemDurationMs = 0L
                        itemSizeBytes = 0L
                        itemSeason = null
                        itemEpisodeNumber = null
                        itemChapters = mutableListOf()
                    } else if (!inItem) {
                        when {
                            local == "image" && prefix == "itunes" -> {
                                val href = parser.getAttributeValue(null, "href")?.trim().orEmpty()
                                if (href.isNotEmpty()) feedImageUrl = href
                            }
                            local == "image" && prefix.isEmpty() -> inChannelImage = true
                            inChannelImage && local == "url" -> {
                                val u = safeNextText(parser).trim()
                                if (u.isNotEmpty() && feedImageUrl.isEmpty()) feedImageUrl = u
                                depth--
                            }
                            local == "title" && !inChannelImage && feedTitle.isEmpty() -> {
                                feedTitle = safeNextText(parser).trim()
                                depth--
                            }
                            local == "author" && (prefix == "itunes" || feedAuthor.isEmpty()) -> {
                                val a = safeNextText(parser).trim()
                                if (a.isNotEmpty()) feedAuthor = a
                                depth--
                            }
                            (local == "description" || (local == "summary" && prefix == "itunes")) && feedDescription.isEmpty() -> {
                                feedDescription = cleanHtml(safeNextText(parser))
                                depth--
                            }
                        }
                    } else {
                        // Inside <item> or <entry>
                        when {
                            local == "title" && itemTitle.isEmpty() -> {
                                itemTitle = safeNextText(parser).trim()
                                depth--
                            }
                            local == "guid" || local == "id" -> {
                                val g = safeNextText(parser).trim()
                                if (g.isNotEmpty()) itemGuid = g
                                depth--
                            }
                            local == "enclosure" -> {
                                val url = parser.getAttributeValue(null, "url")?.trim().orEmpty()
                                val type = parser.getAttributeValue(null, "type")?.lowercase(Locale.ROOT).orEmpty()
                                val len = parser.getAttributeValue(null, "length")?.trim()?.toLongOrNull() ?: 0L
                                if (url.isNotEmpty() && (itemMediaUrl.isEmpty() || type.startsWith("audio/") || type.startsWith("video/"))) {
                                    itemMediaUrl = url
                                    if (len > 0L) itemSizeBytes = len
                                }
                            }
                            local == "link" && itemMediaUrl.isEmpty() -> {
                                val rel = parser.getAttributeValue(null, "rel")?.lowercase(Locale.ROOT).orEmpty()
                                val href = parser.getAttributeValue(null, "href")?.trim().orEmpty()
                                val len = parser.getAttributeValue(null, "length")?.trim()?.toLongOrNull() ?: 0L
                                if (rel == "enclosure" && href.isNotEmpty()) {
                                    itemMediaUrl = href
                                    if (len > 0L) itemSizeBytes = len
                                }
                            }
                            local == "content" && prefix == "media" && itemMediaUrl.isEmpty() -> {
                                val url = parser.getAttributeValue(null, "url")?.trim().orEmpty()
                                val type = parser.getAttributeValue(null, "type")?.lowercase(Locale.ROOT).orEmpty()
                                val len = parser.getAttributeValue(null, "fileSize")?.trim()?.toLongOrNull() ?: 0L
                                if (url.isNotEmpty() && (type.isEmpty() || type.startsWith("audio/") || type.startsWith("video/"))) {
                                    itemMediaUrl = url
                                    if (len > 0L) itemSizeBytes = len
                                }
                            }
                            local == "pubdate" || local == "published" || local == "updated" -> {
                                val ts = parseDate(safeNextText(parser))
                                if (ts > 0L && (itemPubDate == 0L || local == "pubdate" || local == "published")) {
                                    itemPubDate = ts
                                }
                                depth--
                            }
                            local == "duration" -> {
                                val dur = parseDurationMs(safeNextText(parser))
                                if (dur > 0L) itemDurationMs = dur
                                depth--
                            }
                            local == "season" && (prefix == "itunes" || parser.namespace?.contains("itunes") == true) -> {
                                val s = safeNextText(parser).trim().toIntOrNull()
                                if (s != null && s > 0) itemSeason = s
                                depth--
                            }
                            local == "episode" && (prefix == "itunes" || parser.namespace?.contains("itunes") == true) -> {
                                val n = safeNextText(parser).trim().toIntOrNull()
                                if (n != null && n > 0) itemEpisodeNumber = n
                                depth--
                            }
                            local == "summary" && prefix == "itunes" -> {
                                val raw = safeNextText(parser).trim()
                                if (raw.isNotEmpty() && itemSummaryRaw.isEmpty()) itemSummaryRaw = raw
                                val s = cleanHtml(raw)
                                if (s.isNotEmpty()) itemSummary = s
                                depth--
                            }
                            local == "encoded" && (prefix == "content" || parser.namespace?.contains("content") == true) -> {
                                val raw = safeNextText(parser).trim()
                                if (raw.isNotEmpty()) itemContentEncodedRaw = raw
                                val d = cleanHtml(raw)
                                if (d.isNotEmpty() && itemDescription.isEmpty()) itemDescription = d
                                depth--
                            }
                            local == "description" -> {
                                val raw = safeNextText(parser).trim()
                                if (raw.isNotEmpty() && itemDescriptionRaw.isEmpty()) itemDescriptionRaw = raw
                                val d = cleanHtml(raw)
                                if (d.isNotEmpty() && itemDescription.isEmpty()) itemDescription = d
                                depth--
                            }
                            local == "image" && prefix == "itunes" -> {
                                val href = parser.getAttributeValue(null, "href")?.trim().orEmpty()
                                if (href.isNotEmpty()) itemImageUrl = href
                            }
                            local == "thumbnail" && prefix == "media" && itemImageUrl.isEmpty() -> {
                                val u = parser.getAttributeValue(null, "url")?.trim().orEmpty()
                                if (u.isNotEmpty()) itemImageUrl = u
                            }
                            local == "chapter" && (prefix == "psc" || parser.namespace?.contains("podlove") == true) -> {
                                val start = parseDurationMs(parser.getAttributeValue(null, "start").orEmpty())
                                val title = parser.getAttributeValue(null, "title")?.trim().orEmpty()
                                val href = parser.getAttributeValue(null, "href")?.trim()?.takeIf { it.isNotEmpty() }
                                if (title.isNotEmpty()) {
                                    itemChapters.add(Chapter(title = title, startMs = start, url = href))
                                }
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val local = parser.name?.lowercase(Locale.ROOT).orEmpty()
                    if (local == "image" && !inItem) inChannelImage = false
                    if ((local == "item" || local == "entry") && inItem) {
                        inItem = false
                        if (itemMediaUrl.isNotEmpty()) {
                            val epId = Keys.episode(itemGuid, itemMediaUrl)
                            if (epId != null) {
                                val finalChapters = finalizeChapters(itemChapters, itemDurationMs)
                                val rawShowNotes = itemContentEncodedRaw
                                    .ifEmpty { itemDescriptionRaw }
                                    .ifEmpty { itemSummaryRaw }
                                episodes.add(
                                    ParsedEpisode(
                                        id = epId,
                                        guid = itemGuid,
                                        mediaUrl = itemMediaUrl,
                                        title = itemTitle.ifEmpty { "Untitled episode" },
                                        summary = (itemSummary.ifEmpty { itemDescription }).take(1200),
                                        showNotesHtml = rawShowNotes,
                                        imageUrl = itemImageUrl.ifEmpty { feedImageUrl },
                                        publishedAt = itemPubDate,
                                        durationMs = itemDurationMs,
                                        fileSizeBytes = itemSizeBytes,
                                        chapters = finalChapters,
                                        season = itemSeason,
                                        episodeNumber = itemEpisodeNumber,
                                    ),
                                )
                            }
                        }
                    }
                    depth--
                }
            }
            event = parser.next()
        }

        return ParsedFeed(
            title = feedTitle,
            author = feedAuthor,
            description = feedDescription.take(1200),
            imageUrl = feedImageUrl,
            episodes = episodes,
        )
    }

    private fun finalizeChapters(raw: List<Chapter>, durationMs: Long): List<Chapter> {
        if (raw.isEmpty()) return emptyList()
        val sorted = raw.sortedBy { it.startMs }
        return sorted.mapIndexed { idx, ch ->
            val end = sorted.getOrNull(idx + 1)?.startMs ?: durationMs.coerceAtLeast(ch.startMs)
            ch.copy(endMs = end)
        }
    }

    private fun safeNextText(parser: XmlPullParser): String = try {
        parser.nextText() ?: ""
    } catch (_: Exception) {
        ""
    }

    fun cleanHtml(raw: String): String {
        if (raw.isBlank()) return ""
        val noTags = HTML_TAG.replace(raw, " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&rsquo;", "’")
            .replace("&lsquo;", "‘")
            .replace("&rdquo;", "”")
            .replace("&ldquo;", "“")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace("&hellip;", "…")
        val decoded = NUMERIC_ENTITY.replace(noTags) { m ->
            val hex = m.groupValues[1]
            val dec = m.groupValues[2]
            val cp = runCatching {
                if (hex.isNotEmpty()) hex.toInt(16) else dec.toInt(10)
            }.getOrNull()
            if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else m.value
        }
        return WHITESPACE.replace(decoded, " ").trim()
    }

    fun parseDurationMs(raw: String): Long {
        val s = raw.trim()
        if (s.isEmpty()) return 0L
        // Pure seconds (optionally fractional, e.g., "1234" or "1234.5")
        s.toDoubleOrNull()?.let { secs ->
            return if (secs >= 0.0) (secs * 1000.0).toLong() else 0L
        }
        val parts = s.split(":")
        return try {
            when (parts.size) {
                2 -> {
                    val m = parts[0].trim().toLong()
                    val sec = parts[1].trim().toDouble()
                    ((m * 60.0 + sec) * 1000.0).toLong().coerceAtLeast(0L)
                }
                3 -> {
                    val h = parts[0].trim().toLong()
                    val m = parts[1].trim().toLong()
                    val sec = parts[2].trim().toDouble()
                    ((h * 3600.0 + m * 60.0 + sec) * 1000.0).toLong().coerceAtLeast(0L)
                }
                else -> 0L
            }
        } catch (_: Exception) {
            0L
        }
    }

    fun parseDate(raw: String): Long {
        val s = raw.trim().replace("GMT", "+0000").replace("UTC", "+0000")
            .replace("EST", "-0500").replace("EDT", "-0400")
            .replace("CST", "-0600").replace("CDT", "-0500")
            .replace("MST", "-0700").replace("MDT", "-0600")
            .replace("PST", "-0800").replace("PDT", "-0700")
        if (s.isEmpty()) return 0L
        runCatching { return Instant.parse(s).toEpochMilli() }
        runCatching { return OffsetDateTime.parse(s).toInstant().toEpochMilli() }
        for (fmt in EXTRA_DATE_FORMATS) {
            runCatching { return ZonedDateTime.parse(s, fmt).toInstant().toEpochMilli() }
        }
        return 0L
    }
}
