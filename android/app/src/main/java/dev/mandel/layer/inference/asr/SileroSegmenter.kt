package dev.mandel.layer.inference.asr

import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.Closeable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

data class RawSpeechSpan(
    val startSample: Int,
    val endSample: Int,
)

data class SpeechChunk(
    val startMs: Long,
    val endMs: Long,
    val samples: FloatArray,
    /** Non-null when this chunk shares a forced-split overlap with the immediately preceding chunk. */
    val overlapStartMs: Long? = null,
    val overlapEndMs: Long? = null,
)

/**
 * Silero VAD speech segmenter backed by Sherpa-ONNX (`silero_vad.onnx`).
 *
 * Splits decoded 16 kHz mono windows at natural silences into 15–30s speech chunks suited for
 * Parakeet TDT offline decoding, using 1.5s overlap on forced splits for continuous monologues
 * and normalizing very quiet non-silent audio (mitigating `k2-fsa/sherpa-onnx#4024`).
 */
class SileroSegmenter(
    vadModelPath: String,
    private val sampleRate: Int = SAMPLE_RATE,
) : Closeable {
    private val vad: Vad

    init {
        val silero = SileroVadModelConfig(
            model = vadModelPath,
            threshold = SPEECH_THRESHOLD,
            minSilenceDuration = MIN_SILENCE_SEC,
            minSpeechDuration = MIN_SPEECH_SEC,
            windowSize = VAD_WINDOW_SAMPLES,
            maxSpeechDuration = MAX_VAD_SPEECH_SEC,
        )
        val cfg = VadModelConfig(
            sileroVadModelConfig = silero,
            sampleRate = sampleRate,
            numThreads = 1,
            provider = "cpu",
            debug = false,
        )
        vad = Vad(assetManager = null, config = cfg)
    }

    /**
     * Runs Silero VAD across [samples16k] (starting at [windowStartMs]) and returns pause-aligned
     * [SpeechChunk]s ready for recognition. Returns empty list for silence-only windows.
     */
    fun segment(samples16k: FloatArray, windowStartMs: Long): List<SpeechChunk> {
        if (samples16k.isEmpty()) return emptyList()

        vad.reset()
        val spans = ArrayList<RawSpeechSpan>()
        val frame = FloatArray(VAD_WINDOW_SAMPLES)

        var pos = 0
        while (pos < samples16k.size) {
            val take = min(VAD_WINDOW_SAMPLES, samples16k.size - pos)
            System.arraycopy(samples16k, pos, frame, 0, take)
            if (take < VAD_WINDOW_SAMPLES) {
                frame.fill(0f, take, VAD_WINDOW_SAMPLES)
            }
            vad.acceptWaveform(frame)
            drainVadSpans(spans, samples16k.size)
            pos += VAD_WINDOW_SAMPLES
        }
        vad.flush()
        drainVadSpans(spans, samples16k.size)
        vad.reset()

        if (spans.isEmpty()) return emptyList()
        return buildSpeechChunks(samples16k, spans, windowStartMs, sampleRate)
    }

    private fun drainVadSpans(out: MutableList<RawSpeechSpan>, totalSamples: Int) {
        while (!vad.empty()) {
            val seg = vad.front()
            vad.pop()
            val start = seg.start.toInt().coerceIn(0, totalSamples)
            val end = (start + seg.samples.size).coerceIn(start, totalSamples)
            if (end > start) {
                out += RawSpeechSpan(startSample = start, endSample = end)
            }
        }
    }

    override fun close() {
        runCatching { vad.release() }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val VAD_WINDOW_SAMPLES = 512 // 32 ms at 16 kHz
        const val SPEECH_THRESHOLD = 0.5f
        const val MIN_SPEECH_SEC = 0.2f
        const val MIN_SILENCE_SEC = 0.4f
        const val MAX_VAD_SPEECH_SEC = 30.0f

        const val TARGET_CHUNK_SAMPLES = 24 * SAMPLE_RATE
        const val MAX_ACCUMULATED_SAMPLES = 28 * SAMPLE_RATE
        const val FORCED_SPLIT_SAMPLES = 32 * SAMPLE_RATE
        const val FORCED_OVERLAP_SAMPLES = (1.5f * SAMPLE_RATE).toInt()
        const val PAD_SAMPLES = (0.2f * SAMPLE_RATE).toInt() // 200 ms padding

        private const val QUIET_FLOOR_PEAK = 1e-4f
        private const val QUIET_BOOST_THRESHOLD = 0.05f
        private const val QUIET_TARGET_PEAK = 0.25f

        /**
         * Pure Kotlin grouping/splitting of VAD spans into pause-aligned chunks with padding,
         * forced-split 1.5s overlap, and quiet-audio gain normalization.
         */
        internal fun buildSpeechChunks(
            samples16k: FloatArray,
            rawSpans: List<RawSpeechSpan>,
            windowStartMs: Long,
            sampleRate: Int = SAMPLE_RATE,
        ): List<SpeechChunk> {
            if (rawSpans.isEmpty() || samples16k.isEmpty()) return emptyList()

            val sorted = rawSpans
                .map {
                    RawSpeechSpan(
                        startSample = (it.startSample - PAD_SAMPLES).coerceAtLeast(0),
                        endSample = (it.endSample + PAD_SAMPLES).coerceAtMost(samples16k.size),
                    )
                }
                .filter { it.endSample > it.startSample }
                .sortedBy { it.startSample }

            if (sorted.isEmpty()) return emptyList()

            // Merge overlapping padded spans first.
            val merged = ArrayList<RawSpeechSpan>()
            var curStart = sorted[0].startSample
            var curEnd = sorted[0].endSample
            for (i in 1 until sorted.size) {
                val next = sorted[i]
                if (next.startSample <= curEnd) {
                    curEnd = max(curEnd, next.endSample)
                } else {
                    merged += RawSpeechSpan(curStart, curEnd)
                    curStart = next.startSample
                    curEnd = next.endSample
                }
            }
            merged += RawSpeechSpan(curStart, curEnd)

            // Accumulate short nearby utterances up to target/max duration.
            val grouped = ArrayList<RawSpeechSpan>()
            var grpStart = merged[0].startSample
            var grpEnd = merged[0].endSample
            for (i in 1 until merged.size) {
                val next = merged[i]
                val combinedLen = next.endSample - grpStart
                val currentLen = grpEnd - grpStart
                if (combinedLen <= MAX_ACCUMULATED_SAMPLES && currentLen < TARGET_CHUNK_SAMPLES) {
                    grpEnd = next.endSample
                } else {
                    grouped += RawSpeechSpan(grpStart, grpEnd)
                    grpStart = next.startSample
                    grpEnd = next.endSample
                }
            }
            grouped += RawSpeechSpan(grpStart, grpEnd)

            // Emit final SpeechChunks, splitting any span > FORCED_SPLIT_SAMPLES with 1.5s overlap.
            val chunks = ArrayList<SpeechChunk>()
            for (span in grouped) {
                val len = span.endSample - span.startSample
                if (len <= FORCED_SPLIT_SAMPLES) {
                    val slice = normalizeQuietAudio(samples16k.copyOfRange(span.startSample, span.endSample))
                    chunks += SpeechChunk(
                        startMs = windowStartMs + samplesToMs(span.startSample, sampleRate),
                        endMs = windowStartMs + samplesToMs(span.endSample, sampleRate),
                        samples = slice,
                    )
                } else {
                    var subStart = span.startSample
                    var isContinuation = false
                    while (subStart < span.endSample) {
                        val subEnd = min(span.endSample, subStart + FORCED_SPLIT_SAMPLES)
                        val slice = normalizeQuietAudio(samples16k.copyOfRange(subStart, subEnd))
                        val overlapStart = if (isContinuation) {
                            windowStartMs + samplesToMs(subStart, sampleRate)
                        } else {
                            null
                        }
                        val overlapEnd = if (isContinuation) {
                            windowStartMs + samplesToMs(min(subEnd, subStart + FORCED_OVERLAP_SAMPLES), sampleRate)
                        } else {
                            null
                        }
                        chunks += SpeechChunk(
                            startMs = windowStartMs + samplesToMs(subStart, sampleRate),
                            endMs = windowStartMs + samplesToMs(subEnd, sampleRate),
                            samples = slice,
                            overlapStartMs = overlapStart,
                            overlapEndMs = overlapEnd,
                        )
                        if (subEnd >= span.endSample) break
                        subStart = (subEnd - FORCED_OVERLAP_SAMPLES).coerceAtLeast(subStart + SAMPLE_RATE)
                        isContinuation = true
                    }
                }
            }
            return chunks
        }

        internal fun normalizeQuietAudio(samples: FloatArray): FloatArray {
            var peak = 0f
            for (s in samples) {
                val a = abs(s)
                if (a > peak) peak = a
            }
            if (peak <= QUIET_FLOOR_PEAK || peak >= QUIET_BOOST_THRESHOLD) {
                return samples
            }
            val gain = (QUIET_TARGET_PEAK / peak).coerceAtMost(20f)
            val out = FloatArray(samples.size)
            for (i in samples.indices) {
                out[i] = (samples[i] * gain).coerceIn(-1f, 1f)
            }
            return out
        }

        private fun samplesToMs(samples: Int, sampleRate: Int): Long =
            ((samples * 1_000.0) / sampleRate).roundToLong()
    }
}
