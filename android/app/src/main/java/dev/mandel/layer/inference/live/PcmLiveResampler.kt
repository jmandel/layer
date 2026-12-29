package dev.mandel.layer.inference.live

/** Stateful mono s16le interpolation on a 48 kHz clock. Use one instance per stream. */
internal class PcmLiveResampler(inputHz: Int, outputHz: Int) {
    init {
        require(inputHz == 16_000 && outputHz == 24_000 || inputHz == 24_000 && outputHz == 16_000)
    }

    private val inputTicks = 48_000 / inputHz
    private val outputTicks = 48_000 / outputHz
    private var next = outputTicks
    private var previous = Int.MIN_VALUE
    private var lowByte = -1

    fun convert(bytes: ByteArray): ByteArray {
        val count = (bytes.size + if (lowByte < 0) 0 else 1) / 2
        val result = ByteArray(2 * ((count * inputTicks + outputTicks - next) / outputTicks))
        var index = 0
        var out = 0
        repeat(count) {
            val low = if (lowByte >= 0) lowByte else bytes[index++].toInt() and 255
            lowByte = -1
            val sample = low or (bytes[index++].toInt() shl 8)
            val start = if (previous == Int.MIN_VALUE) sample else previous
            while (next <= inputTicks) {
                val value = start + (sample - start) * next / inputTicks
                result[out++] = value.toByte()
                result[out++] = (value shr 8).toByte()
                next += outputTicks
            }
            next -= inputTicks
            previous = sample
        }
        if (index < bytes.size) lowByte = bytes[index].toInt() and 255
        return result
    }
}
