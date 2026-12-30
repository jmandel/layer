package dev.mandel.layer.inference.live

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Streaming mono s16le. Sample boundaries are integer ticks on a shared 48 kHz clock. */
internal class PcmLiveResampler(inputHz: Int, outputHz: Int) {
    init {
        require(inputHz in RATES && outputHz in RATES)
    }

    companion object { val RATES = setOf(8_000, 16_000, 24_000, 48_000) }

    private val inputTicks = 48_000 / inputHz
    private val outputTicks = 48_000 / outputHz
    private var next = outputTicks
    private var lowByte = -1
    private val history = IntArray(36)
    private var head = -1

    // One normalized Hann-windowed sinc per fractional input position. Delay the
    // output clock by 18 input samples so even the earliest phase is causal.
    private val phases = Array(inputTicks) { phase ->
        val bandwidth = 0.9 * minOf(inputHz, outputHz) / inputHz
        val taps = DoubleArray(history.size) { i ->
            val x = i - 17 - phase.toDouble() / inputTicks
            val sinc = if (x == 0.0) bandwidth else sin(PI * bandwidth * x) / (PI * x)
            sinc * (0.5 + 0.5 * cos(PI * x / 18))
        }
        val gain = taps.sum()
        for (i in taps.indices) taps[i] /= gain
        taps
    }

    fun convert(bytes: ByteArray): ByteArray {
        val count = (bytes.size + if (lowByte < 0) 0 else 1) / 2
        val result = ByteArray(2 * ((count * inputTicks + outputTicks - next) / outputTicks))
        var index = 0
        var out = 0
        repeat(count) {
            val low = if (lowByte >= 0) lowByte else bytes[index++].toInt() and 255
            lowByte = -1
            val sample = low or (bytes[index++].toInt() shl 8)
            if (head < 0) history.fill(sample)
            head = (head + 1) % history.size
            history[head] = sample
            while (next <= inputTicks) {
                val taps = phases[inputTicks - next]
                var sum = 0.0
                var pos = head
                for (tap in taps) {
                    sum += tap * history[pos]
                    if (--pos < 0) pos = history.lastIndex
                }
                val value = sum.roundToInt().coerceIn(-32768, 32767)
                result[out++] = value.toByte()
                result[out++] = (value shr 8).toByte()
                next += outputTicks
            }
            next -= inputTicks
        }
        if (index < bytes.size) lowByte = bytes[index].toInt() and 255
        return result
    }
}
