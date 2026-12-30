package dev.mandel.layer.inference.tts

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Streaming, zero-latency speech-gated loudness shaper for neural TTS PCM.
 *
 * Keeps a single smooth tracking loop starting from typical ZONOS output (~0.16 RMS) so quiet
 * 25 ms onset pre-rolls never cause an initial gain overshoot, carries settled gain across
 * sentences within a session, gates silence below [speechGateRms] so pauses never pump, and
 * applies a soft tanh limiter above -1.5 dBFS so plosives never hard-clip.
 */
internal class SpeechLeveler(
    sampleRate: Int,
    private val targetRms: Float = 0.21f, // ~ -13.5 dBFS active speech
    private val speechGateRms: Float = 0.012f, // ~ -38.4 dBFS gate (ignores silence/pauses)
    private val minGain: Float = 0.5f,
    private val maxGain: Float = 3.2f,
) {
    private val frameSize: Int = ((sampleRate * 20) / 1000).coerceAtLeast(160)
    private var smoothedRms: Float = 0.16f
    private var currentGain: Float = (targetRms / smoothedRms).coerceIn(minGain, maxGain)

    fun process(chunk: FloatArray): FloatArray {
        if (chunk.isEmpty()) return chunk
        val out = FloatArray(chunk.size)
        var offset = 0
        while (offset < chunk.size) {
            val len = minOf(frameSize, chunk.size - offset)
            var sumSq = 0.0
            for (i in 0 until len) {
                val s = chunk[offset + i].toDouble()
                sumSq += s * s
            }
            val frameRms = sqrt(sumSq / len).toFloat()
            val startGain = currentGain
            val endGain = if (frameRms >= speechGateRms) {
                smoothedRms += 0.08f * (frameRms - smoothedRms)
                val desired = (targetRms / smoothedRms.coerceAtLeast(1e-4f)).coerceIn(minGain, maxGain)
                (currentGain + 0.12f * (desired - currentGain)).coerceIn(minGain, maxGain)
            } else {
                // Hold gain steady across pauses/silence to avoid pumping background noise.
                currentGain
            }

            val invLen = 1f / len.toFloat()
            for (i in 0 until len) {
                val g = startGain + (endGain - startGain) * (i * invLen)
                out[offset + i] = softLimit(chunk[offset + i] * g)
            }
            currentGain = endGain
            offset += len
        }
        return out
    }

    companion object {
        private const val KNEE = 0.84f // ~ -1.5 dBFS
        private const val HEADROOM = 0.11f // asymptote at 0.95 (~ -0.45 dBFS)

        internal fun softLimit(x: Float): Float {
            val a = abs(x)
            if (a <= KNEE) return x
            val shaped = KNEE + HEADROOM * tanh(((a - KNEE) / HEADROOM).toDouble()).toFloat()
            return if (x >= 0f) shaped else -shaped
        }
    }
}
