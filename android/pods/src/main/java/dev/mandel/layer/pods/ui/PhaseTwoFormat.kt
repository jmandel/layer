package dev.mandel.layer.pods.ui

import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeTranscriptUi
import dev.mandel.layer.pods.model.TranscriptGap
import dev.mandel.layer.pods.model.TranscriptLayerReadiness
import dev.mandel.layer.pods.model.TranscriptParagraph
import dev.mandel.layer.pods.model.TranscriptProvenance
import dev.mandel.layer.pods.model.TranscriptStatus
import dev.mandel.layer.pods.model.TranscriptThermalBanner
import dev.mandel.layer.pods.model.TranscriptTimelineItem

/**
 * What the transcript section is doing right now: one honest state per screen (§8).
 * Derived purely from [EpisodeTranscriptUi] so every branch is unit-tested.
 */
enum class TranscriptPhase {
    /** Text is here (publisher or on-device), complete. */
    READY,
    /** Getting the publisher's file (unmeasurable: words only). */
    FETCHING,
    /** The audio is downloading so it can be transcribed (bytes measured). */
    DOWNLOADING_AUDIO,
    /** Waiting behind other transcription work. */
    QUEUED,
    /** On-device recognition running (audio milliseconds measured). */
    RUNNING,
    /** Stopped by the phone getting warm; resumes on its own. */
    THERMAL_PAUSED,
    /** Paused by the user; coverage kept. */
    PAUSED,
    /** Stopped with an error; partial text kept. */
    FAILED,
    /** The publisher ships a transcript we haven't fetched. */
    OFFER_PUBLISHER,
    /** Audio is on the phone and the model is ready. */
    OFFER_ON_DEVICE,
    /** Model ready, audio not downloaded yet. */
    OFFER_DOWNLOAD,
    /** Layer is there but needs this app allowed. */
    ACCESS_REQUIRED,
    /** Layer is there but the English model isn't. */
    MODEL_MISSING,
    /** Layer is fetching the model right now. */
    MODEL_DOWNLOADING,
    /** This phone can't run the model. */
    UNSUPPORTED,
    /** No publisher transcript and no Layer: say so plainly, nothing to install (§11). */
    UNAVAILABLE,
}

fun Fmt.transcriptPhase(t: EpisodeTranscriptUi, audioOnPhone: Boolean): TranscriptPhase {
    val thermalStop = t.thermal == TranscriptThermalBanner.PAUSED || t.thermal == TranscriptThermalBanner.CRITICAL
    return when (t.status) {
        TranscriptStatus.READY -> TranscriptPhase.READY
        TranscriptStatus.FETCHING -> TranscriptPhase.FETCHING
        TranscriptStatus.WAITING_AUDIO -> TranscriptPhase.DOWNLOADING_AUDIO
        TranscriptStatus.QUEUED -> if (thermalStop) TranscriptPhase.THERMAL_PAUSED else TranscriptPhase.QUEUED
        TranscriptStatus.RUNNING -> if (thermalStop) TranscriptPhase.THERMAL_PAUSED else TranscriptPhase.RUNNING
        TranscriptStatus.PAUSED -> TranscriptPhase.PAUSED
        TranscriptStatus.FAILED -> TranscriptPhase.FAILED
        TranscriptStatus.NONE, TranscriptStatus.CANCELLED -> when {
            t.hasPublisherSources -> TranscriptPhase.OFFER_PUBLISHER
            else -> when (t.layerReadiness) {
                TranscriptLayerReadiness.READY -> if (audioOnPhone) TranscriptPhase.OFFER_ON_DEVICE else TranscriptPhase.OFFER_DOWNLOAD
                TranscriptLayerReadiness.ACCESS_REQUIRED -> TranscriptPhase.ACCESS_REQUIRED
                TranscriptLayerReadiness.MODEL_MISSING -> TranscriptPhase.MODEL_MISSING
                TranscriptLayerReadiness.MODEL_DOWNLOADING -> TranscriptPhase.MODEL_DOWNLOADING
                TranscriptLayerReadiness.UNSUPPORTED -> TranscriptPhase.UNSUPPORTED
                TranscriptLayerReadiness.LAYER_MISSING -> TranscriptPhase.UNAVAILABLE
            }
        }
    }
}

/** Short human-readable label for an on-device ASR [modelId], falling back to "Parakeet" for legacy rows. */
fun Fmt.onDeviceModelLabel(modelId: String?): String = when (modelId?.trim()) {
    "parakeet-tdt-0.6b-v3-tpu" -> "Parakeet v3"
    "parakeet-tdt-ctc-110m-en-int8" -> "Parakeet 110M"
    "sense-voice-small-int8" -> "SenseVoice"
    "parakeet-tdt-0.6b-v2-int8" -> "Parakeet 0.6B"
    null, "" -> "Parakeet"
    else -> modelId.trim()
}

/** Where the text came from: "Publisher transcript", "Publisher · Text only", "On-device · Parakeet 110M", etc. */
fun Fmt.transcriptProvenance(t: EpisodeTranscriptUi): String = when (t.provenance) {
    TranscriptProvenance.ON_DEVICE -> "On-device · ${onDeviceModelLabel(t.modelId)}"
    TranscriptProvenance.PUBLISHER -> if (t.timed) "Publisher transcript" else "Publisher · Text only"
    null -> "Transcript"
}

/** Measured recognition progress: "12:30 of 58:10 · 21%", or "12:30 transcribed" when the length is unknown. */
fun Fmt.transcriptCoverage(coveredMs: Long, durationMs: Long?, fraction: Float?): String {
    val dur = durationMs?.takeIf { it > 0L }
    if (dur == null) return if (coveredMs > 0L) "${clock(coveredMs)} transcribed" else "Starting…"
    val f = fraction ?: (coveredMs.toFloat() / dur).coerceIn(0f, 1f)
    return "${clock(coveredMs.coerceAtMost(dur))} of ${clock(dur)} · ${percent(f)}"
}

/** 0..1 from what's measured, or null when it genuinely isn't (no fake bar, §8). */
fun Fmt.transcriptFraction(t: EpisodeTranscriptUi): Float? =
    t.progressFraction ?: t.durationMs?.takeIf { it > 0L }?.let { (t.coveredMs.toFloat() / it).coerceIn(0f, 1f) }

/**
 * Measured time left, only as precise as an estimate deserves: "Finishing…" at zero, "<10 sec left",
 * "~45 sec left" (nearest 5 s), "~2 min left" (nearest minute), "~1 h 5 min left" (nearest 5 min).
 * Rounding carries into the next unit, so it never says "60 sec" or "60 min".
 */
fun Fmt.eta(ms: Long): String {
    if (ms <= 0L) return "Finishing…"
    if (ms < 10_000L) return "<10 sec left"
    val sec = nearest(ms, 5_000L) / 1_000L
    if (sec < 60L) return "~$sec sec left"
    val min = nearest(ms, 60_000L) / 60_000L
    return "~${words(if (min < 60L) min * 60_000L else nearest(ms, 300_000L))} left"
}

private fun nearest(ms: Long, step: Long): Long = (ms + step / 2) / step * step

/**
 * The line under the bar while recognition runs: time left, and why it's slow when the phone is warm.
 * The detail line above says how far; this one says how long, so they never repeat each other (§8).
 * Null when the length is unknown: no estimate is coming, so none is promised.
 */
fun Fmt.transcriptRunningNote(t: EpisodeTranscriptUi): String? {
    val left = t.estimatedRemainingMs?.let { eta(it) }
        ?: "Estimating time left…".takeIf { (t.durationMs ?: 0L) > 0L }
    val slow = "Going slower to stay cool".takeIf { t.thermal == TranscriptThermalBanner.REDUCED }
    // Without a measured number the reason matters more than the wait, so it stands alone.
    return if (slow != null && t.estimatedRemainingMs == null) slow
    else listOfNotNull(left, slow).joinToString(" · ").ifEmpty { null }
}

/** Audio fetched so it can be transcribed: "23 MB of 54 MB · 42%", or "23 MB downloaded" when the size is unknown. */
fun Fmt.audioDownload(downloaded: Long, total: Long, fraction: Float?): String = when {
    total > 0L && downloaded > 0L ->
        "${bytes(downloaded)} of ${bytes(total)} · ${percent(fraction ?: (downloaded.toFloat() / total).coerceIn(0f, 1f))}"
    total > 0L -> "Starting · ${bytes(total)}"
    downloaded > 0L -> "${bytes(downloaded)} downloaded"
    else -> "Starting download…"
}

/** "English transcription · about 663 MB" (the model's honest size, or no number at all). */
fun Fmt.modelSize(bytes: Long?): String =
    if (bytes != null && bytes > 0L) "English transcription · about ${bytes(bytes)}" else "English transcription"

/** "Not transcribed yet · 12:30–18:45". */
fun Fmt.gapLabel(g: TranscriptGap): String = "Not transcribed yet · ${clock(g.displayStartMs)}–${clock(g.displayEndMs)}"

/** "Queued · 2 episodes ahead". */
fun Fmt.queued(ahead: Int?): String = when {
    ahead == null || ahead <= 0 -> "Queued · starting soon"
    ahead == 1 -> "Queued · 1 episode ahead"
    else -> "Queued · ${count(ahead)} episodes ahead"
}

private val RAW_ERROR = Regex(
    "(Exception|Error:|java\\.|kotlin\\.|android\\.|\\bat [a-z]+\\.|Throwable|START_TAG|END_TAG|CLEARTEXT|ECONN|errno|HTTP [45]\\d\\d|\\{|\\})",
)

/** Calm words for a stored transcript or taste error; raw exception text never reaches the screen (§6). */
fun Fmt.calmError(raw: String?, fallback: String): String {
    val s = raw?.trim().orEmpty()
    if (s.isEmpty()) return fallback
    if (RAW_ERROR.containsMatchIn(s) || s.length > 180) return fallback
    return s
}

fun Fmt.transcriptError(raw: String?): String =
    calmError(raw, "Transcription stopped unexpectedly. What's already transcribed is kept.")

/** The auto-transcribe setting's quiet second line. */
fun Fmt.autoTranscribeHint(on: Boolean, blockedReason: String?): String = when {
    on && !blockedReason.isNullOrBlank() ->
        calmError(blockedReason, "Waiting for on-device transcription to be ready. Publisher transcripts still arrive.")
    else -> "Prepare transcripts for recent downloads overnight. Audio stays on this phone."
}

/** Which of a paragraph's raw/programme times a quote of [text] inside it spans. */
data class QuoteSpan(val startMs: Long?, val endMs: Long?, val displayMs: Long?)

fun Fmt.quoteSpan(p: TranscriptParagraph, text: String): QuoteSpan {
    val needle = text.trim()
    val at = if (needle.isEmpty()) -1 else p.text.indexOf(needle)
    if (at < 0) return QuoteSpan(p.rawStartMs, p.rawEndMs, p.displayStartMs)
    val end = at + needle.length
    val cues = p.cues.filter { it.endCharInParagraph > at && it.startCharInParagraph < end }
    if (cues.isEmpty()) return QuoteSpan(p.rawStartMs, p.rawEndMs, p.displayStartMs)
    return QuoteSpan(cues.first().rawStartMs, cues.last().rawEndMs ?: cues.last().rawStartMs, cues.first().displayStartMs)
}

private val WHITESPACE = Regex("\\s+")

private fun String?.oneLine(): String = this?.replace(WHITESPACE, " ")?.trim().orEmpty()

/**
 * The whole transcript as plain text for Notes, a chat or an LLM: episode and show titles, then
 * "[12:34] Speaker: text" paragraphs separated by blank lines. Prefixes appear only when known,
 * and times only when [timed], matching what the reader shows. Parts not transcribed yet are
 * marked in place so a partial copy never reads as complete. Empty when there is no text at all.
 */
fun Fmt.fullTranscript(episodeTitle: String?, showTitle: String?, items: List<TranscriptTimelineItem>, timed: Boolean = true): String {
    var hasText = false
    val blocks = items.mapNotNull { item ->
        when (item) {
            is TranscriptTimelineItem.Gap -> "[${gapLabel(item.gap)}]"
            is TranscriptTimelineItem.Paragraph -> {
                val p = item.paragraph
                val text = p.text.oneLine().ifEmpty { return@mapNotNull null }
                hasText = true
                val stamp = (p.displayStartMs ?: p.rawStartMs)?.takeIf { timed }?.let { "[${clock(it)}] " }.orEmpty()
                val speaker = p.speaker.oneLine().let { if (it.isEmpty()) "" else "$it: " }
                stamp + speaker + text
            }
        }
    }
    if (!hasText) return ""
    val header = listOf(episodeTitle.oneLine(), showTitle.oneLine()).filter { it.isNotEmpty() }.joinToString("\n")
    return (listOf(header).filter { it.isNotEmpty() } + blocks).joinToString("\n\n")
}

/** How many UTF-8 bytes the taste profile takes (the 2,048-byte budget is shared by both sections). */
fun Fmt.utf8Bytes(vararg parts: String): Int = parts.sumOf { it.toByteArray(Charsets.UTF_8).size }

/** "Updated just now", "Updated 3 d ago", "Updated Nov 2", or "Not set up yet". */
fun Fmt.tasteUpdated(at: Long, now: Long): String {
    if (at <= 0L) return "Not set up yet"
    val ago = ago(at, now)
    return when {
        ago == "now" -> "Updated just now"
        ago.endsWith(" min") || ago.endsWith(" h") || ago.endsWith(" d") -> "Updated $ago ago"
        else -> "Updated $ago"
    }
}

/** Filters on a show page, in chip order; statuses combine as OR, Starred and Downloaded narrow (AND). */
enum class EpisodeFilter(val label: String) {
    STARRED("Starred"),
    UNPLAYED("Unplayed"),
    IN_PROGRESS("In progress"),
    PLAYED("Played"),
    DOWNLOADED("Downloaded"),
}

/** Never started (or only sampled), started but unfinished (incl. the last 30 s), or played. */
fun Fmt.statusOf(ep: Episode): EpisodeFilter = when {
    ep.played -> EpisodeFilter.PLAYED
    ep.isInProgress || ep.isNearEnd -> EpisodeFilter.IN_PROGRESS
    else -> EpisodeFilter.UNPLAYED
}

/**
 * Status filters (Unplayed / In progress / Played) widen each other; Starred and Downloaded narrow
 * whatever they chose, so "Unplayed + Downloaded" means unplayed episodes that are on the phone.
 */
fun Fmt.filterEpisodes(episodes: List<Episode>, filters: Set<EpisodeFilter>): List<Episode> {
    if (filters.isEmpty()) return episodes
    val statuses = filters - EpisodeFilter.DOWNLOADED - EpisodeFilter.STARRED
    val downloaded = EpisodeFilter.DOWNLOADED in filters
    return episodes.filter { ep ->
        (EpisodeFilter.STARRED !in filters || ep.starred) && (statuses.isEmpty() || statusOf(ep) in statuses) && (!downloaded || ep.isReadyOffline)
    }
}

/** The quiet active-filter pill: "Starred · Unplayed · 12 episodes". */
fun Fmt.filterSummary(filters: Set<EpisodeFilter>, shown: Int): String =
    (EpisodeFilter.entries.filter { it in filters }.map { it.label } + (if (shown == 1) "1 episode" else "${count(shown)} episodes"))
        .joinToString(" · ")

/** "starred downloaded unplayed or in progress": the filters as words for an empty state. */
fun Fmt.filterPhrase(filters: Set<EpisodeFilter>): String = listOfNotNull(
    "starred".takeIf { EpisodeFilter.STARRED in filters },
    "downloaded".takeIf { EpisodeFilter.DOWNLOADED in filters },
    EpisodeFilter.entries.filter { it != EpisodeFilter.DOWNLOADED && it != EpisodeFilter.STARRED && it in filters }.joinToString(" or ") { it.label.lowercase() }.ifBlank { null },
).joinToString(" ")
