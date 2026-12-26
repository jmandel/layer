package dev.mandel.layer.helm

import kotlin.math.roundToInt

/** Measurements are optional independently. Old automatic trims have neither. */
internal data class CompactionSummary(
    val kind: Kind,
    val beforeTokens: Int?,
    val afterTokens: Int?,
    val beforeBytes: Int?,
    val afterBytes: Int?,
    val windowTokens: Int?,
    val spans: List<Span>,
    val outputs: List<String>,
    val nudge: String?,
    val threshold: Int,
    val tool: ToolRun?,
) {
    enum class Kind(val label: String) {
        Nudge("Context check"),
        AutoTrimmed("Auto-trimmed"),
        Summarized("Summarized"),
        Trimmed("Trimmed"),
        TrimmedAndSummarized("Trimmed & summarized"),
    }

    data class Span(val note: String, val fromSeq: Int?, val toSeq: Int?, val count: Int?)

    val savedTokens = if (beforeTokens != null && afterTokens != null) (beforeTokens - afterTokens).coerceAtLeast(0) else null
    val savedPercent = savedTokens?.let { (100.0 * it / beforeTokens!!).roundToInt().coerceIn(0, 100) }

    /** Shared by visible rows. Built on first use on the summary worker. */
    class Branch(val path: List<Entry>) {
        private val positions by lazy { path.indices.associateBy { path[it].id } }
        fun position(id: String, before: Int) = positions[id]?.takeIf { it < before }
    }

    companion object {
        private val change = Regex("""from about ([0-9,]+) to ([0-9,]+) tokens""")
        private fun Int.known() = takeIf { it > 0 }

        fun from(e: Entry, path: List<Entry>, index: Int) = from(e, Branch(path), index)

        fun from(e: Entry, branch: Branch, index: Int): CompactionSummary? {
            val path = branch.path
            val c = Compaction.of(e) ?: return null
            val kind = when {
                c.nudge != null -> Kind.Nudge
                c.first == 0 -> Kind.AutoTrimmed
                c.trim.isEmpty() -> Kind.Summarized
                c.collapse.isEmpty() -> Kind.Trimmed
                else -> Kind.TrimmedAndSummarized
            }
            // A tool turn can contain other calls. Never borrow a previous compaction's receipt.
            val recent = (index - 1 downTo maxOf(0, index - 5)).map { path[it] }
            val tool = if (c.first == 0 || c.nudge != null) null else recent
                .takeWhile { it.kind != Entry.Kind.COMPACTION }
                .firstNotNullOfOrNull { it.tool?.takeIf { t -> t.name == Compactor.NAME } }
            val receipt = if (c.before.tokens <= 0 || c.size.tokens <= 0)
                tool?.let { change.find(it.output)?.groupValues } else null
            fun parsed(i: Int) = receipt?.get(i)?.replace(",", "")?.toIntOrNull()?.known()
            val before = c.before.tokens.known() ?: parsed(1) ?: if (c.nudge == null)
                recent.firstNotNullOfOrNull(Compaction::of)?.takeIf { it.nudge != null }?.size?.tokens?.known()
            else null

            // Sequence numbers can skip siblings on another branch. Count positions on this path.
            val spans = c.collapse.map { span ->
                val start = branch.position(span.from, index)
                val end = branch.position(span.to, index)
                if (start == null || end == null || end < start) Span(span.note, null, null, null)
                else Span(span.note, path[start].seq, path[end].seq, end - start + 1)
            }
            val outputs = c.trim.map { id ->
                branch.position(id, index)?.let { path[it].tool }?.let(Tools::title) ?: "Unavailable step"
            }
            return CompactionSummary(kind, before, c.size.tokens.known() ?: parsed(2),
                c.before.bytes.known(), c.size.bytes.known(), c.limit.known(), spans, outputs, c.nudge, c.first, tool)
        }
    }
}
