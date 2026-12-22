package dev.mandel.layer.pods.transcript

import dev.mandel.layer.pods.db.TranscriptRepository
import dev.mandel.layer.pods.model.AudioTimeRange
import dev.mandel.layer.pods.model.TranscriptCue
import dev.mandel.layer.pods.model.TranscriptDisplayCue
import dev.mandel.layer.pods.model.TranscriptGap
import dev.mandel.layer.pods.model.TranscriptParagraph
import dev.mandel.layer.pods.model.TranscriptProvenance
import dev.mandel.layer.pods.model.TranscriptTimelineItem
import dev.mandel.layer.pods.playback.AdCutPlan
import java.util.Locale

data class TranscriptTimelineResult(
    val items: List<TranscriptTimelineItem>,
    val paragraphs: List<TranscriptParagraph>,
    val timingReliable: Boolean,
)

data class TranscriptSearchMatch(
    val paragraphIndex: Int,
    val paragraphId: String,
    val startChar: Int,
    val endChar: Int,
)

/**
 * Pure JVM transcript presentation engine:
 * - Maps stored raw-media timestamps across [AdCutPlan] cuts (`rawMs <-> programmeMs`)
 * - Hides cues wholly contained inside active ad cuts and clips intersecting cues cleanly
 * - Groups cues into readable paragraphs (speaker change, >=900ms pause, sentence boundary after
 *   ~200 chars, max 500 chars or 45s) while preserving exact per-cue character offsets
 * - Emits gap markers between non-contiguous partial ASR coverage ranges
 * - Provides O(log N) binary-search active-cue lookup and in-episode text search
 */
object TranscriptTimeline {
    const val PAUSE_BREAK_MS = 900L
    const val SOFT_SENTENCE_BREAK_CHARS = 200
    const val MAX_PARAGRAPH_CHARS = 500
    const val MAX_PARAGRAPH_DURATION_MS = 45_000L
    const val MIN_GAP_MARKER_MS = 5_000L
    private const val MIN_SURVIVING_CLIP_MS = 150L

    fun build(
        cues: List<TranscriptCue>,
        coverage: List<AudioTimeRange> = emptyList(),
        timed: Boolean = true,
        adCutPlan: AdCutPlan = AdCutPlan.EMPTY,
        rawDurationMs: Long? = null,
        provenance: TranscriptProvenance = TranscriptProvenance.ON_DEVICE,
    ): TranscriptTimelineResult {
        if (cues.isEmpty()) {
            val gaps = if (timed && coverage.isNotEmpty()) {
                computeGapItems(coverage, rawDurationMs, adCutPlan)
            } else emptyList()
            return TranscriptTimelineResult(
                items = gaps,
                paragraphs = emptyList(),
                timingReliable = true,
            )
        }

        if (!timed) {
            val paragraphs = cues.mapIndexed { idx, cue ->
                val text = cue.text.trim()
                val displayCue = TranscriptDisplayCue(
                    sortMs = cue.sortMs,
                    ordinal = cue.ordinal,
                    rawStartMs = null,
                    rawEndMs = null,
                    displayStartMs = null,
                    text = text,
                    startCharInParagraph = 0,
                    endCharInParagraph = text.length,
                )
                TranscriptParagraph(
                    id = "u:$idx:${cue.sortMs}:${cue.ordinal}",
                    rawStartMs = null,
                    rawEndMs = null,
                    displayStartMs = null,
                    speaker = cue.speaker,
                    cues = listOf(displayCue),
                    text = text,
                )
            }
            return TranscriptTimelineResult(
                items = paragraphs.map { TranscriptTimelineItem.Paragraph(it) },
                paragraphs = paragraphs,
                timingReliable = false,
            )
        }

        // Publisher DAI drift check: if cues substantially exceed actual enclosure duration,
        // preserve readable text and mark timing unreliable (never silently stretch timestamps).
        val maxCueMs = cues.maxOfOrNull { it.endMs ?: it.startMs ?: 0L } ?: 0L
        val timingReliable = if (provenance == TranscriptProvenance.PUBLISHER && rawDurationMs != null && rawDurationMs > 0L) {
            val tolerance = maxOf(180_000L, (rawDurationMs * 0.25).toLong())
            maxCueMs <= rawDurationMs + tolerance
        } else {
            true
        }

        val effectivePlan = if (timingReliable) adCutPlan else AdCutPlan.EMPTY
        val normalizedCoverage = TranscriptRepository.mergeRanges(coverage, clampEndMs = rawDurationMs)

        // 1. Filter & clip cues against active AdCut spans
        data class MappedCue(
            val cue: TranscriptCue,
            val rawStart: Long,
            val rawEnd: Long,
            val displayStart: Long,
        )

        val mapped = ArrayList<MappedCue>(cues.size)
        for (cue in cues) {
            val rawStart = cue.startMs ?: cue.sortMs
            val rawEnd = (cue.endMs ?: rawStart).coerceAtLeast(rawStart)
            val text = cue.text.trim()
            if (text.isEmpty()) continue

            if (effectivePlan.cuts.isNotEmpty()) {
                if (effectivePlan.isWhollyCut(rawStart, rawEnd)) continue
                if (effectivePlan.intersectsCut(rawStart, rawEnd)) {
                    val clipped = effectivePlan.clipRawInterval(rawStart, rawEnd)
                    val best = clipped.maxByOrNull { it.second - it.first } ?: continue
                    if (rawEnd > rawStart && (best.second - best.first) < MIN_SURVIVING_CLIP_MS) continue
                    mapped += MappedCue(
                        cue = cue.copy(text = text),
                        rawStart = best.first,
                        rawEnd = best.second,
                        displayStart = effectivePlan.rawToProgrammeMs(best.first),
                    )
                    continue
                }
            }

            mapped += MappedCue(
                cue = cue.copy(text = text),
                rawStart = rawStart,
                rawEnd = rawEnd,
                displayStart = effectivePlan.rawToProgrammeMs(rawStart),
            )
        }

        if (mapped.isEmpty()) {
            val gaps = computeGapItems(normalizedCoverage, rawDurationMs, effectivePlan)
            return TranscriptTimelineResult(items = gaps, paragraphs = emptyList(), timingReliable = timingReliable)
        }

        // Re-sort by clipped rawStart so ad-cut clipping can never invert monotonicity
        // required by findActiveCue() binary search and gap interleaving.
        mapped.sortWith(compareBy<MappedCue>({ it.rawStart }, { it.cue.sortMs }, { it.cue.ordinal }))

        // 2. Group mapped cues into paragraphs
        val paragraphs = mutableListOf<TranscriptParagraph>()
        val current = mutableListOf<MappedCue>()
        var currentTextLen = 0

        fun flushParagraph() {
            if (current.isEmpty()) return
            val sb = StringBuilder()
            val displayCues = ArrayList<TranscriptDisplayCue>(current.size)
            for (mc in current) {
                if (sb.isNotEmpty()) sb.append(' ')
                val startChar = sb.length
                sb.append(mc.cue.text)
                val endChar = sb.length
                displayCues += TranscriptDisplayCue(
                    sortMs = mc.cue.sortMs,
                    ordinal = mc.cue.ordinal,
                    rawStartMs = mc.rawStart,
                    rawEndMs = mc.rawEnd,
                    displayStartMs = mc.displayStart,
                    text = mc.cue.text,
                    startCharInParagraph = startChar,
                    endCharInParagraph = endChar,
                )
            }
            val first = current.first()
            val last = current.last()
            paragraphs += TranscriptParagraph(
                id = "${first.cue.sortMs}:${first.cue.ordinal}",
                rawStartMs = first.rawStart,
                rawEndMs = maxOf(first.rawStart, last.rawEnd),
                displayStartMs = first.displayStart,
                speaker = first.cue.speaker,
                cues = displayCues,
                text = sb.toString(),
            )
            current.clear()
            currentTextLen = 0
        }

        for (mc in mapped) {
            if (current.isNotEmpty()) {
                val first = current.first()
                val prev = current.last()
                val speakerChanged = mc.cue.speaker != prev.cue.speaker
                val pauseMs = (mc.rawStart - prev.rawEnd).coerceAtLeast(0L)
                val pauseBreak = pauseMs >= PAUSE_BREAK_MS
                val crossesUncoveredGap = normalizedCoverage.size > 1 &&
                    hasUncoveredGapBetween(normalizedCoverage, prev.rawEnd, mc.rawStart)
                val projectedChars = currentTextLen + 1 + mc.cue.text.length
                val projectedDuration = (mc.rawEnd - first.rawStart).coerceAtLeast(0L)
                val sentenceBreak = currentTextLen >= SOFT_SENTENCE_BREAK_CHARS && endsSentence(prev.cue.text)
                val hardLimitBreak = projectedChars > MAX_PARAGRAPH_CHARS || projectedDuration > MAX_PARAGRAPH_DURATION_MS

                if (speakerChanged || pauseBreak || crossesUncoveredGap || sentenceBreak || hardLimitBreak) {
                    flushParagraph()
                }
            }
            if (current.isNotEmpty()) currentTextLen += 1
            current += mc
            currentTextLen += mc.cue.text.length
        }
        flushParagraph()

        // 3. Interleave gap markers from uncovered coverage ranges
        val gapItems = computeGaps(normalizedCoverage, rawDurationMs, effectivePlan)
        if (gapItems.isEmpty()) {
            return TranscriptTimelineResult(
                items = paragraphs.map { TranscriptTimelineItem.Paragraph(it) },
                paragraphs = paragraphs,
                timingReliable = timingReliable,
            )
        }

        val items = ArrayList<TranscriptTimelineItem>(paragraphs.size + gapItems.size)
        var gapIdx = 0
        for (p in paragraphs) {
            val pStart = p.rawStartMs ?: 0L
            while (gapIdx < gapItems.size && gapItems[gapIdx].rawEndMs <= pStart) {
                items += TranscriptTimelineItem.Gap(gapItems[gapIdx])
                gapIdx++
            }
            items += TranscriptTimelineItem.Paragraph(p)
        }
        while (gapIdx < gapItems.size) {
            items += TranscriptTimelineItem.Gap(gapItems[gapIdx])
            gapIdx++
        }

        return TranscriptTimelineResult(
            items = items,
            paragraphs = paragraphs,
            timingReliable = timingReliable,
        )
    }

    /**
     * Binary search for the active cue at [rawPositionMs].
     * Returns `(paragraphIndex, cueIndex)` or `null` when untimed or outside covered cues.
     */
    fun findActiveCue(
        paragraphs: List<TranscriptParagraph>,
        rawPositionMs: Long,
    ): Pair<Int, Int>? {
        if (paragraphs.isEmpty() || rawPositionMs < 0L) return null
        // Binary search paragraphs by rawStartMs
        var lo = 0
        var hi = paragraphs.lastIndex
        var candidateP = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val start = paragraphs[mid].rawStartMs ?: return null
            if (start <= rawPositionMs) {
                candidateP = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (candidateP < 0) return null
        val p = paragraphs[candidateP]
        val pEnd = p.rawEndMs ?: p.rawStartMs ?: return null
        // Avoid falsely highlighting an earlier paragraph across a long silence or uncovered gap (>5s past end)
        if (rawPositionMs > pEnd + MIN_GAP_MARKER_MS) return null

        val cues = p.cues
        var cLo = 0
        var cHi = cues.lastIndex
        var candidateC = 0
        while (cLo <= cHi) {
            val mid = (cLo + cHi) ushr 1
            val s = cues[mid].rawStartMs ?: return candidateP to 0
            if (s <= rawPositionMs) {
                candidateC = mid
                cLo = mid + 1
            } else {
                cHi = mid - 1
            }
        }
        return candidateP to candidateC
    }

    /** Maps a tapped raw cue timestamp to the programme seek position (next playable boundary if in a cut). */
    fun seekProgrammeMsForRaw(rawMs: Long, adCutPlan: AdCutPlan): Long =
        adCutPlan.rawToProgrammeMs(rawMs.coerceAtLeast(0L))

    /** Case- and whitespace-normalized search across all committed paragraphs. */
    fun searchParagraphs(
        paragraphs: List<TranscriptParagraph>,
        rawQuery: String,
    ): List<TranscriptSearchMatch> {
        val needle = rawQuery.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)
        if (needle.isEmpty() || paragraphs.isEmpty()) return emptyList()
        val out = mutableListOf<TranscriptSearchMatch>()
        for ((pIdx, p) in paragraphs.withIndex()) {
            val hay = p.text.lowercase(Locale.ROOT)
            var from = 0
            while (from < hay.length) {
                val hit = hay.indexOf(needle, startIndex = from)
                if (hit < 0) break
                out += TranscriptSearchMatch(
                    paragraphIndex = pIdx,
                    paragraphId = p.id,
                    startChar = hit,
                    endChar = hit + needle.length,
                )
                from = hit + needle.length
            }
        }
        return out
    }

    /** Formats a quote for 1-tap "Copy quote" (never appends private signed enclosure URLs). */
    fun formatQuoteForClipboard(
        body: String,
        showTitle: String,
        episodeTitle: String,
        displayMs: Long?,
        canonicalEpisodeUrl: String? = null,
    ): String = buildString {
        append("“").append(body.trim()).append("”\n\n— ")
        append(showTitle.trim().ifEmpty { "Podcast" })
        if (episodeTitle.isNotBlank()) {
            append(", “").append(episodeTitle.trim()).append("”")
        }
        if (displayMs != null && displayMs >= 0L) {
            append(", ").append(formatTimestamp(displayMs))
        }
        val safeUrl = canonicalEpisodeUrl?.trim()?.takeIf {
            (it.startsWith("https://") || it.startsWith("http://")) && !it.contains('?')
        }
        if (safeUrl != null) {
            append('\n').append(safeUrl)
        }
    }

    fun formatTimestamp(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L) / 1000L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%d:%02d", m, s)
        }
    }

    private fun computeGapItems(
        coverage: List<AudioTimeRange>,
        rawDurationMs: Long?,
        adCutPlan: AdCutPlan,
    ): List<TranscriptTimelineItem> =
        computeGaps(coverage, rawDurationMs, adCutPlan).map { TranscriptTimelineItem.Gap(it) }

    internal fun computeGaps(
        coverage: List<AudioTimeRange>,
        rawDurationMs: Long?,
        adCutPlan: AdCutPlan,
    ): List<TranscriptGap> {
        if (coverage.isEmpty()) return emptyList()
        val sorted = TranscriptRepository.mergeRanges(coverage, clampEndMs = rawDurationMs)
        if (sorted.isEmpty()) return emptyList()
        val gaps = mutableListOf<TranscriptGap>()

        // Leading uncovered gap
        if (sorted.first().startMs >= MIN_GAP_MARKER_MS) {
            gaps += makeGap(0L, sorted.first().startMs, adCutPlan)
        }
        // Internal gaps between non-contiguous ranges
        for (i in 0 until sorted.lastIndex) {
            val gapStart = sorted[i].endMs
            val gapEnd = sorted[i + 1].startMs
            if (gapEnd - gapStart >= MIN_GAP_MARKER_MS) {
                gaps += makeGap(gapStart, gapEnd, adCutPlan)
            }
        }
        // Trailing uncovered gap when duration is known
        if (rawDurationMs != null && rawDurationMs > 0L) {
            val tailStart = sorted.last().endMs
            if (rawDurationMs - tailStart >= MIN_GAP_MARKER_MS) {
                gaps += makeGap(tailStart, rawDurationMs, adCutPlan)
            }
        }
        return gaps
    }

    private fun makeGap(rawStart: Long, rawEnd: Long, plan: AdCutPlan): TranscriptGap =
        TranscriptGap(
            rawStartMs = rawStart,
            rawEndMs = rawEnd,
            displayStartMs = plan.rawToProgrammeMs(rawStart),
            displayEndMs = plan.rawToProgrammeMs(rawEnd),
        )

    private fun hasUncoveredGapBetween(
        sortedCoverage: List<AudioTimeRange>,
        fromMs: Long,
        toMs: Long,
    ): Boolean {
        if (toMs - fromMs < MIN_GAP_MARKER_MS) return false
        for (i in 0 until sortedCoverage.lastIndex) {
            val gStart = sortedCoverage[i].endMs
            val gEnd = sortedCoverage[i + 1].startMs
            if (gEnd - gStart >= MIN_GAP_MARKER_MS && gStart >= fromMs && gEnd <= toMs) {
                return true
            }
        }
        return false
    }

    private fun endsSentence(text: String): Boolean {
        val t = text.trimEnd()
        if (t.isEmpty()) return false
        val last = t.last()
        if (last == '.' || last == '!' || last == '?' || last == '…') return true
        if ((last == '"' || last == '”' || last == '\'' || last == '’' || last == ')') && t.length >= 2) {
            val prev = t[t.length - 2]
            return prev == '.' || prev == '!' || prev == '?'
        }
        return false
    }
}
