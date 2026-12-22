package dev.mandel.layer.pods.transcript

import dev.mandel.layer.pods.model.TranscriptCue
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class ParsedPublisherTranscript(
    val cues: List<TranscriptCue>,
    val timed: Boolean,
    val language: String? = null,
)

/**
 * Pure JVM parser for Podcasting 2.0 publisher transcripts:
 * - WebVTT (`text/vtt`)
 * - SubRip SRT (`application/x-subrip`, `application/srt`, `text/srt`)
 * - Podcasting 2.0 JSON (`application/json`)
 * - Plain text (`text/plain`)
 *
 * Caps input at 8 MiB and 100,000 cues, strips unsafe markup while preserving speaker labels,
 * and tolerates malformed cues cleanly without throwing.
 */
object PublisherTranscriptParser {
    const val MAX_INPUT_BYTES = 8 * 1024 * 1024
    const val MAX_CUES = 100_000

    private val VTT_VOICE_OPEN = Regex("<v(?:\\.[^\\s>]+)?\\s+([^>]+)>", RegexOption.IGNORE_CASE)
    private val VTT_OR_HTML_TAG = Regex("<[^>]+>")
    private val ASS_TAG = Regex("\\{\\\\[^}]*\\}")
    private val WHITESPACE = Regex("[ \\t\\u00A0]+")
    private val NUMERIC_ENTITY = Regex("&#(?:x([0-9a-fA-F]+)|([0-9]+));")

    fun parse(
        rawText: String,
        mime: String,
        language: String? = null,
    ): ParsedPublisherTranscript {
        val bytes = rawText.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_INPUT_BYTES) {
            "Transcript exceeds ${MAX_INPUT_BYTES / (1024 * 1024)} MiB limit"
        }
        val cleaned = rawText.removePrefix("\uFEFF")
        val normMime = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
        return when {
            normMime == "text/vtt" -> parseVtt(cleaned, language)
            normMime == "application/x-subrip" || normMime == "application/srt" || normMime == "text/srt" ->
                parseSrt(cleaned, language)
            normMime == "application/json" || normMime.endsWith("+json") ->
                parseJson(cleaned, language)
            normMime == "text/plain" -> parsePlainText(cleaned, language)
            cleaned.trimStart().startsWith("WEBVTT", ignoreCase = true) -> parseVtt(cleaned, language)
            cleaned.trimStart().startsWith("{") || cleaned.trimStart().startsWith("[") -> parseJson(cleaned, language)
            cleaned.contains("-->") -> parseSrt(cleaned, language)
            else -> parsePlainText(cleaned, language)
        }
    }

    fun parseVtt(raw: String, language: String? = null): ParsedPublisherTranscript {
        val lines = normalizeLineEndings(raw).split('\n')
        val cues = mutableListOf<TranscriptCue>()
        var i = 0

        // Skip optional WEBVTT header and header metadata lines until first blank line
        if (i < lines.size && lines[i].trimStart().startsWith("WEBVTT", ignoreCase = true)) {
            i++
            while (i < lines.size && lines[i].isNotBlank()) i++
        }

        while (i < lines.size && cues.size < MAX_CUES) {
            while (i < lines.size && lines[i].isBlank()) i++
            if (i >= lines.size) break

            val firstLine = lines[i].trim()
            // Skip NOTE, STYLE, REGION blocks
            if (firstLine.startsWith("NOTE", ignoreCase = true) ||
                firstLine.startsWith("STYLE", ignoreCase = true) ||
                firstLine.startsWith("REGION", ignoreCase = true)
            ) {
                i++
                while (i < lines.size && lines[i].isNotBlank()) i++
                continue
            }

            // Optional cue identifier line preceding the timing line
            val timingLine = if (firstLine.contains("-->")) {
                i++
                firstLine
            } else if (i + 1 < lines.size && lines[i + 1].contains("-->")) {
                i += 2
                lines[i - 1].trim()
            } else {
                // Malformed block without timing -> advance past block
                i++
                while (i < lines.size && lines[i].isNotBlank()) i++
                continue
            }

            val bodyLines = mutableListOf<String>()
            while (i < lines.size && lines[i].isNotBlank()) {
                bodyLines += lines[i]
                i++
            }

            val timing = parseTimingRange(timingLine) ?: continue
            val rawBody = bodyLines.joinToString(" ").trim()
            val (speaker, text) = extractVoiceAndCleanText(rawBody)
            if (text.isEmpty()) continue

            cues += TranscriptCue(
                sortMs = timing.first,
                ordinal = cues.size,
                startMs = timing.first,
                endMs = timing.second,
                speaker = speaker,
                text = text,
            )
        }

        return ParsedPublisherTranscript(
            cues = normalizeOrdinals(cues),
            timed = true,
            language = language,
        )
    }

    fun parseSrt(raw: String, language: String? = null): ParsedPublisherTranscript {
        val lines = normalizeLineEndings(raw).split('\n')
        val cues = mutableListOf<TranscriptCue>()
        var i = 0

        while (i < lines.size && cues.size < MAX_CUES) {
            while (i < lines.size && lines[i].isBlank()) i++
            if (i >= lines.size) break

            val line = lines[i].trim()
            val timingLine = when {
                line.contains("-->") -> {
                    i++
                    line
                }
                i + 1 < lines.size && lines[i + 1].contains("-->") -> {
                    i += 2
                    lines[i - 1].trim()
                }
                else -> {
                    i++
                    while (i < lines.size && lines[i].isNotBlank()) i++
                    continue
                }
            }

            val bodyLines = mutableListOf<String>()
            while (i < lines.size && lines[i].isNotBlank()) {
                bodyLines += lines[i]
                i++
            }

            val timing = parseTimingRange(timingLine) ?: continue
            val rawBody = bodyLines.joinToString(" ").trim()
            val (speaker, text) = extractVoiceAndCleanText(rawBody)
            if (text.isEmpty()) continue

            cues += TranscriptCue(
                sortMs = timing.first,
                ordinal = cues.size,
                startMs = timing.first,
                endMs = timing.second,
                speaker = speaker,
                text = text,
            )
        }

        return ParsedPublisherTranscript(
            cues = normalizeOrdinals(cues),
            timed = true,
            language = language,
        )
    }

    fun parseJson(raw: String, language: String? = null): ParsedPublisherTranscript {
        val trimmed = raw.trim()
        val segmentsArr: JSONArray = when {
            trimmed.startsWith("{") -> {
                val root = JSONObject(trimmed)
                root.optJSONArray("segments")
                    ?: root.optJSONArray("cues")
                    ?: root.optJSONArray("transcript")
                    ?: JSONArray()
            }
            trimmed.startsWith("[") -> JSONArray(trimmed)
            else -> return ParsedPublisherTranscript(emptyList(), timed = false, language = language)
        }

        val cues = mutableListOf<TranscriptCue>()
        var anyTimed = false
        for (i in 0 until segmentsArr.length()) {
            if (cues.size >= MAX_CUES) break
            val obj = segmentsArr.optJSONObject(i) ?: continue
            val body = cleanCueText(
                obj.optString("body", "").ifBlank { obj.optString("text", "") },
            )
            if (body.isEmpty()) continue
            val speaker = obj.optString("speaker", "").trim().takeIf { it.isNotEmpty() }
            val startMs = parseJsonTimeMs(obj, "startTime", "start_time", "start")
            val endMs = parseJsonTimeMs(obj, "endTime", "end_time", "end")
            if (startMs != null) anyTimed = true
            val safeEnd = if (startMs != null && endMs != null) maxOf(startMs, endMs) else endMs
            cues += TranscriptCue(
                sortMs = startMs ?: cues.size.toLong(),
                ordinal = cues.size,
                startMs = startMs,
                endMs = safeEnd,
                speaker = speaker,
                text = body,
            )
        }

        val finalCues = if (anyTimed) {
            normalizeOrdinals(cues)
        } else {
            cues.mapIndexed { idx, c -> c.copy(sortMs = idx.toLong(), ordinal = 0, startMs = null, endMs = null) }
        }
        return ParsedPublisherTranscript(
            cues = finalCues,
            timed = anyTimed,
            language = language,
        )
    }

    fun parsePlainText(raw: String, language: String? = null): ParsedPublisherTranscript {
        val normalized = normalizeLineEndings(raw).trim()
        if (normalized.isEmpty()) {
            return ParsedPublisherTranscript(emptyList(), timed = false, language = language)
        }
        val rawBlocks = normalized.split(Regex("\n\\s*\n+"))
        val paragraphs = mutableListOf<String>()
        for (block in rawBlocks) {
            val cleaned = WHITESPACE.replace(block.replace('\n', ' '), " ").trim()
            if (cleaned.isEmpty()) continue
            if (cleaned.length <= 500) {
                paragraphs += cleaned
            } else {
                paragraphs += splitLongText(cleaned, targetChars = 420)
            }
            if (paragraphs.size >= MAX_CUES) break
        }
        val cues = paragraphs.take(MAX_CUES).mapIndexed { idx, p ->
            TranscriptCue(
                sortMs = idx.toLong(),
                ordinal = 0,
                startMs = null,
                endMs = null,
                speaker = null,
                text = p,
            )
        }
        return ParsedPublisherTranscript(cues = cues, timed = false, language = language)
    }

    private fun parseJsonTimeMs(obj: JSONObject, vararg keys: String): Long? {
        for (key in keys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val raw = obj.get(key)
            val secs = when (raw) {
                is Number -> raw.toDouble()
                is String -> {
                    val s = raw.trim()
                    s.toDoubleOrNull() ?: parseTimestampMs(s)?.let { return it }
                }
                else -> null
            }
            if (secs != null && secs.isFinite() && secs >= 0.0) {
                return (secs * 1000.0).toLong()
            }
        }
        return null
    }

    internal fun parseTimingRange(line: String): Pair<Long, Long>? {
        val arrowIdx = line.indexOf("-->")
        if (arrowIdx < 0) return null
        val left = line.substring(0, arrowIdx).trim()
        val rightFull = line.substring(arrowIdx + 3).trim()
        // Strip VTT cue positioning settings after the end timestamp (e.g., "align:start line:0")
        val right = rightFull.substringBefore(' ').substringBefore('\t').trim()
        val startMs = parseTimestampMs(left) ?: return null
        val endMs = parseTimestampMs(right) ?: return null
        if (endMs < startMs) return startMs to startMs
        return startMs to endMs
    }

    internal fun parseTimestampMs(raw: String): Long? {
        val s = raw.trim().replace(',', '.')
        if (s.isEmpty()) return null
        val parts = s.split(':')
        return try {
            when (parts.size) {
                2 -> {
                    val m = parts[0].toLong()
                    val sec = parts[1].toDouble()
                    if (m < 0 || !sec.isFinite() || sec < 0.0) null
                    else ((m * 60.0 + sec) * 1000.0).toLong()
                }
                3 -> {
                    val h = parts[0].toLong()
                    val m = parts[1].toLong()
                    val sec = parts[2].toDouble()
                    if (h < 0 || m < 0 || !sec.isFinite() || sec < 0.0) null
                    else ((h * 3600.0 + m * 60.0 + sec) * 1000.0).toLong()
                }
                else -> null
            }
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun extractVoiceAndCleanText(raw: String): Pair<String?, String> {
        val voiceMatch = VTT_VOICE_OPEN.find(raw)
        val speaker = voiceMatch?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        val text = cleanCueText(raw)
        return speaker to text
    }

    internal fun cleanCueText(raw: String): String {
        if (raw.isBlank()) return ""
        val noAss = ASS_TAG.replace(raw, "")
        val noTags = VTT_OR_HTML_TAG.replace(noAss, "")
        val decoded = decodeEntities(noTags)
        return WHITESPACE.replace(decoded.replace('\n', ' ').replace('\r', ' '), " ").trim()
    }

    private fun decodeEntities(s: String): String {
        val named = s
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
        return NUMERIC_ENTITY.replace(named) { m ->
            val hex = m.groupValues[1]
            val dec = m.groupValues[2]
            val cp = runCatching {
                if (hex.isNotEmpty()) hex.toInt(16) else dec.toInt(10)
            }.getOrNull()
            if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else m.value
        }
    }

    private fun normalizeLineEndings(s: String): String =
        s.replace("\r\n", "\n").replace('\r', '\n')

    private fun normalizeOrdinals(cues: List<TranscriptCue>): List<TranscriptCue> {
        val sorted = cues.sortedWith(compareBy<TranscriptCue> { it.sortMs }.thenBy { it.ordinal })
        var prevSort = Long.MIN_VALUE
        var ord = 0
        return sorted.map { cue ->
            if (cue.sortMs == prevSort) {
                ord++
            } else {
                prevSort = cue.sortMs
                ord = 0
            }
            cue.copy(ordinal = ord)
        }
    }

    private fun splitLongText(text: String, targetChars: Int): List<String> {
        val out = mutableListOf<String>()
        var remaining = text
        while (remaining.length > targetChars + 80) {
            var splitAt = -1
            for (i in targetChars downTo (targetChars / 2)) {
                val c = remaining[i]
                if ((c == '.' || c == '!' || c == '?') && i + 1 < remaining.length && remaining[i + 1] == ' ') {
                    splitAt = i + 1
                    break
                }
            }
            if (splitAt < 0) {
                splitAt = remaining.lastIndexOf(' ', targetChars).takeIf { it > 0 } ?: targetChars
            }
            val head = remaining.substring(0, splitAt).trim()
            if (head.isNotEmpty()) out += head
            remaining = remaining.substring(splitAt).trimStart()
        }
        if (remaining.isNotEmpty()) out += remaining
        return out
    }
}
