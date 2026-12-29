package dev.mandel.layer.helm.call

import kotlin.math.PI
import kotlin.math.cos
import org.junit.Assert.*
import org.junit.Test

class DtmfGeneratorTest {
    private fun power(pcm: ByteArray, frequency: Int): Double {
        val coefficient = 2 * cos(2 * PI * frequency / 16000)
        var a = 0.0
        var b = 0.0
        for (i in 0 until 1920) {
            val next = pcm.sample(i) + coefficient * a - b
            b = a
            a = next
        }
        return a*a + b*b - coefficient*a*b
    }

    @Test fun allKeys() {
        val low = listOf(697, 770, 852, 941)
        val high = listOf(1209, 1336, 1477, 1633)
        "123A456B789C*0#D".forEachIndexed { i, digit ->
            val pcm = DtmfGenerator.generate(digit.toString())
            assertEquals(6400, pcm.size)
            assertEquals(low[i / 4], low.maxBy { power(pcm, it) })
            assertEquals(high[i % 4], high.maxBy { power(pcm, it) })
            assertEquals(0, pcm.sample(0))
            assertEquals(0, pcm.sample(1919))
            assertTrue(pcm.drop(3840).all { it.toInt() == 0 })
        }
    }

    @Test fun pauses() {
        assertArrayEquals(ByteArray(16000), DtmfGenerator.generate(","))
        assertArrayEquals(ByteArray(32000), DtmfGenerator.generate("w"))
    }
}
