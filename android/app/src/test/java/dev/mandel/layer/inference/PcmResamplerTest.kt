package dev.mandel.layer.inference.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class PcmResamplerTest {

    @Test
    fun mono16kPassesThroughLosslessly() {
        val resampler = PcmResampler(inputSampleRate = 16_000, channelCount = 1)
        val pcm16 = ShortArray(1600) { i -> (sin(2.0 * PI * 440.0 * i / 16_000.0) * 16384.0).toInt().toShort() }
        val out = resampler.processPcm16(pcm16)
        assertEquals(1600, out.size)
        for (i in pcm16.indices) {
            assertEquals(pcm16[i] / 32768.0f, out[i], 1e-5f)
        }
        assertEquals(0, resampler.flush().size)
    }

    @Test
    fun stereo48kDownmixesAndDownsamplesTo16kAccurately() {
        val resampler = PcmResampler(inputSampleRate = 48_000, channelCount = 2)
        val frames = 48_000 // 1.0 second
        val stereo = ShortArray(frames * 2)
        for (f in 0 until frames) {
            val s = (sin(2.0 * PI * 1_000.0 * f / 48_000.0) * 20_000.0).toInt().toShort()
            stereo[f * 2] = s
            stereo[f * 2 + 1] = s
        }

        val part1 = resampler.processPcm16(stereo)
        val part2 = resampler.flush()
        val combined = part1 + part2

        assertTrue("Expected ~16000 samples, got ${combined.size}", abs(combined.size - 16_000) <= 2)

        // Verify 1 kHz tone preserved cleanly in the steady-state middle region.
        var maxErr = 0f
        for (i in 200 until 15_800) {
            val expected = (sin(2.0 * PI * 1_000.0 * i / 16_000.0) * (20_000.0 / 32768.0)).toFloat()
            val err = abs(combined[i] - expected)
            if (err > maxErr) maxErr = err
        }
        assertTrue("Expected low distortion (<0.03), got $maxErr", maxErr < 0.03f)
    }

    @Test
    fun streaming44100MatchesSingleShotEquivalence() {
        val frames = 22_050 // 0.5 second at 44.1 kHz
        val mono = FloatArray(frames) { i -> (0.5 * sin(2.0 * PI * 600.0 * i / 44_100.0)).toFloat() }

        val single = PcmResampler(44_100, 1)
        val ref = single.processMono(mono) + single.flush()

        val streamed = PcmResampler(44_100, 1)
        val chunks = ArrayList<Float>()
        var pos = 0
        val step = 1152 // typical MP3 frame size
        while (pos < frames) {
            val take = minOf(step, frames - pos)
            val slice = mono.copyOfRange(pos, pos + take)
            for (v in streamed.processMono(slice)) chunks += v
            pos += take
        }
        for (v in streamed.flush()) chunks += v

        assertEquals(ref.size, chunks.size)
        for (i in ref.indices) {
            assertEquals("Mismatch at sample $i", ref[i], chunks[i], 1e-5f)
        }
    }

    @Test
    fun antiAliasingAttenuatesUltrasonic20kHzToneAt48kHz() {
        val resampler = PcmResampler(48_000, 1)
        val frames = 24_000 // 0.5s
        val ultrasonic = FloatArray(frames) { i -> sin(2.0 * PI * 20_000.0 * i / 48_000.0).toFloat() }
        val out = resampler.processMono(ultrasonic) + resampler.flush()

        var sumSq = 0.0
        var count = 0
        for (i in 200 until out.size - 200) {
            sumSq += out[i] * out[i]
            count++
        }
        val rms = sqrt(sumSq / count)
        assertTrue("20 kHz tone must be strongly attenuated (<0.02 RMS), got $rms", rms < 0.02)
    }

    @Test
    fun pcm16AndFloatByteDecodersWorkCleanly() {
        val bb16 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        // 2 stereo frames: (+16384, 0) -> mono 0.25; (-16384, -16384) -> mono -0.5
        bb16.putShort(16384).putShort(0).putShort(-16384).putShort(-16384)
        val r16 = PcmResampler(16_000, 2)
        val out16 = r16.processPcm16Bytes(bb16.array())
        assertEquals(2, out16.size)
        assertEquals(0.25f, out16[0], 1e-4f)
        assertEquals(-0.5f, out16[1], 1e-4f)

        val bb32 = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        bb32.putFloat(0.6f).putFloat(0.2f).putFloat(-0.4f).putFloat(-0.4f)
        val r32 = PcmResampler(16_000, 2)
        val out32 = r32.processPcmFloatBytes(bb32.array())
        assertEquals(2, out32.size)
        assertEquals(0.4f, out32[0], 1e-5f)
        assertEquals(-0.4f, out32[1], 1e-5f)
    }
}
