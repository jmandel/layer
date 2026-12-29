package dev.mandel.layer.helm.call

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

object DtmfGenerator {
    private val rows = intArrayOf(697, 770, 852, 941)
    private val columns = intArrayOf(1209, 1336, 1477, 1633)

    fun generate(digits: String, toneMs: Int = 120, gapMs: Int = 80): ByteArray {
        require(toneMs > 0 && gapMs >= 0)
        val duration = digits.sumOf { when (it) {
            ',' -> 500L
            'w', 'W' -> 1000L
            else -> toneMs.toLong() + gapMs
        } }
        val pcm = ByteArray(Math.toIntExact(duration * 32))
        var offset = 0
        for (digit in digits) {
            when (digit) {
                ',' -> offset += 500 * 32
                'w', 'W' -> offset += 1000 * 32
                else -> {
                    val key = "123A456B789C*0#D".indexOf(digit.uppercaseChar())
                    require(key >= 0) { "Invalid DTMF digit" }
                    val samples = toneMs * 16
                    for (i in 0 until samples) {
                        val angle = 2 * PI * i / 16000
                        val ramp = (1 - cos(PI * min(80, min(i, samples - 1 - i)) / 80)) / 2
                        val tone = sin(rows[key / 4] * angle) + sin(columns[key % 4] * angle)
                        val value = (ramp * tone * 10000).toInt()
                        pcm[offset++] = value.toByte()
                        pcm[offset++] = (value shr 8).toByte()
                    }
                    offset += gapMs * 32
                }
            }
        }
        return pcm
    }
}
