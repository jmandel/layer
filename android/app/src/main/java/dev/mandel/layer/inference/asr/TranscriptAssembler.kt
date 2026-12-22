package dev.mandel.layer.inference.asr

import dev.mandel.layer.client.inference.TranscriptSegment
import kotlin.math.abs
import kotlin.math.roundToLong

data class TimedToken(
    val text: String,
    val startSec: Float,
    val durationSec: Float = 0f,
)

data class TimedWord(
    val text: String,
    val startMs: Long,
    val endMs: Long,
)

/**
 * Pure Kotlin assembler converting Parakeet TDT token/timestamp streams into clean sentence/clause
 * [TranscriptSegment]s and reconciling forced-split window overlaps without duplicating words.
 */
object TranscriptAssembler {
    private const val SENTENCEPIECE_SPACE = '\u2581'
    private const val PAUSE_SPLIT_MS = 800L
    private const val MIN_SENTENCE_SPLIT_CHARS = 24
    private const val MIN_SENTENCE_SPLIT_MS = 2_500L
    private const val MAX_SEGMENT_CHARS = 180
    private const val MAX_SEGMENT_DURATION_MS = 12_000L

    /**
     * Converts raw SentencePiece [tokens] (with offsets relative to [chunkStartMs]) into timed words
     * in absolute raw-media milliseconds.
     */
    fun tokensToWords(
        tokens: List<TimedToken>,
        chunkStartMs: Long,
        chunkEndMs: Long,
    ): List<TimedWord> {
        if (tokens.isEmpty()) return emptyList()
        val words = ArrayList<TimedWord>()
        val curText = StringBuilder()
        var curStartMs = -1L
        var curEndMs = -1L

        fun flushWord() {
            val cleaned = curText.toString().trim()
            if (cleaned.isNotEmpty() && curStartMs >= 0L) {
                val s = curStartMs.coerceIn(chunkStartMs, chunkEndMs)
                val e = curEndMs.coerceIn(s, chunkEndMs)
                words += TimedWord(text = cleaned, startMs = s, endMs = e)
            }
            curText.setLength(0)
            curStartMs = -1L
            curEndMs = -1L
        }

        for (i in tokens.indices) {
            val tok = tokens[i]
            val raw = tok.text
            if (raw.isEmpty()) continue
            val isWordStart = raw.startsWith(SENTENCEPIECE_SPACE) || raw.startsWith(' ')
            val piece = raw.replace(SENTENCEPIECE_SPACE, ' ').trim()
            if (piece.isEmpty()) continue

            val tokStartMs = chunkStartMs + (tok.startSec * 1000.0).roundToLong().coerceAtLeast(0L)
            val nextStartMs = tokens.getOrNull(i + 1)?.let {
                chunkStartMs + (it.startSec * 1000.0).roundToLong().coerceAtLeast(0L)
            }
            val estDurMs = when {
                tok.durationSec > 0f -> (tok.durationSec * 1000.0).roundToLong().coerceAtLeast(20L)
                nextStartMs != null && nextStartMs > tokStartMs -> (nextStartMs - tokStartMs).coerceAtMost(600L)
                else -> 120L
            }
            val tokEndMs = (tokStartMs + estDurMs).coerceAtLeast(tokStartMs)

            if (isWordStart && curText.isNotEmpty()) {
                flushWord()
            }
            if (curText.isEmpty()) {
                curStartMs = tokStartMs
            }
            curText.append(piece)
            curEndMs = maxOf(curEndMs, tokEndMs)
        }
        flushWord()
        return words
    }

    /**
     * Reconciles two adjacent forced-split word sequences that share an overlapping audio region
     * `[overlapStartMs, overlapEndMs]` so every spoken word belongs to exactly one sequence.
     */
    fun reconcileOverlap(
        previous: List<TimedWord>,
        next: List<TimedWord>,
        overlapStartMs: Long,
        overlapEndMs: Long,
    ): Pair<List<TimedWord>, List<TimedWord>> {
        if (previous.isEmpty() || next.isEmpty()) return previous to next

        val marginMs = 350L
        val prevOverlapIndices = previous.indices.filter { previous[it].endMs >= overlapStartMs - marginMs }
        val nextOverlapIndices = next.indices.filter { next[it].startMs <= overlapEndMs + marginMs }

        if (prevOverlapIndices.isEmpty() || nextOverlapIndices.isEmpty()) {
            return previous to next
        }

        val prevNorm = previous.map { normalizeWord(it.text) }
        val nextNorm = next.map { normalizeWord(it.text) }

        var bestLen = 0
        var bestPrevIdx = -1
        var bestNextIdx = -1
        var bestTimeDist = Long.MAX_VALUE

        for (pi in prevOverlapIndices) {
            if (prevNorm[pi].isEmpty()) continue
            for (ni in nextOverlapIndices) {
                if (prevNorm[pi] != nextNorm[ni]) continue
                val timeDist = abs(previous[pi].startMs - next[ni].startMs)
                if (timeDist > 1_200L) continue

                var len = 0
                while (pi + len < previous.size &&
                    ni + len < next.size &&
                    prevNorm[pi + len].isNotEmpty() &&
                    prevNorm[pi + len] == nextNorm[ni + len]
                ) {
                    len++
                }
                if (len > bestLen || (len == bestLen && len > 0 && timeDist < bestTimeDist)) {
                    bestLen = len
                    bestPrevIdx = pi
                    bestNextIdx = ni
                    bestTimeDist = timeDist
                }
            }
        }

        if (bestLen >= 2 || (bestLen == 1 && bestTimeDist <= 500L)) {
            val trimmedPrev = previous.subList(0, bestPrevIdx)
            val trimmedNext = next.subList(bestNextIdx, next.size)
            return trimmedPrev to trimmedNext
        }

        // Fallback when acoustic boundary differs lexically: split deterministically at overlap midpoint.
        val midMs = (overlapStartMs + overlapEndMs) / 2L
        val trimmedPrev = previous.filter { (it.startMs + it.endMs) / 2L < midMs }
        val trimmedNext = next.filter { (it.startMs + it.endMs) / 2L >= midMs }
        return trimmedPrev to trimmedNext
    }

    /**
     * Groups timed words into readable sentence/clause [TranscriptSegment]s within `[rangeStartMs, rangeEndMs]`.
     */
    fun wordsToSegments(
        words: List<TimedWord>,
        rangeStartMs: Long,
        rangeEndMs: Long,
    ): List<TranscriptSegment> {
        if (words.isEmpty()) return emptyList()
        val out = ArrayList<TranscriptSegment>()
        val buf = ArrayList<TimedWord>()
        var charLen = 0

        fun flush() {
            if (buf.isEmpty()) return
            val text = joinWords(buf)
            if (text.isNotEmpty()) {
                val maxStart = if (rangeEndMs > rangeStartMs) rangeEndMs - 1L else rangeStartMs
                val start = buf.first().startMs.coerceIn(rangeStartMs, maxStart)
                val end = buf.last().endMs.coerceIn(start, rangeEndMs)
                out += TranscriptSegment(startMs = start, endMs = end, text = text)
            }
            buf.clear()
            charLen = 0
        }

        for (i in words.indices) {
            val w = words[i]
            if (buf.isNotEmpty()) {
                val prev = buf.last()
                val pauseMs = w.startMs - prev.endMs
                val curDurMs = prev.endMs - buf.first().startMs
                val prevEndsSentence = endsSentence(prev.text)
                val shouldSplit = when {
                    pauseMs >= PAUSE_SPLIT_MS -> true
                    prevEndsSentence && (charLen >= MIN_SENTENCE_SPLIT_CHARS || curDurMs >= MIN_SENTENCE_SPLIT_MS || pauseMs >= 350L) -> true
                    charLen + w.text.length + 1 > MAX_SEGMENT_CHARS -> true
                    (w.endMs - buf.first().startMs) > MAX_SEGMENT_DURATION_MS && buf.size >= 4 -> true
                    else -> false
                }
                if (shouldSplit) {
                    flush()
                }
            }
            buf += w
            charLen += w.text.length + 1
        }
        flush()
        return out
    }

    /**
     * Convenience entry point for assembling a single recognized speech chunk into [TranscriptSegment]s,
     * falling back cleanly to [fallbackText] if token timestamps were absent.
     */
    fun assemble(
        tokens: List<TimedToken>,
        fallbackText: String,
        chunkStartMs: Long,
        chunkEndMs: Long,
    ): List<TranscriptSegment> {
        val safeEnd = chunkEndMs.coerceAtLeast(chunkStartMs)
        val words = tokensToWords(tokens, chunkStartMs, safeEnd)
        if (words.isNotEmpty()) {
            return wordsToSegments(words, chunkStartMs, safeEnd)
        }
        val cleaned = fallbackText.trim().replace(Regex("\\s+"), " ")
        if (cleaned.isEmpty()) return emptyList()
        return listOf(TranscriptSegment(startMs = chunkStartMs, endMs = safeEnd, text = cleaned))
    }

    private fun joinWords(words: List<TimedWord>): String {
        val sb = StringBuilder()
        for (w in words) {
            val t = w.text.trim()
            if (t.isEmpty()) continue
            if (sb.isNotEmpty() && !isClosingPunctuationOnly(t) && !shouldOmitSpaceBetween(sb.last(), t.first())) {
                sb.append(' ')
            }
            sb.append(t)
        }
        return sb.toString().trim()
    }

    private fun shouldOmitSpaceBetween(prevChar: Char, nextChar: Char): Boolean =
        isCjkNoSpaceChar(prevChar) && isCjkNoSpaceChar(nextChar)

    private fun isCjkNoSpaceChar(c: Char): Boolean {
        val block = Character.UnicodeBlock.of(c) ?: return false
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
            block == Character.UnicodeBlock.HIRAGANA ||
            block == Character.UnicodeBlock.KATAKANA ||
            block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
            block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
    }

    private fun isClosingPunctuationOnly(token: String): Boolean =
        token.all { it in ".,!?;:)]}\"’”'，。！？；：、）】》」』" }

    private fun endsSentence(word: String): Boolean {
        val trimmed = word.trimEnd('"', '\'', ')', ']', '”', '’', '）', '】', '」', '』')
        return trimmed.endsWith('.') ||
            trimmed.endsWith('?') ||
            trimmed.endsWith('!') ||
            trimmed.endsWith('。') ||
            trimmed.endsWith('？') ||
            trimmed.endsWith('！')
    }

    private fun normalizeWord(word: String): String =
        word.lowercase().filter { it.isLetterOrDigit() || it == '\'' }
}
