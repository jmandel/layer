package dev.mandel.layer.leaf.core

import kotlin.math.abs
import kotlin.math.sqrt

// Never zero, which can turn an OLED panel off completely.
internal val brightnessRange = .01f..1f

// The share of the reading surface that one full sweep covers.
private const val sweep = .6f

/** The brightness on screen now. [override] and [precise] are out of range when unset. */
internal fun currentBrightness(override: Float, precise: Float, coarse: Int): Float {
    val now = when {
        override in 0f..1f -> override
        precise in 0f..1f -> precise
        else -> coarse / 255f
    }
    return now.coerceIn(brightnessRange)
}

// Panel output is linear but sight is not. Squaring gives dim rooms most of the travel.
internal fun brightnessAt(level: Float): Float {
    val span = brightnessRange.endInclusive - brightnessRange.start
    return (brightnessRange.start + level * level * span).coerceIn(brightnessRange)
}

internal fun levelAt(brightness: Float): Float {
    val span = brightnessRange.endInclusive - brightnessRange.start
    return sqrt((brightness.coerceIn(brightnessRange) - brightnessRange.start) / span).coerceIn(0f, 1f)
}

internal enum class Edge { Left, Right }

internal fun edgeAt(x: Float, y: Float, width: Float, height: Float, strip: Float, clear: Float): Edge? = when {
    y < clear || y > height - clear -> null
    x in 0f..strip -> Edge.Left
    x in (width - strip)..width -> Edge.Right
    else -> null
}

/**
 * Decides once per touch whether it is a vertical slide along a side edge. Until then every
 * event belongs to the page. [hold] is when a resting finger starts selecting text instead.
 */
internal class EdgeSlide(private val strip: Float, private val clear: Float, private val slop: Float,
                         private val hold: Long) {
    enum class Step { Pass, Lock, Slide, Swallow }
    private enum class Phase { Idle, Armed, Sliding, Spent }

    private var phase = Phase.Idle
    private var startX = 0f
    private var startY = 0f
    private var startTime = 0L
    private var lastY = 0f
    private var height = 1f

    var edge = Edge.Left
        private set
    /** Change in level for the last [Step.Slide]. Up is positive. */
    var change = 0f
        private set
    val armed get() = phase == Phase.Armed

    fun down(x: Float, y: Float, width: Float, height: Float, time: Long) {
        phase = Phase.Idle
        edge = edgeAt(x, y, width, height, strip, clear) ?: return
        startX = x
        startY = y
        startTime = time
        this.height = height
        phase = Phase.Armed
    }

    fun move(x: Float, y: Float, time: Long, pointers: Int): Step {
        when (phase) {
            Phase.Idle -> return Step.Pass
            Phase.Spent -> return Step.Swallow
            Phase.Sliding -> {
                if (pointers > 1) {
                    phase = Phase.Spent
                    return Step.Swallow
                }
                change = (lastY - y) / (height * sweep)
                lastY = y
                return Step.Slide
            }
            Phase.Armed -> {
                val dx = abs(x - startX)
                val dy = abs(y - startY)
                if (pointers == 1 && time - startTime < hold) {
                    if (maxOf(dx, dy) <= slop) return Step.Pass
                    if (dy > dx * 1.5f) {
                        phase = Phase.Sliding
                        // Measure from here so crossing the slop does not jump.
                        lastY = y
                        return Step.Lock
                    }
                }
                phase = Phase.Idle
                return Step.Pass
            }
        }
    }

    fun end(): Step {
        val claimed = phase == Phase.Sliding || phase == Phase.Spent
        phase = Phase.Idle
        return if (claimed) Step.Swallow else Step.Pass
    }
}
