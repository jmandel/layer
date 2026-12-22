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

    @Test
    fun sixtySecond48kAnd44100StereoPcm16StreamFastWithAccuratePhaseAndAntiAliasing() {
        verifySixtySecondStereoPcm16(sampleRate = 48_000, maxElapsedMs = 150L)
        verifySixtySecondStereoPcm16(sampleRate = 44_100, maxElapsedMs = 150L)
    }

    @Test
    fun exact2xAndUpsampling8kProduceCleanContinuousOutput() {
        // 32 kHz -> 16 kHz (exact 2x integer ratio)
        val frames32k = 32_000
        val mono32k = FloatArray(frames32k) { i -> (0.6 * sin(2.0 * PI * 750.0 * i / 32_000.0)).toFloat() }
        val r32 = PcmResampler(32_000, 1)
        val out32 = r32.processMono(mono32k) + r32.flush()
        assertTrue("Expected ~16000 samples for 32k->16k, got ${out32.size}", abs(out32.size - 16_000) <= 2)
        var maxErr32 = 0f
        for (i in 200 until 15_800) {
            val expected = (0.6 * sin(2.0 * PI * 750.0 * i / 16_000.0)).toFloat()
            maxErr32 = maxOf(maxErr32, abs(out32[i] - expected))
        }
        assertTrue("32k->16k distortion too high: $maxErr32", maxErr32 < 0.02f)

        // 8 kHz -> 16 kHz (2x upsampling)
        val frames8k = 8_000
        val mono8k = FloatArray(frames8k) { i -> (0.5 * sin(2.0 * PI * 500.0 * i / 8_000.0)).toFloat() }
        val r8 = PcmResampler(8_000, 1)
        val out8 = r8.processMono(mono8k) + r8.flush()
        assertTrue("Expected ~16000 samples for 8k->16k, got ${out8.size}", abs(out8.size - 16_000) <= 2)
        var maxErr8 = 0f
        for (i in 200 until 15_800) {
            val expected = (0.5 * sin(2.0 * PI * 500.0 * i / 16_000.0)).toFloat()
            maxErr8 = maxOf(maxErr8, abs(out8[i] - expected))
        }
        assertTrue("8k->16k distortion too high: $maxErr8", maxErr8 < 0.02f)
    }

    private fun verifySixtySecondStereoPcm16(sampleRate: Int, maxElapsedMs: Long) {
        val seconds = 60
        val totalFrames = sampleRate * seconds
        val mp3FrameSize = 1152
        // 1 kHz speech-band tone + 18 kHz out-of-band tone to verify both passband phase and stopband rejection.
        // Use a periodic 1-second buffer (both 1000 Hz and 18000 Hz complete an exact integer number of cycles in 1s).
        val oneSecBytes = ByteArray(sampleRate * 4)
        for (f in 0 until sampleRate) {
            val t = f.toDouble() / sampleRate.toDouble()
            val v = 0.5 * sin(2.0 * PI * 1_000.0 * t) + 0.35 * sin(2.0 * PI * 18_000.0 * t)
            val s = (v * 30_000.0).toInt().coerceIn(-32768, 32767)
            val off = f * 4
            val lo = (s and 0xFF).toByte()
            val hi = ((s ushr 8) and 0xFF).toByte()
            oneSecBytes[off] = lo
            oneSecBytes[off + 1] = hi
            oneSecBytes[off + 2] = lo
            oneSecBytes[off + 3] = hi
        }

        // Warm JIT on a 1s pass so timing reflects steady-state runtime speed.
        val warm = PcmResampler(sampleRate, 2)
        warm.processPcm16Bytes(oneSecBytes)
        warm.flush()

        val resampler = PcmResampler(sampleRate, 2)
        val outBuf = FloatArray(16_000 * seconds + 64)
        var outCount = 0

        val startNs = System.nanoTime()
        var framesDone = 0
        while (framesDone < totalFrames) {
            val inSec = framesDone % sampleRate
            val take = minOf(mp3FrameSize, sampleRate - inSec, totalFrames - framesDone)
            val resampled = resampler.processPcm16Bytes(oneSecBytes, inSec * 4, take * 4)
            System.arraycopy(resampled, 0, outBuf, outCount, resampled.size)
            outCount += resampled.size
            framesDone += take
        }
        val tail = resampler.flush()
        System.arraycopy(tail, 0, outBuf, outCount, tail.size)
        outCount += tail.size
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertTrue(
            "Expected ~${16_000 * seconds} output samples for $sampleRate Hz 60s stereo, got $outCount",
            abs(outCount - 16_000 * seconds) <= 2,
        )
        assertTrue(
            "60s $sampleRate Hz stereo resample took ${elapsedMs}ms (budget: <${maxElapsedMs}ms)",
            elapsedMs < maxElapsedMs,
        )

        // Verify steady-state 1 kHz tone fidelity AND 18 kHz ultrasonic rejection across start, middle, and end
        // (proving continuous phase over the full 60-second window without drift).
        val amp = 0.5 * (30_000.0 / 32_768.0)
        for (checkStart in intArrayOf(500, 480_000, 955_000)) {
            var sumSqErr = 0.0
            val span = 2_000
            for (i in checkStart until checkStart + span) {
                val expected = (amp * sin(2.0 * PI * 1_000.0 * i / 16_000.0)).toFloat()
                val diff = outBuf[i] - expected
                sumSqErr += diff * diff
            }
            val rmsErr = sqrt(sumSqErr / span)
            assertTrue(
                "$sampleRate Hz RMS error at sample $checkStart too high ($rmsErr); phase drift or aliasing!",
                rmsErr < 0.015,
            )
        }
    }
}
