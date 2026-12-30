package dev.mandel.layer.helm

import dev.mandel.layer.helm.call.*
import java.util.Locale
import kotlin.math.abs
import org.json.JSONObject

internal typealias CallSpineDrag = SpineDrag

internal fun elapsed(ms: Long) = "${ms / 60_000}:${(ms / 1000 % 60).toString().padStart(2, '0')}"
internal fun runDuration(ms: Long, estimated: Boolean = false) =
    (if (estimated) "~" else "") + String.format(Locale.ROOT, "%.1fs", ms / 1000.0)

internal enum class GapKind {
    CRISP, PAUSE, AWKWARD, DEAD_AIR, LOOKUP, LOOKUP_DEAD_AIR;
    val dead get() = this == DEAD_AIR || this == LOOKUP_DEAD_AIR
    val lookup get() = this == LOOKUP || this == LOOKUP_DEAD_AIR
}

internal enum class CallRole(val label: String) {
    REMOTE("Remote"), AGENT("Agent"), DTMF("Keypad"), ASK("Asked Helm"), ANSWER("Helm answered"),
    CANCELLED("Lookup cancelled"),
    NOTE("Note from Helm"), WHISPER("Your note"), SYSTEM("System"), TOOL("Tool");
    val audible get() = this == REMOTE || this == AGENT || this == DTMF
}

internal sealed interface CallRow {
    val key: String
    val startMs: Long
    val endMs: Long
    val estimated: Boolean
    val label: String
    val duration get() = runDuration(endMs - startMs, estimated)

    data class Entry(
        val entry: TranscriptEntry, val role: CallRole, override val startMs: Long, override val endMs: Long,
        override val estimated: Boolean, val requestId: String?,
    ) : CallRow {
        override val key get() = entry.utteranceId
        override val label get() = role.label
    }

    data class Gap(
        override val key: String, override val startMs: Long, override val endMs: Long,
        override val estimated: Boolean, val kind: GapKind, val waitingFor: String,
        /** Nobody has spoken since, and the call is still on. */
        val open: Boolean = false,
    ) : CallRow {
        override val label get() = when (kind) {
            GapKind.LOOKUP_DEAD_AIR -> "Lookup dead air"
            GapKind.DEAD_AIR -> "Dead air"
            GapKind.LOOKUP -> "Lookup pause"
            else -> "Pause"
        }
    }

    data class DeadAir(val gap: Gap) : CallRow by gap
}

internal data class CallStop(val itemIndex: Int, val row: CallRow) {
    val supervision get() = row is CallRow.Entry && when (row.role) {
        CallRole.ASK, CallRole.ANSWER, CallRole.CANCELLED, CallRole.NOTE, CallRole.WHISPER -> true
        else -> false
    }
    val dead get() = row is CallRow.DeadAir
}

internal data class CallReadout(val position: String, val time: String, val active: String, val supervision: Int, val deadAir: Int)

private fun TranscriptEntry.normalize(start: Long, end: Long): CallRow.Entry {
    val meta = metaJson?.let { runCatching { JSONObject(it) }.getOrNull() }
    val kind = meta?.optString("kind")
    val role = when (speaker) {
        TranscriptSpeaker.REMOTE -> CallRole.REMOTE
        TranscriptSpeaker.AGENT -> CallRole.AGENT
        TranscriptSpeaker.OWNER -> CallRole.WHISPER
        TranscriptSpeaker.SYSTEM -> if (text.startsWith("Error:") || text.startsWith("Voice agent disconnected"))
            CallRole.SYSTEM else CallRole.NOTE
        TranscriptSpeaker.TOOL -> when {
            kind == "lookup_cancelled" -> CallRole.CANCELLED
            text.startsWith("DTMF ") -> CallRole.DTMF
            kind == "ask_helm" || text.startsWith("ask_helm:") || text.startsWith("ASK_HELM ") -> CallRole.ASK
            kind == "supervisor_answer" || text.startsWith("Supervisor answer:") -> CallRole.ANSWER
            else -> CallRole.TOOL
        }
    }
    val from = meta?.optLong("startMs", -1) ?: -1
    val until = meta?.optLong("endMs", -1) ?: -1
    val at = (if (from >= 0) from else atMs).coerceIn(start, end)
    val estimated = from < 0 || until < at
    // Old transcripts have only a start. Estimate speech at about 15 characters/s.
    val fallback = when {
        !role.audible -> 0L
        role == CallRole.DTMF -> 200L
        else -> meta?.optLong("playedMs", -1)?.takeIf { it >= 0 } ?: (text.length * 67L).coerceAtLeast(400)
    }
    val finish = when {
        role == CallRole.REMOTE && until >= at -> until
        status == TranscriptStatus.PARTIAL -> end
        until >= at -> until
        else -> at + fallback
    }
    return CallRow.Entry(this, role, at, finish.coerceIn(at, end), estimated,
        meta?.optString("requestId")?.takeIf { it.isNotBlank() })
}

internal class CallSpine(
    entries: List<TranscriptEntry>, summary: CallSummary, nowMs: Long, remoteSpeakingStartMs: Long? = null,
) : SpineIndex {
    val start = summary.startedAt
    private val end = (summary.endedAt ?: if (summary.ongoing) nowMs else start).coerceAtLeast(start)
    val total = end - start
    val live = summary.ongoing
    val railTotalMs = when {
        !live -> total
        total <= 60_000L -> 60_000L
        total <= 120_000L -> 120_000L
        total <= 300_000L -> 300_000L
        total <= 600_000L -> 600_000L
        else -> total
    }
    private val baseRows = entries.map { it.normalize(start, end) }.sortedBy { it.startMs }
    val rows: List<CallRow.Entry> = if (summary.ongoing && remoteSpeakingStartMs != null &&
        baseRows.none { it.role == CallRole.REMOTE && it.startMs >= remoteSpeakingStartMs - 200L }
    ) {
        val at = remoteSpeakingStartMs.coerceIn(start, end)
        val speaking = TranscriptEntry("live-remote-$at", 0, TranscriptSpeaker.REMOTE, "Speaking…",
            TranscriptStatus.PARTIAL, at)
        (baseRows + CallRow.Entry(speaking, CallRole.REMOTE, at, end, estimated = false, requestId = null))
            .sortedBy { it.startMs }
    } else baseRows
    val answers = buildMap<String, CallRow.Entry> {
        val pending = mutableListOf<CallRow.Entry>()
        for (row in rows) when (row.role) {
            CallRole.ASK -> pending += row
            CallRole.ANSWER, CallRole.CANCELLED -> {
                val ask = pending.firstOrNull { row.requestId != null && it.requestId == row.requestId }
                    ?: pending.firstOrNull { row.role == CallRole.ANSWER && (row.requestId == null || it.requestId == null) }
                    ?: continue
                put(ask.key, row)
                pending.remove(ask)
            }
            else -> Unit
        }
    }

    val gaps = buildList {
        val asks = rows.filter { it.role == CallRole.ASK }
        fun gap(after: CallRow.Entry, before: CallRow.Entry?) {
            val a = after.endMs
            val b = before?.startMs ?: end
            if (b <= a) return
            val length = b - a
            val lookup = asks.firstOrNull { it.startMs < b && (answers[it.key]?.startMs ?: end) >= b }
            val kind = when {
                lookup != null -> if (b - maxOf(a, lookup.startMs) >= 15_000) GapKind.LOOKUP_DEAD_AIR else GapKind.LOOKUP
                length >= 10_000 -> GapKind.DEAD_AIR
                length >= 4_000 -> GapKind.AWKWARD
                length >= 2_000 -> GapKind.PAUSE
                else -> GapKind.CRISP
            }
            add(CallRow.Gap("gap:${after.key}", a, b, after.estimated || before?.estimated == true, kind,
                if (after.role == CallRole.REMOTE) "Agent's turn" else "Remote's turn",
                open = before == null && summary.ongoing))
        }
        // Keep the furthest audible end across overlapping utterances and barge-ins.
        var last: CallRow.Entry? = null
        for (row in rows) if (row.role.audible) {
            if (last != null) gap(last, row)
            if (last == null || row.endMs >= last.endMs) last = row
        }
        if (last != null && (summary.ongoing || summary.endedAt != null)) gap(last, null)
    }

    val items: List<CallRow> = (rows + gaps.mapNotNull {
        when {
            it.kind.dead -> CallRow.DeadAir(it)
            it.kind.lookup || it.endMs - it.startMs >= 1200 -> it
            else -> null
        }
    }).sortedBy { it.startMs }
    val stops = items.mapIndexedNotNull { i, row -> if (row is CallRow.Gap) null else CallStop(i, row) }
    override val size get() = stops.size
    override val magnets = stops.indices.filter { stops[it].dead || stops[it].supervision }
    override fun entryAt(turn: Int) = stops[turn].itemIndex
    override fun turnAt(entry: Int): Int {
        val i = stops.binarySearchBy(entry) { it.itemIndex }
        return if (i >= 0) i else (-i - 2).coerceAtLeast(0)
    }
    override fun contextChange(from: Int, to: Int) = from != to && stops[to].dead
    fun fraction(ms: Long) = (ms - start).toFloat() / railTotalMs.coerceAtLeast(1)

    fun masthead(stopIndex: Int): CallReadout {
        val row = stops[stopIndex].row
        return CallReadout("${stopIndex + 1} / $size", "${elapsed(row.startMs - start)} / ${elapsed(total)}",
            "${row.label} · ${row.duration}", stops.count { it.supervision }, stops.count { it.dead })
    }

    fun labels(heightDp: Float, minGapDp: Float = 20f): List<SpineLabel> {
        val labels = mutableListOf<SpineLabel>()
        fun place(at: Long, dead: Boolean) {
            val y = heightDp * fraction(at)
            if (labels.none { abs(it.y - y) < minGapDp }) {
                labels += SpineLabel(y, (if (dead) "Dead air · " else "") + elapsed(at - start), dead)
            }
        }
        gaps.filter { it.kind.dead }.forEach { place(it.startMs, true) }
        for (tick in 0L..total step 30_000L) place(start + tick, false)
        return labels.sortedBy { it.y }
    }
}
