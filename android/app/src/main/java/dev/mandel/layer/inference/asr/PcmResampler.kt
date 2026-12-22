package dev.mandel.layer.inference.asr

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/**
 * Stateful streaming PCM converter to 16 kHz mono float32 (`[-1.0f, 1.0f]`).
 *
 * - Downmixes any channel count (mono, stereo, multichannel) cleanly to mono.
 * - Accepts PCM16 (`ShortArray`), PCM32F (`FloatArray`), or raw little-endian byte buffers.
 * - Uses a Hann-windowed sinc anti-aliasing filter when resampling so downsampling from
 *   44.1 / 48 kHz to 16 kHz avoids high-frequency aliasing into the speech band, while
 *   maintaining exact continuous phase across arbitrary MediaCodec output buffer boundaries.
 */
class PcmResampler(
    val inputSampleRate: Int,
    val channelCount: Int,
    val targetSampleRate: Int = TARGET_SAMPLE_RATE,
) {
    init {
        require(inputSampleRate > 0) { "inputSampleRate must be > 0" }
        require(channelCount > 0) { "channelCount must be > 0" }
        require(targetSampleRate > 0) { "targetSampleRate must be > 0" }
    }

    private val ratio: Double = inputSampleRate.toDouble() / targetSampleRate.toDouble()
    private val cutoff: Double = min(1.0, targetSampleRate.toDouble() / inputSampleRate.toDouble())
    private val kernelHalfWidth: Int = if (inputSampleRate == targetSampleRate) {
        0
    } else {
        ceil(BASE_HALF_TAPS / cutoff).toInt().coerceIn(BASE_HALF_TAPS, MAX_HALF_TAPS)
    }

    private var monoBuf = FloatArray(0)
    private var monoSize = 0
    private var totalDropped = 0L
    private var outputIndex = 0L
    private var initialized = false

    fun reset() {
        monoSize = 0
        totalDropped = 0L
        outputIndex = 0L
        initialized = false
    }

    /** Processes interleaved signed 16-bit PCM samples (`sampleCount` total shorts across all channels). */
    fun processPcm16(samples: ShortArray, sampleCount: Int = samples.size): FloatArray {
        val frames = sampleCount / channelCount
        if (frames <= 0) return FloatArray(0)
        val mono = FloatArray(frames)
        val invScale = 1.0f / (32768.0f * channelCount)
        if (channelCount == 1) {
            for (i in 0 until frames) {
                mono[i] = samples[i] * (1.0f / 32768.0f)
            }
        } else {
            var idx = 0
            for (f in 0 until frames) {
                var sum = 0f
                for (c in 0 until channelCount) {
                    sum += samples[idx++]
                }
                mono[f] = sum * invScale
            }
        }
        return processMono(mono, frames)
    }

    /** Processes interleaved little-endian 16-bit PCM bytes. */
    fun processPcm16Bytes(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): FloatArray {
        val frameBytes = channelCount * 2
        val frames = length / frameBytes
        if (frames <= 0) return FloatArray(0)
        val mono = FloatArray(frames)
        val invScale = 1.0f / (32768.0f * channelCount)
        var pos = offset
        for (f in 0 until frames) {
            var sum = 0f
            for (c in 0 until channelCount) {
                val lo = bytes[pos].toInt() and 0xFF
                val hi = bytes[pos + 1].toInt()
                val s = (hi shl 8) or lo
                sum += s.toShort().toFloat()
                pos += 2
            }
            mono[f] = sum * invScale
        }
        return processMono(mono, frames)
    }

    /** Processes interleaved 32-bit IEEE float PCM samples (`sampleCount` total floats across all channels). */
    fun processPcmFloat(samples: FloatArray, sampleCount: Int = samples.size): FloatArray {
        val frames = sampleCount / channelCount
        if (frames <= 0) return FloatArray(0)
        val mono = FloatArray(frames)
        if (channelCount == 1) {
            System.arraycopy(samples, 0, mono, 0, frames)
        } else {
            val invCh = 1.0f / channelCount
            var idx = 0
            for (f in 0 until frames) {
                var sum = 0f
                for (c in 0 until channelCount) {
                    sum += samples[idx++]
                }
                mono[f] = sum * invCh
            }
        }
        return processMono(mono, frames)
    }

    /** Processes interleaved little-endian 32-bit float PCM bytes. */
    fun processPcmFloatBytes(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): FloatArray {
        val frameBytes = channelCount * 4
        val frames = length / frameBytes
        if (frames <= 0) return FloatArray(0)
        val mono = FloatArray(frames)
        val invCh = 1.0f / channelCount
        var pos = offset
        for (f in 0 until frames) {
            var sum = 0f
            for (c in 0 until channelCount) {
                val bits = (bytes[pos].toInt() and 0xFF) or
                    ((bytes[pos + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[pos + 2].toInt() and 0xFF) shl 16) or
                    ((bytes[pos + 3].toInt() and 0xFF) shl 24)
                sum += Float.fromBits(bits)
                pos += 4
            }
            mono[f] = (sum * invCh).coerceIn(-1f, 1f)
        }
        return processMono(mono, frames)
    }

    /** Processes mono float32 samples at [inputSampleRate] and returns resampled 16 kHz mono float32 samples. */
    fun processMono(mono: FloatArray, length: Int = mono.size): FloatArray {
        if (length <= 0) return FloatArray(0)
        if (inputSampleRate == targetSampleRate) {
            return if (length == mono.size) mono.copyOf() else mono.copyOf(length)
        }

        if (!initialized) {
            // Seed leading zero pad so the first output sample aligns with input sample 0.
            appendZeros(kernelHalfWidth)
            totalDropped = 0L
            outputIndex = 0L
            initialized = true
        }
        appendMono(mono, length)
        return drainAvailable(endLimit = monoSize - kernelHalfWidth)
    }

    /** Flushes remaining buffered tail samples at the end of a window or stream. */
    fun flush(): FloatArray {
        if (inputSampleRate == targetSampleRate || !initialized || monoSize <= kernelHalfWidth) {
            reset()
            return FloatArray(0)
        }
        val validEnd = monoSize
        appendZeros(kernelHalfWidth + 1)
        val out = drainAvailable(endLimit = validEnd)
        reset()
        return out
    }

    private fun drainAvailable(endLimit: Int): FloatArray {
        var readPos = (kernelHalfWidth + outputIndex * ratio) - totalDropped
        if (readPos >= endLimit) return FloatArray(0)
        val estOut = (((endLimit - readPos) / ratio).toInt() + 2).coerceAtLeast(1)
        val out = FloatArray(estOut)
        var outCount = 0

        while (readPos < endLimit) {
            val center = floor(readPos).toInt()
            val startIdx = (center - kernelHalfWidth).coerceAtLeast(0)
            val endIdx = (center + kernelHalfWidth).coerceAtMost(monoSize - 1)
            var acc = 0.0
            var weightSum = 0.0
            for (i in startIdx..endIdx) {
                val x = i - readPos
                val w = windowedSinc(x)
                acc += monoBuf[i] * w
                weightSum += w
            }
            val sample = if (weightSum != 0.0) (acc / weightSum).toFloat() else 0f
            if (outCount == out.size) break
            out[outCount++] = sample.coerceIn(-1f, 1f)
            outputIndex += 1L
            readPos = (kernelHalfWidth + outputIndex * ratio) - totalDropped
        }

        // Compact consumed samples while keeping kernelHalfWidth samples of history.
        val drop = (floor(readPos).toInt() - kernelHalfWidth).coerceAtLeast(0)
        if (drop > 0 && drop < monoSize) {
            val remaining = monoSize - drop
            System.arraycopy(monoBuf, drop, monoBuf, 0, remaining)
            monoSize = remaining
            totalDropped += drop
        } else if (drop >= monoSize) {
            totalDropped += monoSize
            monoSize = 0
        }

        return if (outCount == out.size) out else out.copyOf(outCount)
    }

    private fun windowedSinc(x: Double): Double {
        val absX = kotlin.math.abs(x)
        if (absX >= kernelHalfWidth) return 0.0
        val sinc = if (absX < 1e-9) {
            cutoff
        } else {
            val arg = PI * cutoff * x
            sin(arg) / (PI * x)
        }
        val window = 0.5 * (1.0 + cos(PI * x / kernelHalfWidth))
        return sinc * window
    }

    private fun ensureCapacity(required: Int) {
        if (monoBuf.size >= required) return
        val newCap = maxOf(required, monoBuf.size * 2, 1024)
        monoBuf = monoBuf.copyOf(newCap)
    }

    private fun appendMono(src: FloatArray, len: Int) {
        ensureCapacity(monoSize + len)
        System.arraycopy(src, 0, monoBuf, monoSize, len)
        monoSize += len
    }

    private fun appendZeros(count: Int) {
        ensureCapacity(monoSize + count)
        monoBuf.fill(0f, monoSize, monoSize + count)
        monoSize += count
    }

    companion object {
        const val TARGET_SAMPLE_RATE = 16_000
        private const val BASE_HALF_TAPS = 8
        private const val MAX_HALF_TAPS = 32
    }
}
