package dev.mandel.layer.helm

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.roundToInt

internal class SpineTurn(val start: Int, val at: Long, val day: LocalDate, val era: Int, val eraStart: Boolean) {
    var tools = 0
        private set
    var errors = 0
        private set
    var routine: String? = null
        private set

    fun include(entry: Entry) {
        if (entry.kind == Entry.Kind.TOOL) {
            tools++
            if (entry.tool?.state == ToolRun.State.FAILED) errors++
        }
        if (entry.kind == Entry.Kind.PROBLEM) errors++
        // Worker and TrialSession store the triggering spec name in model.
        if (entry.routineRunId != null) routine = entry.model.ifBlank { "Routine" }
    }
}

internal interface SpineIndex {
    val size: Int
    val magnets: List<Int>
    fun entryAt(turn: Int): Int
    fun turnAt(entry: Int): Int
    fun contextChange(from: Int, to: Int): Boolean
}

internal class ChatSpine(path: List<Entry>, worker: Boolean, val zone: ZoneId = ZoneId.systemDefault()) : SpineIndex {
    override val size get() = turns.size
    override fun contextChange(from: Int, to: Int) =
        turns[from].day != turns[to].day || turns[from].era != turns[to].era
    val turns: List<SpineTurn>
    val eras: Int
    override val magnets: List<Int>

    init {
        val stops = mutableListOf<SpineTurn>()
        var era = 1
        for ((i, entry) in path.withIndex()) {
            if (entry.kind == Entry.Kind.COMPACTION) era++
            val starts = if (worker) entry.kind == Entry.Kind.MESSAGE
                else entry.kind == Entry.Kind.OWNER && path.getOrNull(i - 1)?.kind != Entry.Kind.OWNER
            if (starts) {
                val day = Instant.ofEpochMilli(entry.at).atZone(zone).toLocalDate()
                stops += SpineTurn(i, entry.at, day, era, era != (stops.lastOrNull()?.era ?: 1))
            }
            stops.lastOrNull()?.include(entry)
        }
        turns = stops
        eras = era
        magnets = turns.indices.filter { turns[it].eraStart || turns[it].errors > 0 }
    }

    override fun entryAt(turn: Int): Int = if (turn == 0) 0 else turns[turn].start

    override fun turnAt(entry: Int): Int {
        val i = turns.binarySearchBy(entry) { it.start }
        return if (i >= 0) i else (-i - 2).coerceAtLeast(0)
    }

    fun masthead(i: Int, is24Hour: Boolean, now: Long = System.currentTimeMillis()): SpineReadout {
        val t = turns[i]
        val time = formatHumanTime(t.at, now, zone, is24Hour)
        return SpineReadout(
            "${i + 1} / ${turns.size}", if (" · " in time) time else "Today · $time",
            "Era ${t.era} of $eras", pluralize(t.tools, "tool"), pluralize(t.errors, "error"), t.routine,
        )
    }

    fun buckets(height: Float): List<SpineBucket> {
        if (turns.isEmpty()) return emptyList()
        val last = minOf(turns.lastIndex, (height / 3f).toInt().coerceAtLeast(0))
        val bins = List(last + 1) { SpineBucket(height * it / last.coerceAtLeast(1)) }
        turns.forEachIndexed { i, t ->
            val b = bins[(i.toFloat() * last / turns.lastIndex.coerceAtLeast(1)).roundToInt()]
            b.tools = maxOf(b.tools, t.tools)
            b.error = b.error || t.errors > 0
            b.routine = b.routine || t.routine != null
            b.era = b.era || t.eraStart
        }
        return bins
    }

    fun labels(height: Float, minGap: Float = 20f): List<SpineLabel> {
        val format = DateTimeFormatter.ofPattern("EEE d")
        val placed = mutableListOf<SpineLabel>()
        for (era in listOf(true, false)) {
            turns.forEachIndexed { i, t ->
                val candidate = if (era) t.eraStart else t.day != turns.getOrNull(i - 1)?.day
                if (!candidate) return@forEachIndexed
                val y = height * i / turns.lastIndex.coerceAtLeast(1)
                if (placed.none { abs(it.y - y) < minGap }) {
                    placed += SpineLabel(y, if (era) "Era ${t.era}" else format.format(t.day), era)
                }
            }
        }
        return placed.sortedBy { it.y }
    }
}

internal data class SpineReadout(
    val position: String, val time: String, val era: String, val tools: String, val errors: String, val routine: String?,
)

internal class SpineBucket(val y: Float) {
    var tools = 0
    var error = false
    var routine = false
    var era = false
}

internal data class SpineLabel(val y: Float, val text: String, val highlighted: Boolean)

internal fun spineX(width: Float, inset: Float, leftEdge: Boolean): Float =
    if (leftEdge) inset else width - inset

/** Positive pull is always toward the center, in dp. */
internal fun spinePull(downX: Float, x: Float, density: Float, leftEdge: Boolean): Float =
    (if (leftEdge) x - downX else downX - x) / density

/** Space above and below the rail, in dp. */
internal const val SPINE_PAD = 16f

/** The thumb takes a press this far above and below its middle, in dp. */
private const val SPINE_THUMB_REACH = 24f

/** What a finger comes down on. The thumb moves at once, the margin beside the text after a hold, and the rest isn't the spine's. */
internal enum class SpinePress { Thumb, Gutter, Content }

/** All in dp. [fraction] is where the thumb is drawn along the rail, and [thumbLeft] on which side. */
internal fun spinePress(
    x: Float, y: Float, width: Float, height: Float, gutter: Float, fraction: Float,
    thumbLeft: Boolean, allowLeft: Boolean, allowRight: Boolean,
): SpinePress {
    val left = x < width / 2
    val inset = if (left) x else width - x
    if (inset < 0f || inset >= gutter || !(if (left) allowLeft else allowRight)) return SpinePress.Content
    val thumb = SPINE_PAD + fraction * (height - 2 * SPINE_PAD)
    return if (left == thumbLeft && abs(y - thumb) <= SPINE_THUMB_REACH) SpinePress.Thumb else SpinePress.Gutter
}

/** Whether a finger being held has gone somewhere, in either direction. */
internal fun spineStrayed(dx: Float, dy: Float, slop: Float): Boolean = abs(dx) > slop || abs(dy) > slop

internal enum class SpineGear(val badge: String) {
    FULL(""), X4("×4"), FINE("FINE 1:1");

    // A 12dp dead band around each lane boundary.
    fun shift(pull: Float): SpineGear = when {
        pull > 118f || this == FINE && pull >= 106f -> FINE
        pull > 54f || this != FULL && pull >= 42f -> X4
        else -> FULL
    }

    fun travel(full: Float): Float = when (this) {
        FULL -> full
        X4 -> maxOf(full * 4, 6f)
        FINE -> maxOf(full * 8, 18f)
    }
}

/** One relative grab. All distances are in dp, including the rail's usable span. */
internal class SpineDrag(
    private val index: SpineIndex, val origin: Int, height: Float, y: Float, private val top: Float = 0f,
) {
    var turn = origin
        private set
    var gear = SpineGear.FULL
        private set
    var locked = false
        private set
    private var returning = false
    private var escaped: Int? = null
    private var lockY = 0f
    private var anchorY = y
    private var anchorTurn = origin
    private val last = index.size - 1
    private val bottom = top + height.coerceAtLeast(1f)
    private val full = height.coerceAtLeast(1f) / last.coerceAtLeast(1)
    // Advancing reanchors the drag, but a held edge still counts as a deliberate push.
    private var grabY = y

    private fun step(delta: Float): Float = when {
        gear != SpineGear.FULL -> gear.travel(full)
        delta < 0 && anchorTurn > 0 -> minOf(full, maxOf(anchorY - top, 48f) / anchorTurn)
        delta > 0 && anchorTurn < last -> minOf(full, maxOf(bottom - anchorY, 48f) / (last - anchorTurn))
        else -> full
    }

    fun move(y: Float, pull: Float, speed: Float) {
        val next = gear.shift(pull)
        if (gear != next) {
            gear = next
            grabY = y
            anchorY = y
            anchorTurn = turn
            locked = false
            escaped = null
            returning = abs(turn - origin) > 1
            return
        }
        val delta = y - anchorY
        val step = step(delta)
        val raw = anchorTurn + delta / step
        val candidate = raw.roundToInt().coerceIn(0, last)
        if (delta == 0f || candidate == 0 || candidate == last) {
            locked = false
            escaped = null
            turn = candidate
            returning = abs(turn - origin) > 1
            return
        }
        // A dense rail can put a detent within 6 dp on the opposite side of the grab.
        if (locked && (turn < anchorTurn) != (delta < 0f)) locked = false
        if (locked) {
            if (speed <= 800f && abs(y - lockY) < 10f) return
            // A lock can begin 6dp before its landmark. After 10dp the same
            // magnet can still be in range, so ignore it until we leave.
            escaped = turn
            locked = false
        }
        escaped?.let { if (abs(it - raw) * step > 6f) escaped = null }
        turn = candidate
        if (gear != SpineGear.FULL) return
        // Catch the notch on return without trapping a grab one stop from an endpoint.
        if (abs(candidate - origin) > 1) returning = true
        if (returning && abs(candidate - origin) <= 1) {
            if (candidate == origin) returning = false
            turn = origin
            return
        }
        if (speed > 800f || candidate == origin) return
        val nearest = index.magnets.minByOrNull { abs(it - raw) } ?: return
        if (nearest == anchorTurn || (nearest < anchorTurn) != (delta < 0f)) return
        if (nearest != escaped && abs(nearest - raw) * step <= 6f) {
            turn = nearest
            locked = true
            lockY = y
        }
    }

    fun edge(y: Float, viewport: Float): Int = when {
        gear == SpineGear.FULL -> when {
            grabY - top < 48f && y <= top && y < grabY && (grabY - y >= 3f || y <= 0f) && turn > 0 -> -1
            bottom - grabY < 48f && y >= bottom && y > grabY && (y - grabY >= 3f || y >= viewport) && turn < last -> 1
            else -> 0
        }
        y < minOf(40f, viewport / 2) -> -1
        y > maxOf(viewport - 40f, viewport / 2) -> 1
        else -> 0
    }

    fun advance(direction: Int, y: Float) {
        val count = if (gear == SpineGear.FULL) (last + 15) / 16 else 1
        turn = (turn + direction * count).coerceIn(0, last)
        locked = false
        escaped = null
        returning = abs(turn - origin) > 1
        anchorTurn = turn
        anchorY = y
    }
}
