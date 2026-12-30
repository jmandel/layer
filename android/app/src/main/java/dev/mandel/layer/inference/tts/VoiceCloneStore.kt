package dev.mandel.layer.inference.tts

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import dev.mandel.layer.inference.ModelCatalog
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal fun ByteArray.voiceDigest(): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { "%02x".format(it) }

data class VoiceCloneInfo(
    val savedVoiceId: String,
    val name: String,
    val createdAtMs: Long,
    val durationSec: Float,
)

/**
 * Private on-device store for the user's ZONOS3-Mini voice clone embedding (192-d float32 `.npy`, 896 bytes).
 * Stored under `noBackupFilesDir/inference/voices/` so it never leaves the device or gets backed up to cloud.
 */
object VoiceCloneStore {
    const val EMBEDDING_DIM = 192
    private const val EMBEDDING_FILE = "active_voice.npy"
    private const val META_FILE = "active_voice.json"

    fun voicesRoot(context: Context): File =
        File(context.noBackupFilesDir, "inference/voices").apply { mkdirs() }

    fun embeddingFile(context: Context): File = File(voicesRoot(context), EMBEDDING_FILE)

    fun metaFile(context: Context): File = File(voicesRoot(context), META_FILE)

    fun loadActiveEmbedding(context: Context): FloatArray? =
        snapshot(context)?.second

    internal fun snapshot(context: Context): Pair<String, FloatArray>? = runCatching {
        val bytes = embeddingFile(context).inputStream().use { readBoundedBytes(it) }
        val values = NpyFloat1D.decode(bytes, expectedLength = EMBEDDING_DIM) ?: return null
        bytes.voiceDigest() to values
    }.getOrNull()

    fun getMetadata(context: Context): VoiceCloneInfo? {
        val emb = embeddingFile(context)
        val id = snapshot(context)?.first ?: return null
        val fallback = VoiceCloneInfo(savedVoiceId = id, name = "Custom voice", createdAtMs = emb.lastModified(), durationSec = 0f)
        val mf = metaFile(context)
        if (!mf.exists()) return fallback
        return runCatching {
            val obj = JSONObject(mf.readText(Charsets.UTF_8))
            if (obj.has("savedVoiceId") && obj.optString("savedVoiceId") != id) return fallback
            VoiceCloneInfo(
                savedVoiceId = id,
                name = obj.optString("name", "Custom voice").ifBlank { "Custom voice" },
                createdAtMs = obj.optLong("createdAtMs", mf.lastModified()),
                durationSec = obj.optDouble("durationSec", 0.0).toFloat(),
            )
        }.getOrDefault(fallback)
    }

    fun saveEmbedding(context: Context, name: String, embedding: FloatArray, durationSec: Float = 0f) {
        require(embedding.size == EMBEDDING_DIM) { "Expected $EMBEDDING_DIM-d speaker embedding, got ${embedding.size}." }
        require(embedding.all { it.isFinite() }) { "Speaker embedding contains non-finite values." }
        val cleanName = name.trim().ifBlank { "Custom voice" }.take(48)
        val json = JSONObject()
            .put("name", cleanName)
            .put("createdAtMs", System.currentTimeMillis())
            .put("durationSec", durationSec.toDouble())
        val emb = embeddingFile(context)
        val mf = metaFile(context)
        val embTmp = File(emb.parentFile, "${emb.name}.stage")
        val metaTmp = File(mf.parentFile, "${mf.name}.tmp")
        try {
            val bytes = NpyFloat1D.encode(embedding)
            embTmp.writeBytes(bytes)
            val metadata = json.put("savedVoiceId", bytes.voiceDigest()).toString()
            metaTmp.writeText(metadata, Charsets.UTF_8)
            if (!metaTmp.renameTo(mf)) {
                mf.writeText(metadata, Charsets.UTF_8)
                metaTmp.delete()
            }
            if (!embTmp.renameTo(emb)) {
                emb.writeBytes(bytes)
                embTmp.delete()
            }
        } finally {
            if (embTmp.exists()) runCatching { embTmp.delete() }
            if (metaTmp.exists()) runCatching { metaTmp.delete() }
        }
    }

    fun importNpyBytes(context: Context, name: String, bytes: ByteArray): VoiceCloneInfo {
        val emb = NpyFloat1D.decode(bytes, expectedLength = EMBEDDING_DIM)
            ?: throw IllegalArgumentException("Invalid speaker embedding file (expected 192-d float32 .npy).")
        saveEmbedding(context, name, emb, durationSec = 0f)
        return checkNotNull(getMetadata(context))
    }

    fun clear(context: Context) {
        val meta = metaFile(context)
        if (meta.exists() && !meta.delete() && meta.exists()) {
            throw IllegalStateException("Could not delete saved voice metadata.")
        }
        val emb = embeddingFile(context)
        if (emb.exists() && !emb.delete() && emb.exists()) {
            throw IllegalStateException("Could not delete saved voice profile.")
        }
    }

    /**
     * Extracts and persists a 192-d speaker embedding from raw mono float32 PCM (`sampleRate` = 16000 or 44100 Hz)
     * using the installed `spk-encoder.gguf`.
     */
    fun extractAndSaveFromPcm(
        context: Context,
        name: String,
        pcmMono: FloatArray,
        sampleRate: Int,
    ): VoiceCloneInfo {
        val spkFile = ModelCatalog.installedAssetFile(context, ModelCatalog.ZONOS3_MINI_TTS_ID, ModelCatalog.ZONOS3_SPK_ENCODER_FILE)
        check(spkFile.exists()) { "Download ZONOS3-Mini Voice Clone in AI & Models first." }
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        if (am != null) {
            val mem = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(mem)
            check(!mem.lowMemory && mem.availMem >= mem.threshold + 128L * 1024L * 1024L) {
                "Not enough free memory to extract voice profile right now."
            }
        }
        val targetRate = if (sampleRate == 44100 || sampleRate == 16000) sampleRate else 16000
        val resampled = if (sampleRate == targetRate) {
            pcmMono
        } else {
            // Use the band-limited PcmResampler (16 kHz output) so 48 kHz recordings never alias.
            val r = dev.mandel.layer.inference.asr.PcmResampler(sampleRate, 1)
            r.processMono(pcmMono) + r.flush()
        }
        val prepared = normalizeAndPrepare(resampled, targetRate)
        require(prepared.size >= targetRate) { "Audio clip is too short — record or pick at least 2 seconds of speech." }
        val emb = Zonos3Native.extractSpeakerEmbedding(spkFile.absolutePath, prepared, targetRate)
            ?: throw IllegalStateException("Failed to extract voice embedding.")
        val durSec = prepared.size.toFloat() / targetRate.toFloat()
        saveEmbedding(context, name, emb, durationSec = durSec)
        return checkNotNull(getMetadata(context))
    }

    private const val MAX_NPY_BYTES = 16 * 1024

    internal fun readBoundedBytes(input: java.io.InputStream, maxBytes: Int = MAX_NPY_BYTES): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            require(total <= maxBytes) { "Voice embedding file is too large (must be a 192-d float32 .npy)." }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /**
     * Decodes a user-selected audio file (WAV, M4A, MP3, OGG, FLAC, or raw `.npy` embedding) from a content [uri]
     * and saves the resulting 192-d speaker embedding.
     */
    fun importFromUri(context: Context, uri: Uri, displayName: String): VoiceCloneInfo {
        val cleanLabel = displayName.substringBeforeLast('.').ifBlank { "Custom voice" }
        if (displayName.endsWith(".npy", ignoreCase = true)) {
            val bytes = context.contentResolver.openInputStream(uri)?.use { readBoundedBytes(it) }
                ?: throw IllegalStateException("Could not open selected file.")
            return importNpyBytes(context, cleanLabel, bytes)
        }
        val (pcm, sr) = decodeAudioUriToMonoFloat(context, uri)
        return extractAndSaveFromPcm(context, cleanLabel, pcm, sr)
    }

    /** Trim to at most 30 s and gently peak-normalize to -1 dBFS so quiet clips produce strong speaker vectors. */
    internal fun normalizeAndPrepare(samples: FloatArray, sampleRate: Int): FloatArray {
        val maxSamples = sampleRate * 30
        val slice = if (samples.size > maxSamples) samples.copyOf(maxSamples) else samples.copyOf()
        var peak = 0f
        for (v in slice) {
            val a = abs(v)
            if (a > peak) peak = a
        }
        if (peak in 1e-4f..0.85f) {
            val gain = min(0.89f / peak, 8.0f)
            for (i in slice.indices) slice[i] = (slice[i] * gain).coerceIn(-1f, 1f)
        }
        return slice
    }

    private fun decodeAudioUriToMonoFloat(context: Context, uri: Uri): Pair<FloatArray, Int> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIdx = i
                    format = f
                    break
                }
            }
            val audioFormat = format ?: throw IllegalArgumentException("No audio track found in selected file.")
            extractor.selectTrack(trackIdx)
            val mime = audioFormat.getString(MediaFormat.KEY_MIME)!!
            var sampleRate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = if (audioFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                audioFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            fun bytesPerSample(enc: Int): Int = when (enc) {
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_FLOAT -> 4
                AudioFormat.ENCODING_PCM_8BIT -> 1
                else -> throw IllegalArgumentException("Unsupported decoded PCM audio format ($enc).")
            }

            // Validate initial PCM encoding before allocating the native MediaCodec so invalid formats never leak it.
            var maxBytes = sampleRate * max(1, channels) * bytesPerSample(pcmEncoding) * 32
            val codec = MediaCodec.createDecoderByType(mime)
            val pcmOut = ByteArrayOutputStream()
            try {
                codec.configure(audioFormat, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                while (!outputDone && pcmOut.size() < maxBytes) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)!!
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                    when {
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)!!
                            if (info.size > 0) {
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val chunk = ByteArray(info.size)
                                outBuf.get(chunk)
                                pcmOut.write(chunk)
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val nf = codec.outputFormat
                            val nextSr = if (nf.containsKey(MediaFormat.KEY_SAMPLE_RATE)) nf.getInteger(MediaFormat.KEY_SAMPLE_RATE) else sampleRate
                            val nextCh = if (nf.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else channels
                            val nextEnc = if (nf.containsKey(MediaFormat.KEY_PCM_ENCODING)) nf.getInteger(MediaFormat.KEY_PCM_ENCODING) else pcmEncoding
                            val nextBps = bytesPerSample(nextEnc)
                            if (pcmOut.size() > 0 && (nextSr != sampleRate || nextCh != channels || nextEnc != pcmEncoding)) {
                                throw IllegalArgumentException("Mid-stream audio format change is not supported for voice cloning.")
                            }
                            sampleRate = nextSr
                            channels = nextCh
                            pcmEncoding = nextEnc
                            maxBytes = sampleRate * max(1, channels) * nextBps * 32
                        }
                    }
                }
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }

            val raw = pcmOut.toByteArray()
            val mono = decodePcmToMonoFloat(raw, max(1, channels), pcmEncoding)
            return mono to sampleRate
        } finally {
            runCatching { extractor.release() }
        }
    }

    internal fun decodePcmToMonoFloat(raw: ByteArray, channels: Int, pcmEncoding: Int): FloatArray {
        val ch = max(1, channels)
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_16BIT -> {
                val frameCount = raw.size / (2 * ch)
                val shorts = ShortArray(frameCount * ch)
                ByteBuffer.wrap(raw, 0, shorts.size * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                FloatArray(frameCount) { i ->
                    var sum = 0f
                    for (c in 0 until ch) sum += shorts[i * ch + c] / 32768f
                    sum / ch
                }
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val frameCount = raw.size / (4 * ch)
                val floats = FloatArray(frameCount * ch)
                ByteBuffer.wrap(raw, 0, floats.size * 4).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats)
                FloatArray(frameCount) { i ->
                    var sum = 0f
                    for (c in 0 until ch) sum += floats[i * ch + c].coerceIn(-1f, 1f)
                    sum / ch
                }
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val frameCount = raw.size / ch
                FloatArray(frameCount) { i ->
                    var sum = 0f
                    for (c in 0 until ch) sum += ((raw[i * ch + c].toInt() and 0xFF) - 128) / 128f
                    sum / ch
                }
            }
            else -> throw IllegalArgumentException("Unsupported decoded PCM audio format ($pcmEncoding).")
        }
    }
}
