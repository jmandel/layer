package dev.mandel.layer.inference.tts

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Streaming audio callback invoked from native ZONOS3-Mini synthesis. Return 0 to cancel. */
fun interface Zonos3AudioCallback {
    fun onAudioChunk(pcm: FloatArray): Int
}

/**
 * JNI bridge to `libzonos3-jni.so` (`zonos3-android.aar`, ARMv9.2 OpenMP + Arm KleidiAI SME2).
 * Safely reports [isAvailable] = false on hosts without the arm64 native libraries (e.g. JVM tests).
 */
object Zonos3Native {
    @Volatile private var loadAttempted = false
    @Volatile private var loaded = false

    fun isAvailable(): Boolean {
        if (!loadAttempted) {
            synchronized(this) {
                if (!loadAttempted) {
                    loaded = try {
                        // Probe ARMv9/SME2 features via baseline armv8-a library before loading SME2 binaries.
                        System.loadLibrary("zonos3-cpucheck")
                        if (!nativeHasRequiredCpuFeatures()) {
                            false
                        } else {
                            System.loadLibrary("omp")
                            System.loadLibrary("ggml-base")
                            System.loadLibrary("ggml-cpu")
                            System.loadLibrary("ggml")
                            System.loadLibrary("zonos3-jni")
                            true
                        }
                    } catch (_: UnsatisfiedLinkError) {
                        false
                    } catch (_: SecurityException) {
                        false
                    }
                    loadAttempted = true
                }
            }
        }
        return loaded
    }

    private fun ensureLoaded() {
        check(isAvailable()) { "ZONOS3-Mini native library is not available on this device ABI." }
    }

    fun quantizeZacQ8(inPath: String, outPath: String): Boolean {
        ensureLoaded()
        return nativeQuantizeZacQ8(inPath, outPath)
    }

    fun extractSpeakerEmbedding(spkModelPath: String, pcm: FloatArray, sampleRate: Int): FloatArray? {
        ensureLoaded()
        return nativeExtractSpeakerEmbedding(spkModelPath, pcm, sampleRate)
    }

    fun createEngine(backbonePath: String, zacPath: String, lmThreads: Int = 4, zacThreads: Int = 4): Long {
        ensureLoaded()
        return nativeCreateEngine(backbonePath, zacPath, lmThreads, zacThreads)
    }

    fun destroyEngine(handle: Long) {
        if (handle != 0L && isAvailable()) nativeDestroyEngine(handle)
    }

    fun sampleRate(handle: Long): Int {
        ensureLoaded()
        return nativeSampleRate(handle)
    }

    fun synthesizeStream(
        handle: Long,
        text: String,
        language: String,
        speakerEmbedding: FloatArray?,
        silencePrefill: Int = 1,
        maxFrames: Int = 600,
        seed: Int = 0,
        speedScale: Float = 1.0f,
        callback: Zonos3AudioCallback,
    ): Int {
        ensureLoaded()
        return nativeSynthesizeStream(handle, text, language, speakerEmbedding, silencePrefill, maxFrames, seed, speedScale, callback)
    }

    @JvmStatic private external fun nativeHasRequiredCpuFeatures(): Boolean
    @JvmStatic private external fun nativeQuantizeZacQ8(inPath: String, outPath: String): Boolean
    @JvmStatic private external fun nativeExtractSpeakerEmbedding(spkModelPath: String, pcm: FloatArray, sampleRate: Int): FloatArray?
    @JvmStatic private external fun nativeCreateEngine(backbonePath: String, zacPath: String, lmThreads: Int, zacThreads: Int): Long
    @JvmStatic private external fun nativeDestroyEngine(handle: Long)
    @JvmStatic private external fun nativeSampleRate(handle: Long): Int
    @JvmStatic private external fun nativeSynthesizeStream(
        handle: Long,
        text: String,
        language: String,
        speakerEmbedding: FloatArray?,
        silencePrefill: Int,
        maxFrames: Int,
        seed: Int,
        speedScale: Float,
        callback: Zonos3AudioCallback,
    ): Int
}

/** Minimal pure-Kotlin reader/writer for NumPy `.npy` v1.0 1D little-endian float32 arrays (e.g. 192-d speaker embeddings). */
internal object NpyFloat1D {
    private val MAGIC = byteArrayOf(0x93.toByte(), 'N'.code.toByte(), 'U'.code.toByte(), 'M'.code.toByte(), 'P'.code.toByte(), 'Y'.code.toByte())

    fun read(file: File, expectedLength: Int? = null): FloatArray? {
        if (!file.exists() || !file.isFile) return null
        val bytes = file.readBytes()
        return decode(bytes, expectedLength)
    }

    fun decode(bytes: ByteArray, expectedLength: Int? = null): FloatArray? {
        if (bytes.size < 10) return null
        for (i in MAGIC.indices) if (bytes[i] != MAGIC[i]) return null
        val major = bytes[6].toInt() and 0xFF
        val headerLen: Int
        val dataStart: Int
        when (major) {
            1 -> {
                headerLen = (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)
                dataStart = 10 + headerLen
            }
            2, 3 -> {
                if (bytes.size < 12) return null
                headerLen = ByteBuffer.wrap(bytes, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
                dataStart = 12 + headerLen
            }
            else -> return null
        }
        if (headerLen <= 0 || dataStart > bytes.size) return null
        val header = String(bytes, dataStart - headerLen, headerLen, Charsets.US_ASCII)
        if (!header.contains("'<f4'") && !header.contains("\"<f4\"")) return null
        val payloadBytes = bytes.size - dataStart
        if (payloadBytes <= 0 || payloadBytes % 4 != 0) return null
        val count = payloadBytes / 4
        if (expectedLength != null && count != expectedLength) return null
        val out = FloatArray(count)
        ByteBuffer.wrap(bytes, dataStart, payloadBytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(out)
        if (out.any { !it.isFinite() }) return null
        return out
    }

    fun encode(values: FloatArray): ByteArray {
        val dict = "{'descr': '<f4', 'fortran_order': False, 'shape': (${values.size},), }"
        val rawHeaderLen = 10 + dict.length + 1 // +1 for trailing '\n'
        val paddedHeaderTotal = ((rawHeaderLen + 63) / 64) * 64
        val padSpaces = paddedHeaderTotal - rawHeaderLen
        val headerBody = dict + " ".repeat(padSpaces) + "\n"
        val headerBytes = headerBody.toByteArray(Charsets.US_ASCII)
        val out = ByteArray(10 + headerBytes.size + values.size * 4)
        System.arraycopy(MAGIC, 0, out, 0, MAGIC.size)
        out[6] = 1
        out[7] = 0
        out[8] = (headerBytes.size and 0xFF).toByte()
        out[9] = ((headerBytes.size ushr 8) and 0xFF).toByte()
        System.arraycopy(headerBytes, 0, out, 10, headerBytes.size)
        ByteBuffer.wrap(out, 10 + headerBytes.size, values.size * 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asFloatBuffer()
            .put(values)
        return out
    }

    fun write(file: File, values: FloatArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(encode(values))
        if (!tmp.renameTo(file)) {
            file.writeBytes(encode(values))
            tmp.delete()
        }
    }
}
