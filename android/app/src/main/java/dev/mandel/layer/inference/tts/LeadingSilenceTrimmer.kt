package dev.mandel.layer.inference.tts

import kotlin.math.abs

/**
 * Streaming leading-silence trimmer for neural TTS models (like ZONOS3-Mini) that emit
 * ~300–550 ms of dead silence before the first spoken phoneme.
 *
 * Keeps a short rolling pre-roll ([preRollMs], default 25 ms) so soft consonant/fricative
 * onsets (/h/, /s/, /f/) are never clipped, applies a gentle [fadeInMs] ramp to prevent
 * clicks, and caps total trimming at [maxTrimMs] so quiet audio is never swallowed.
 */
internal class LeadingSilenceTrimmer(
    private val sampleRate: Int,
    private val threshold: Float = 0.008f, // ~ -42 dBFS
    preRollMs: Int = 25,
    fadeInMs: Int = 4,
    maxTrimMs: Int = 900,
    private val emitAfterCap: Boolean = true,
) {
    private val preRollCap = ((sampleRate.toLong() * preRollMs) / 1000L).toInt().coerceAtLeast(1)
    private val fadeSamples = ((sampleRate.toLong() * fadeInMs) / 1000L).toInt().coerceAtLeast(0)
    private val maxTrimSamples = ((sampleRate.toLong() * maxTrimMs) / 1000L).toInt().coerceAtLeast(preRollCap)

    private val ring = FloatArray(preRollCap)
    private var ringWrite = 0
    private var ringCount = 0
    private var seenTotal = 0
    private var triggered = false
    private var speechDetected = false

    var trimmedSamples: Long = 0L
        private set

    val hasSpeech: Boolean
        get() = speechDetected

    val trimmedMs: Long
        get() = (trimmedSamples * 1000L) / sampleRate.coerceAtLeast(1)

    /** Processes one streaming float PCM chunk; returns empty array while still trimming dead silence. */
    fun process(chunk: FloatArray): FloatArray {
        if (chunk.isEmpty()) return chunk
        if (triggered) {
            // Keep scanning for speech after a cap-triggered passthrough so hasSpeech stays accurate.
            if (!speechDetected) {
                for (v in chunk) {
                    if (abs(v) >= threshold) {
                        speechDetected = true
                        break
                    }
                }
            }
            return chunk
        }

        for (i in chunk.indices) {
            val v = chunk[i]
            val crossed = abs(v) >= threshold
            val hitCap = emitAfterCap && seenTotal >= maxTrimSamples
            if (crossed || hitCap) {
                triggered = true
                if (crossed) {
                    speechDetected = true
                } else {
                    // Cap triggered on a quiet sample; check the rest of this chunk so late speech
                    // inside the same chunk is still detected.
                    for (j in (i + 1) until chunk.size) {
                        if (abs(chunk[j]) >= threshold) {
                            speechDetected = true
                            break
                        }
                    }
                }
                // Build output = rolling pre-roll + chunk[i..end]
                val preRollLen = ringCount
                val remLen = chunk.size - i
                val out = FloatArray(preRollLen + remLen)
                val startIdx = (ringWrite - preRollLen + preRollCap) % preRollCap
                for (k in 0 until preRollLen) {
                    out[k] = ring[(startIdx + k) % preRollCap]
                }
                System.arraycopy(chunk, i, out, preRollLen, remLen)
                val fade = minOf(fadeSamples, out.size)
                for (k in 0 until fade) {
                    out[k] *= (k.toFloat() / fade.toFloat())
                }
                trimmedSamples = (seenTotal - preRollLen).coerceAtLeast(0).toLong()
                ringCount = 0
                return out
            }
            ring[ringWrite] = v
            ringWrite = (ringWrite + 1) % preRollCap
            if (ringCount < preRollCap) ringCount++
            seenTotal++
        }
        trimmedSamples = (seenTotal - ringCount).coerceAtLeast(0).toLong()
        return FloatArray(0)
    }

    /**
     * Flushes any buffered pre-roll at EOF. If the utterance never crossed [threshold] (pure
     * silence / synthesis glitch), returns empty by default so callers do not mistake 25 ms of
     * near-silence for spoken audio.
     */
    fun flush(emitQuietFallback: Boolean = false): FloatArray {
        if (triggered || ringCount == 0) return FloatArray(0)
        triggered = true
        if (!speechDetected && !emitQuietFallback) {
            trimmedSamples = seenTotal.toLong()
            ringCount = 0
            return FloatArray(0)
        }
        val preRollLen = ringCount
        val out = FloatArray(preRollLen)
        val startIdx = (ringWrite - preRollLen + preRollCap) % preRollCap
        for (k in 0 until preRollLen) {
            out[k] = ring[(startIdx + k) % preRollCap]
        }
        trimmedSamples = (seenTotal - preRollLen).coerceAtLeast(0).toLong()
        ringCount = 0
        return out
    }
}
