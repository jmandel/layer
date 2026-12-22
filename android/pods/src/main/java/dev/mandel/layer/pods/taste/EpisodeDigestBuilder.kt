package dev.mandel.layer.pods.taste

import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.TranscriptParagraph
import dev.mandel.layer.pods.rss.RssParser
import java.security.MessageDigest

data class EpisodeDigest(
    val id: String,
    val show: String,
    val title: String,
    val durationMinutes: Int? = null,
    val notes: String,
    val excerpt: String? = null,
)

/**
 * Pure JVM compact digest builder for Taste profile generation and batched episode scoring.
 *
 * Enforces strict field limits (show <= 100, title <= 180, notes <= 600, excerpt <= 300,
 * combined <= 1,000 chars), strips HTML, promo footers, tracking URLs and contact details,
 * and never leaks persistent episode IDs, file paths, or enclosure URLs.
 */
object EpisodeDigestBuilder {
    const val MAX_SHOW_CHARS = 100
    const val MAX_TITLE_CHARS = 180
    const val MAX_NOTES_CHARS = 600
    const val SCORING_TARGET_NOTES_CHARS = 320
    const val MAX_EXCERPT_CHARS = 300
    const val MAX_COMBINED_CHARS = 1000

    private val URL_REGEX = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val HANDLE_OR_PHONE = Regex("(?:\\+?\\d[\\d\\s().-]{7,}\\d)")
    private val WHITESPACE = Regex("\\s+")
    private val PROMO_FOOTER_MARKERS = listOf(
        "learn more about your ad choices",
        "privacy policy",
        "support this podcast",
        "support the show",
        "subscribe to ",
        "follow us on ",
        "visit podcastchoices.com",
        "megaphone.fm/adchoices",
        "patreon.com",
        "apple podcasts",
        "spotify",
        "leave us a review",
        "rate and review",
    )

    fun build(
        ephemeralId: String,
        showTitle: String,
        episode: Episode,
        rawShowNotesHtml: String? = null,
        notesMaxChars: Int = MAX_NOTES_CHARS,
        excerpt: String? = null,
    ): EpisodeDigest {
        val show = cleanField(showTitle.ifBlank { episode.showTitle }, MAX_SHOW_CHARS)
        val title = cleanField(episode.title, MAX_TITLE_CHARS)
        val durMin = episode.effectiveDurationMs
            .takeIf { it > 0L }
            ?.let { ((it + 30_000L) / 60_000L).toInt().coerceAtLeast(1) }

        val rawNotes = rawShowNotesHtml?.takeIf { it.isNotBlank() } ?: episode.summary
        val cleanedExcerpt = excerpt?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { cleanExcerpt(it, MAX_EXCERPT_CHARS) }

        // Enforce combined 1,000-character budget cleanly across show + title + notes + excerpt
        val reserved = show.length + title.length + (cleanedExcerpt?.length ?: 0)
        val allowedNotes = minOf(notesMaxChars.coerceIn(80, MAX_NOTES_CHARS), (MAX_COMBINED_CHARS - reserved).coerceAtLeast(0))
        val cleanedNotes = cleanShowNotes(rawNotes, allowedNotes)

        return EpisodeDigest(
            id = ephemeralId,
            show = show,
            title = title,
            durationMinutes = durMin,
            notes = cleanedNotes,
            excerpt = cleanedExcerpt,
        )
    }

    /**
     * Selects a single bounded transcript paragraph excerpt when transcript excerpts are authorized:
     * - For abandoned episodes: prefers the paragraph immediately preceding [stoppingRawMs]
     * - For finished/stuck-with episodes: picks a substantive paragraph from material actually heard
     * - For unstarted candidate episodes (e.g., local overnight scoring): picks an early substantive paragraph
     * - Returns `null` when [signal] is [TasteSignal.PASSED_OVER] (never send excerpts for passed-over episodes)
     */
    fun selectTranscriptExcerpt(
        paragraphs: List<TranscriptParagraph>,
        signal: TasteSignal? = null,
        stoppingRawMs: Long? = null,
    ): String? {
        if (paragraphs.isEmpty()) return null
        if (signal == TasteSignal.PASSED_OVER) return null

        val chosen = when (signal) {
            TasteSignal.ABANDONED_EARLY, TasteSignal.ABANDONED_MID -> {
                val stopMs = stoppingRawMs?.takeIf { it > 0L }
                if (stopMs != null) {
                    paragraphs
                        .filter { (it.rawStartMs ?: Long.MAX_VALUE) <= stopMs && it.text.length >= 40 }
                        .lastOrNull()
                        ?: paragraphs.lastOrNull { (it.rawStartMs ?: Long.MAX_VALUE) <= stopMs }
                } else {
                    paragraphs.firstOrNull { it.text.length >= 60 } ?: paragraphs.first()
                }
            }
            TasteSignal.FINISHED, TasteSignal.STUCK_WITH -> {
                val capMs = stoppingRawMs?.takeIf { it > 0L && signal == TasteSignal.STUCK_WITH }
                val heard = if (capMs != null) {
                    paragraphs.filter { (it.rawStartMs ?: 0L) <= capMs }
                } else {
                    paragraphs
                }
                val substantive = heard.filter { it.text.length >= 80 }
                val pool = substantive.ifEmpty { heard }
                if (pool.isEmpty()) null else pool[pool.size / 3]
            }
            null -> {
                // Scoring an unstarted transcribed episode: pick a substantive early topic paragraph
                val substantive = paragraphs.filter { it.text.length >= 80 }
                when {
                    substantive.size >= 3 -> substantive[1]
                    substantive.isNotEmpty() -> substantive.first()
                    else -> paragraphs.first()
                }
            }
            TasteSignal.PASSED_OVER -> null
        } ?: return null

        return cleanExcerpt(chosen.text, MAX_EXCERPT_CHARS)
    }

    fun cleanExcerpt(raw: String, maxChars: Int = MAX_EXCERPT_CHARS): String? {
        if (raw.isBlank() || maxChars <= 0) return null
        var text = URL_REGEX.replace(raw, " ")
        text = EMAIL_REGEX.replace(text, " ")
        text = HANDLE_OR_PHONE.replace(text, " ")
        val normalized = WHITESPACE.replace(text, " ").trim()
        return if (normalized.isEmpty()) null else truncateClean(normalized, maxChars)
    }

    fun cleanShowNotes(raw: String, maxChars: Int = MAX_NOTES_CHARS): String {
        if (raw.isBlank() || maxChars <= 0) return ""
        val plain = RssParser.cleanHtml(raw)
        var text = URL_REGEX.replace(plain, " ")
        text = EMAIL_REGEX.replace(text, " ")
        text = HANDLE_OR_PHONE.replace(text, " ")

        // Strip trailing promotional / ad-choices boilerplate from the earliest promo marker
        val lower = text.lowercase()
        var cutIdx = text.length
        for (marker in PROMO_FOOTER_MARKERS) {
            val idx = lower.indexOf(marker)
            if (idx >= 40 && idx < cutIdx) {
                cutIdx = idx
            }
        }
        if (cutIdx < text.length) {
            text = text.substring(0, cutIdx)
        }
        val normalized = WHITESPACE.replace(text, " ").trim()
        return truncateClean(normalized, maxChars)
    }

    fun computeDigestHash(digest: EpisodeDigest): String {
        val raw = "${digest.show}\n${digest.title}\n${digest.durationMinutes ?: 0}\n${digest.notes}\n${digest.excerpt.orEmpty()}"
        return MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
    }

    private fun cleanField(raw: String, maxChars: Int): String =
        truncateClean(WHITESPACE.replace(raw, " ").trim(), maxChars)

    private fun truncateClean(s: String, maxChars: Int): String {
        if (s.length <= maxChars) return s
        if (maxChars <= 1) return s.take(maxChars)
        val cut = s.lastIndexOf(' ', maxChars - 1).takeIf { it >= maxChars / 2 } ?: (maxChars - 1)
        return s.substring(0, cut).trimEnd() + "…"
    }
}
