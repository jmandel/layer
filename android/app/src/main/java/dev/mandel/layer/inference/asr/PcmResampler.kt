package dev.mandel.layer.inference.asr

import kotlin.math.PI
import kotlin.math.abs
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
 * - Uses a precomputed polyphase Hann-windowed sinc FIR filter bank (with a single-phase fast path
 *   for exact integer downsampling ratios such as 48 kHz / 32 kHz -> 16 kHz) so downsampling avoids
 *   aliasing into the speech band with zero trig calls or divisions in the inner sample loop while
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

    private val isPassthrough: Boolean = (inputSampleRate == targetSampleRate)
    private val exactIntRatio: Int = if (inputSampleRate > targetSampleRate && inputSampleRate % targetSampleRate == 0) {
        inputSampleRate / targetSampleRate
    } else {
        0
    }

    // Half-span offset from `center` to the first non-zero tap (`center - halfMinusOne`).
    private val halfMinusOne: Int = (kernelHalfWidth - 1).coerceAtLeast(0)

    // For exact integer downsampling (e.g. 48k/32k -> 16k), frac is always 0.0 so a single symmetric
    // normalized tap row of length `2 * (kernelHalfWidth - 1) + 1` covers every non-zero tap.
    // For fractional ratios (e.g. 44.1k -> 16k, or upsampling), precompute `PHASE_COUNT + 1`
    // normalized rows of length `2 * kernelHalfWidth` covering `k in [-(half-1) .. +half]`.
    private val tapCount: Int = when {
        isPassthrough -> 0
        exactIntRatio > 0 -> 2 * halfMinusOne + 1
        else -> 2 * kernelHalfWidth
    }

    private val polyphaseCoeffs: FloatArray = buildFilterBank()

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
        if (frames <= 0) return EMPTY_FLOATS
        val invScale = 1.0f / (32768.0f * channelCount)

        if (isPassthrough) {
            val out = FloatArray(frames)
            downmixPcm16Into(samples, frames, invScale, out, 0)
            return out
        }

        ensureInitialized()
        ensureCapacity(monoSize + frames)
        downmixPcm16Into(samples, frames, invScale, monoBuf, monoSize)
        monoSize += frames
        return drainAvailable(endLimit = monoSize - kernelHalfWidth)
    }

    /** Processes interleaved little-endian 16-bit PCM bytes. */
    fun processPcm16Bytes(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): FloatArray {
        val frameBytes = channelCount * 2
        val frames = length / frameBytes
        if (frames <= 0) return EMPTY_FLOATS
        val invScale = 1.0f / (32768.0f * channelCount)

        if (isPassthrough) {
            val out = FloatArray(frames)
            downmixPcm16BytesInto(bytes, offset, frames, invScale, out, 0)
            return out
        }

        ensureInitialized()
        ensureCapacity(monoSize + frames)
        downmixPcm16BytesInto(bytes, offset, frames, invScale, monoBuf, monoSize)
        monoSize += frames
        return drainAvailable(endLimit = monoSize - kernelHalfWidth)
    }

    /** Processes interleaved 32-bit IEEE float PCM samples (`sampleCount` total floats across all channels). */
    fun processPcmFloat(samples: FloatArray, sampleCount: Int = samples.size): FloatArray {
        val frames = sampleCount / channelCount
        if (frames <= 0) return EMPTY_FLOATS

        if (isPassthrough) {
            val out = FloatArray(frames)
            downmixPcmFloatInto(samples, frames, out, 0)
            return out
        }

        ensureInitialized()
        ensureCapacity(monoSize + frames)
        downmixPcmFloatInto(samples, frames, monoBuf, monoSize)
        monoSize += frames
        return drainAvailable(endLimit = monoSize - kernelHalfWidth)
    }

    /** Processes interleaved little-endian 32-bit float PCM bytes. */
    fun processPcmFloatBytes(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): FloatArray {
        val frameBytes = channelCount * 4
        val frames = length / frameBytes
        if (frames <= 0) return EMPTY_FLOATS

        if (isPassthrough) {
            val out = FloatArray(frames)
            downmixPcmFloatBytesInto(bytes, offset, frames, out, 0)
            return out
        }

        ensureInitialized()
        ensureCapacity(monoSize + frames)
        downmixPcmFloatBytesInto(bytes, offset, frames, monoBuf, monoSize)
        monoSize += frames
        return drainAvailable(endLimit = monoSize - kernelHalfWidth)
    }

    /** Processes mono float32 samples at [inputSampleRate] and returns resampled 16 kHz mono float32 samples. */
    fun processMono(mono: FloatArray, length: Int = mono.size): FloatArray {
        if (length <= 0) return EMPTY_FLOATS
        if (isPassthrough) {
            return if (length == mono.size) mono.copyOf() else mono.copyOf(length)
        }

        ensureInitialized()
        appendMono(mono, length)
        return drainAvailable(endLimit = monoSize - kernelHalfWidth)
    }

    /** Flushes remaining buffered tail samples at the end of a window or stream. */
    fun flush(): FloatArray {
        if (isPassthrough || !initialized || monoSize <= kernelHalfWidth) {
            reset()
            return EMPTY_FLOATS
        }
        val validEnd = monoSize
        appendZeros(kernelHalfWidth + 1)
        val out = drainAvailable(endLimit = validEnd)
        reset()
        return out
    }

    private fun ensureInitialized() {
        if (!initialized) {
            // Seed leading zero pad so the first output sample aligns with input sample 0.
            appendZeros(kernelHalfWidth)
            totalDropped = 0L
            outputIndex = 0L
            initialized = true
        }
    }

    private fun downmixPcm16Into(
        samples: ShortArray,
        frames: Int,
        invScale: Float,
        dst: FloatArray,
        dstOffset: Int,
    ) {
        when (channelCount) {
            1 -> {
                for (i in 0 until frames) {
                    dst[dstOffset + i] = samples[i] * invScale
                }
            }
            2 -> {
                var idx = 0
                for (f in 0 until frames) {
                    dst[dstOffset + f] = (samples[idx] + samples[idx + 1]) * invScale
                    idx += 2
                }
            }
            else -> {
                var idx = 0
                for (f in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until channelCount) {
                        sum += samples[idx++]
                    }
                    dst[dstOffset + f] = sum * invScale
                }
            }
        }
    }

    private fun downmixPcm16BytesInto(
        bytes: ByteArray,
        offset: Int,
        frames: Int,
        invScale: Float,
        dst: FloatArray,
        dstOffset: Int,
    ) {
        var pos = offset
        when (channelCount) {
            1 -> {
                for (f in 0 until frames) {
                    val s = (bytes[pos + 1].toInt() shl 8) or (bytes[pos].toInt() and 0xFF)
                    dst[dstOffset + f] = s * invScale
                    pos += 2
                }
            }
            2 -> {
                for (f in 0 until frames) {
                    val s0 = (bytes[pos + 1].toInt() shl 8) or (bytes[pos].toInt() and 0xFF)
                    val s1 = (bytes[pos + 3].toInt() shl 8) or (bytes[pos + 2].toInt() and 0xFF)
                    dst[dstOffset + f] = (s0 + s1) * invScale
                    pos += 4
                }
            }
            else -> {
                for (f in 0 until frames) {
                    var sum = 0
                    for (c in 0 until channelCount) {
                        sum += (bytes[pos + 1].toInt() shl 8) or (bytes[pos].toInt() and 0xFF)
                        pos += 2
                    }
                    dst[dstOffset + f] = sum * invScale
                }
            }
        }
    }

    private fun downmixPcmFloatInto(
        samples: FloatArray,
        frames: Int,
        dst: FloatArray,
        dstOffset: Int,
    ) {
        when (channelCount) {
            1 -> System.arraycopy(samples, 0, dst, dstOffset, frames)
            2 -> {
                var idx = 0
                for (f in 0 until frames) {
                    dst[dstOffset + f] = (samples[idx] + samples[idx + 1]) * 0.5f
                    idx += 2
                }
            }
            else -> {
                val invCh = 1.0f / channelCount
                var idx = 0
                for (f in 0 until frames) {
                    var sum = 0f
                    for (c in 0 until channelCount) {
                        sum += samples[idx++]
                    }
                    dst[dstOffset + f] = sum * invCh
                }
            }
        }
    }

    private fun downmixPcmFloatBytesInto(
        bytes: ByteArray,
        offset: Int,
        frames: Int,
        dst: FloatArray,
        dstOffset: Int,
    ) {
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
            dst[dstOffset + f] = (sum * invCh).coerceIn(-1f, 1f)
        }
    }

    private fun drainAvailable(endLimit: Int): FloatArray {
        if (exactIntRatio > 0) {
            return drainExactInteger(endLimit)
        }
        return drainPolyphase(endLimit)
    }

    private fun drainExactInteger(endLimit: Int): FloatArray {
        val step = exactIntRatio
        var pos = (kernelHalfWidth + outputIndex * step - totalDropped).toInt()
        if (pos >= endLimit) return EMPTY_FLOATS

        val outLen = (endLimit - pos + step - 1) / step
        val out = FloatArray(outLen)
        val buf = monoBuf
        val coeffs = polyphaseCoeffs
        val taps = tapCount
        val hmo = halfMinusOne

        for (outIdx in 0 until outLen) {
            val sampleBase = pos - hmo
            var acc = 0f
            for (t in 0 until taps) {
                acc += buf[sampleBase + t] * coeffs[t]
            }
            out[outIdx] = acc.coerceIn(-1f, 1f)
            pos += step
        }
        outputIndex += outLen.toLong()

        compactHistory(nextCenter = pos)
        return out
    }

    private fun drainPolyphase(endLimit: Int): FloatArray {
        var exactPos = kernelHalfWidth + outputIndex * ratio
        var centerGlobal = floor(exactPos).toLong()
        var center = (centerGlobal - totalDropped).toInt()
        if (center >= endLimit) return EMPTY_FLOATS

        val estOut = (((endLimit - (exactPos - totalDropped)) / ratio).toInt() + 2).coerceAtLeast(1)
        var out = FloatArray(estOut)
        var outCount = 0

        val buf = monoBuf
        val coeffs = polyphaseCoeffs
        val taps = tapCount
        val hmo = halfMinusOne

        while (center < endLimit) {
            val frac = exactPos - centerGlobal
            val phase = (frac * PHASE_COUNT + 0.5).toInt().coerceIn(0, PHASE_COUNT)
            val coeffBase = phase * taps
            val sampleBase = center - hmo
            var acc = 0f
            for (t in 0 until taps) {
                acc += buf[sampleBase + t] * coeffs[coeffBase + t]
            }
            if (outCount == out.size) {
                out = out.copyOf(out.size + 4)
            }
            out[outCount++] = acc.coerceIn(-1f, 1f)

            outputIndex += 1L
            exactPos = kernelHalfWidth + outputIndex * ratio
            centerGlobal = floor(exactPos).toLong()
            center = (centerGlobal - totalDropped).toInt()
        }

        compactHistory(nextCenter = center)
        return if (outCount == out.size) out else out.copyOf(outCount)
    }

    private fun compactHistory(nextCenter: Int) {
        // Compact consumed samples while keeping kernelHalfWidth samples of history.
        val drop = (nextCenter - kernelHalfWidth).coerceAtLeast(0)
        if (drop > 0 && drop < monoSize) {
            val remaining = monoSize - drop
            System.arraycopy(monoBuf, drop, monoBuf, 0, remaining)
            monoSize = remaining
            totalDropped += drop
        } else if (drop >= monoSize) {
            totalDropped += monoSize
            monoSize = 0
        }
    }

    private fun buildFilterBank(): FloatArray {
        if (isPassthrough || tapCount <= 0) return EMPTY_FLOATS
        if (exactIntRatio > 0) {
            val row = DoubleArray(tapCount)
            var sum = 0.0
            for (t in 0 until tapCount) {
                val x = (t - halfMinusOne).toDouble()
                val w = windowedSinc(x)
                row[t] = w
                sum += w
            }
            val invSum = if (sum != 0.0) 1.0 / sum else 0.0
            return FloatArray(tapCount) { t -> (row[t] * invSum).toFloat() }
        }

        val numPhases = PHASE_COUNT + 1
        val table = FloatArray(numPhases * tapCount)
        val row = DoubleArray(tapCount)
        for (p in 0 until numPhases) {
            val frac = p.toDouble() / PHASE_COUNT.toDouble()
            var sum = 0.0
            for (t in 0 until tapCount) {
                val x = (t - halfMinusOne).toDouble() - frac
                val w = windowedSinc(x)
                row[t] = w
                sum += w
            }
            val invSum = if (sum != 0.0) 1.0 / sum else 0.0
            val base = p * tapCount
            for (t in 0 until tapCount) {
                table[base + t] = (row[t] * invSum).toFloat()
            }
        }
        return table
    }

    private fun windowedSinc(x: Double): Double {
        val absX = abs(x)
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
        private const val BASE_HALF_TAPS = 6
        private const val MAX_HALF_TAPS = 20
        private const val PHASE_COUNT = 256
        private val EMPTY_FLOATS = FloatArray(0)
    }
}
