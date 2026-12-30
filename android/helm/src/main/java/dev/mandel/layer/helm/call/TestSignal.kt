package dev.mandel.layer.helm.call

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** A known signal for measuring what the far end of a call receives (docs/voice-calls.md). */
internal object TestSignal {
    const val SENTENCE = "The birch canoe slid on the smooth planks. Glue the sheet to the dark blue background."
    private const val RATE = 16_000
    private const val GAP = RATE / 5
    private const val PEAK = 8_000 // about -12 dBFS

    /** One second each of 440 Hz, 1 kHz and a 300-3400 Hz sweep, with a 200 ms gap after each. */
    val pcm: ByteArray by lazy {
        val out = ByteArray(3 * (RATE + GAP) * 2)
        val pitches = listOf<(Double) -> Double>({ 440.0 }, { 1000.0 }, { 300 * (3400.0 / 300).pow(it) })
        pitches.forEachIndexed { n, pitch ->
            var phase = 0.0
            for (i in 0 until RATE) {
                val ramp = (1 - cos(PI * min(160, min(i, RATE - 1 - i)) / 160)) / 2
                out.putSample(n * (RATE + GAP) + i, (PEAK * ramp * sin(phase)).toInt())
                phase += 2 * PI * pitch(i.toDouble() / RATE) / RATE
            }
        }
        out
    }
}
