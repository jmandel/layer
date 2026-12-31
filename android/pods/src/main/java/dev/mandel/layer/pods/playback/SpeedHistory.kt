package dev.mandel.layer.pods.playback

import dev.mandel.layer.pods.model.ShowDefaults
import kotlin.math.pow
import kotlin.math.roundToInt

private const val DAY = 86_400_000.0
fun speedKey(speed: Float) = (ShowDefaults.clampSpeed(speed) * 100).roundToInt()

fun toggleTarget(current: Float, show: Int?, global: Int?, default: Float): Float =
    if (speedKey(current) != 100) 1f else
        listOfNotNull(show, global, speedKey(default), 120).first { it in 50..300 && it != 100 } / 100f

class SpeedHistory(nowMs: Long, saved: Collection<Entry> = emptyList()) {
    data class Entry(val hundredths: Int, val decayedSeconds: Double, val updatedAtMs: Long, val lastUsedAtMs: Long) {
        fun weight(now: Long) = decayedSeconds * 2.0.pow(-(now - updatedAtMs).coerceAtLeast(0) / (14 * DAY))
        fun rank(now: Long) = weight(now) + if (lastUsedAtMs < 0) 0.0 else
            600 * 2.0.pow(-(now - lastUsedAtMs).coerceAtLeast(0) / (2 * DAY))
    }

    private val defaults = listOf(80, 100, 110, 120, 130, 150, 175, 200)
    private val entries = saved.associateByTo(linkedMapOf()) { it.hundredths }
    init {
        defaults.forEach { entries.putIfAbsent(it, Entry(it, 600.0, nowMs, -1)) }
    }

    fun snapshot() = entries.values.toList()

    fun record(speed: Float, seconds: Double, nowMs: Long) {
        // A step closes a short listening interval. Credit it without a recency bonus.
        val key = speedKey(speed)
        val prior = entries[key]?.weight(nowMs) ?: 0.0
        val recent = if (seconds > 0 && seconds < 1) entries[key]?.lastUsedAtMs ?: -1 else nowMs
        entries[key] = Entry(key, prior + seconds.coerceAtLeast(0.0), nowMs, recent)
        prune(nowMs)
    }

    private fun prune(now: Long) {
        entries.values.removeAll { it.hundredths !in defaults && it.rank(now) < 1 }
    }

    fun topSpeeds(currentSpeed: Float, lastNonOneSpeed: Float?, maxCount: Int = 8, nowMs: Long): List<Float> {
        prune(nowMs)
        val keys = linkedSetOf(100, speedKey(currentSpeed))
        lastNonOneSpeed?.let { keys.add(speedKey(it)) }
        for (entry in entries.values.sortedWith(compareByDescending<Entry> { it.rank(nowMs) }
            .thenByDescending { it.lastUsedAtMs }.thenBy { it.hundredths })) {
            if (keys.size >= maxCount) break
            keys.add(entry.hundredths)
        }
        return keys.sorted().map { it / 100f }
    }
}

/** Each boundary closes the previous interval, even if the new speed is different. */
class ListeningClock(private val elapsed: () -> Long, private val credit: (Float, Double) -> Unit) {
    private var speed: Float? = null
    private var start = 0L
    fun boundary(playing: Boolean, newSpeed: Float) {
        val now = elapsed()
        speed?.let { if (now > start) credit(it, (now - start) / 1000.0) }
        start = now
        speed = newSpeed.takeIf { playing }
    }
}
