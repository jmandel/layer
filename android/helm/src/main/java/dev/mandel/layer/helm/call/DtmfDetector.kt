package dev.mandel.layer.helm.call

import kotlin.math.PI
import kotlin.math.cos

/** Streaming s16le, 16 kHz. A 60 ms window advances every 20 ms. */
class DtmfDetector {
    private val coefficients = listOf(697, 770, 852, 941, 1209, 1336, 1477, 1633)
        .map { 2 * cos(2 * PI * it / 16000) }
    private val samples = IntArray(960)
    private var offset = 0
    private var low = -1
    private var candidate: Char? = null
    private var latched = false
    private var misses = 0

    fun feed(pcm: ByteArray): String = buildString {
        for (byte in pcm) {
            if (low < 0) {
                low = byte.toInt() and 255
                continue
            }
            samples[offset++] = low or (byte.toInt() shl 8)
            low = -1
            if (offset < samples.size) continue
            val hit = detect()
            samples.copyInto(samples, 0, 320)
            offset -= 320
            if (hit == null) {
                if (++misses >= 2) latched = false
            } else {
                misses = 0
                if (!latched && hit == candidate) {
                    append(hit)
                    latched = true
                }
            }
            candidate = hit
        }
    }

    private fun detect(): Char? {
        val energy = samples.sumOf { it.toDouble() * it }
        if (energy < samples.size * 200.0 * 200) return null
        val power = coefficients.map { c ->
            var a = 0.0
            var b = 0.0
            for (x in samples) {
                val next = x + c * a - b
                b = a
                a = next
            }
            a * a + b * b - c * a * b
        }
        val row = (0..3).maxBy { power[it] }
        val col = (4..7).maxBy { power[it] }
        // Reject speech, single frequencies and excessive twist.
        if (power[row] / power[col] !in 0.16..6.3 ||
            power[row] + power[col] < 0.33 * samples.size * energy) return null
        return "123A456B789C*0#D"[row * 4 + col - 4]
    }
}
