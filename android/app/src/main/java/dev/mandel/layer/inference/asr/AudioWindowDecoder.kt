package dev.mandel.layer.inference.asr

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.inference.AudioRange
import kotlinx.coroutines.CancellationException
import java.io.Closeable
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToLong

data class DecodedAudioWindow(
    val requestedRange: AudioRange,
    val actualStartMs: Long,
    val actualEndMs: Long,
    val samples16k: FloatArray,
    val reachedEof: Boolean,
)

/**
 * Seekable window decoder backed by Android's platform `MediaExtractor` + `MediaCodec`.
 *
 * Reads directly from a read-only `ParcelFileDescriptor` without ever loading the full audio file
 * into memory, downmixes + resamples to 16 kHz mono float32 PCM via [PcmResampler], reuses the
 * open decoder across sequential windows, and falls back to sequential forward decode if a file
 * is poorly seekable.
 */
class AudioWindowDecoder(
    private val fd: ParcelFileDescriptor,
) : Closeable {
    private val extractor = MediaExtractor()
    private var codec: MediaCodec? = null
    private var trackIndex: Int = -1
    private var sampleRate: Int = 16_000
    private var channelCount: Int = 1
    private var pcmEncoding: Int = AudioFormat.ENCODING_PCM_16BIT
    private var resampler: PcmResampler? = null
    private var pcmScratch: ByteArray = ByteArray(0)

    private var hasPositioned: Boolean = false
    private var inputEosQueued: Boolean = false
    private var currentCursorUs: Long = 0L
    private var closed: Boolean = false

    val mime: String
    val durationMs: Long?

    init {
        try {
            extractor.setDataSource(fd.fileDescriptor)
            var foundIdx = -1
            var foundFormat: MediaFormat? = null
            var foundMime = ""
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val m = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("audio/")) {
                    foundIdx = i
                    foundFormat = fmt
                    foundMime = m
                    break
                }
            }
            if (foundIdx < 0 || foundFormat == null) {
                throw UnsupportedAudioException("No supported audio track found in file.")
            }

            trackIndex = foundIdx
            mime = foundMime
            extractor.selectTrack(trackIndex)

            durationMs = if (foundFormat.containsKey(MediaFormat.KEY_DURATION)) {
                val us = foundFormat.getLong(MediaFormat.KEY_DURATION)
                if (us > 0L) (us + 500L) / 1_000L else null
            } else {
                null
            }

            sampleRate = if (foundFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                foundFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
            } else {
                16_000
            }
            channelCount = if (foundFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                foundFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else {
                1
            }
            pcmEncoding = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                foundFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)
            ) {
                foundFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            val dec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (t: Throwable) {
                throw UnsupportedAudioException("No decoder available on this device for $mime.", t)
            }
            try {
                dec.configure(foundFormat, null, null, 0)
                dec.start()
            } catch (t: Throwable) {
                runCatching { dec.release() }
                throw UnsupportedAudioException("Couldn't start audio decoder for $mime.", t)
            }
            codec = dec
            resampler = PcmResampler(sampleRate, channelCount, PcmResampler.TARGET_SAMPLE_RATE)
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    fun decodeWindow(
        range: AudioRange,
        isCancelled: () -> Boolean,
    ): DecodedAudioWindow {
        check(!closed) { "AudioWindowDecoder is closed." }
        val dec = codec ?: throw IllegalStateException("Decoder not initialized.")
        val startUs = range.startMs * 1_000L
        val endUs = range.endMs * 1_000L

        val canReuseSequential = hasPositioned &&
            !inputEosQueued &&
            abs(startUs - currentCursorUs) <= SEQUENTIAL_REUSE_TOLERANCE_US

        val collected = FloatArrayBuilder(
            initialCapacity = (((range.durationMs * PcmResampler.TARGET_SAMPLE_RATE) / 1000L)
                .toInt()
                .coerceIn(16_000, MAX_WINDOW_SAMPLES)),
        )
        val bufferInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var reachedEof = false
        var lastPtsUs = startUs
        var firstKeptUs = -1L

        try {
            if (!canReuseSequential) {
                seekAndFlush(dec, startUs)
            }

            var lastProgressNs = System.nanoTime()

            while (!outputDone) {
                if (isCancelled()) throw CancellationException("Audio decoding cancelled")

                var madeProgress = false

                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(0L)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val read = extractor.readSampleData(inBuf, 0)
                            if (read < 0) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                                inputEosQueued = true
                            } else {
                                val pts = extractor.sampleTime.coerceAtLeast(0L)
                                dec.queueInputBuffer(inIdx, 0, read, pts, 0)
                                extractor.advance()
                            }
                            madeProgress = true
                        }
                    }
                }

                // Use 0 µs timeout whenever input made progress so MediaCodec pumps back-to-back
                // frames with zero artificial waits; block briefly only when both ends are idle.
                val outTimeoutUs = if (madeProgress) 0L else IDLE_DEQUEUE_TIMEOUT_US
                val outIdx = dec.dequeueOutputBuffer(bufferInfo, outTimeoutUs)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        applyOutputFormat(dec.outputFormat)
                        madeProgress = true
                    }

                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // Continue draining until output arrives or stall timeout trips.
                    }

                    outIdx >= 0 -> {
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val size = bufferInfo.size
                        val ptsUs = bufferInfo.presentationTimeUs

                        if (size > 0 || isEos) {
                            madeProgress = true
                        }

                        if (size > 0) {
                            val outBuf = dec.getOutputBuffer(outIdx)
                            if (outBuf != null) {
                                val bytesPerSample = when (pcmEncoding) {
                                    AudioFormat.ENCODING_PCM_FLOAT -> 4
                                    AudioFormat.ENCODING_PCM_8BIT -> 1
                                    else -> 2
                                }
                                val frameBytes = channelCount * bytesPerSample
                                val frames = size / frameBytes
                                val bufDurUs = if (sampleRate > 0) (frames * 1_000_000L) / sampleRate else 0L
                                val bufEndUs = ptsUs + bufDurUs

                                if (bufEndUs > startUs && ptsUs < endUs) {
                                    val skipFrames = if (ptsUs < startUs) {
                                        (((startUs - ptsUs) * sampleRate) / 1_000_000L).toInt().coerceIn(0, frames)
                                    } else {
                                        0
                                    }
                                    val keepEndFrames = if (bufEndUs > endUs) {
                                        (((endUs - ptsUs) * sampleRate) / 1_000_000L).toInt().coerceIn(skipFrames, frames)
                                    } else {
                                        frames
                                    }
                                    val keepFrames = keepEndFrames - skipFrames
                                    if (keepFrames > 0) {
                                        if (firstKeptUs < 0L) {
                                            firstKeptUs = ptsUs + (skipFrames * 1_000_000L) / sampleRate
                                        }
                                        val sliceOffset = bufferInfo.offset + skipFrames * frameBytes
                                        val sliceBytes = keepFrames * frameBytes
                                        val resampled = decodeBufferTo16k(outBuf, sliceOffset, sliceBytes)
                                        val remainingCap = MAX_WINDOW_SAMPLES - collected.size
                                        if (remainingCap > 0 && resampled.isNotEmpty()) {
                                            collected.append(resampled, minOf(resampled.size, remainingCap))
                                        }
                                    }
                                }
                                lastPtsUs = maxOf(lastPtsUs, bufEndUs)
                                currentCursorUs = bufEndUs
                                hasPositioned = true
                            }
                        }

                        dec.releaseOutputBuffer(outIdx, false)

                        if (isEos) {
                            reachedEof = true
                            outputDone = true
                        } else if (lastPtsUs >= endUs || collected.size >= MAX_WINDOW_SAMPLES) {
                            outputDone = true
                        }
                    }
                }

                val nowNs = System.nanoTime()
                if (madeProgress) {
                    lastProgressNs = nowNs
                } else if (nowNs - lastProgressNs >= STALL_TIMEOUT_NS) {
                    throw UnsupportedAudioException("Audio decoder stalled while decoding $mime.")
                }
            }
        } catch (ce: CancellationException) {
            hasPositioned = false
            throw ce
        } catch (ue: UnsupportedAudioException) {
            throw ue
        } catch (e: MediaCodec.CodecException) {
            throw UnsupportedAudioException("Audio decoder failed for $mime.", e)
        } catch (e: IllegalArgumentException) {
            throw UnsupportedAudioException("Malformed or unsupported audio stream ($mime).", e)
        } catch (e: IllegalStateException) {
            throw UnsupportedAudioException("Audio decoder entered an invalid state for $mime.", e)
        }

        // Flush resampler tail only when we hit EOF or jumped non-sequentially; keep state across sequential windows.
        if (reachedEof) {
            val tail = resampler?.flush() ?: FloatArray(0)
            val remainingCap = MAX_WINDOW_SAMPLES - collected.size
            if (remainingCap > 0 && tail.isNotEmpty()) {
                collected.append(tail, minOf(tail.size, remainingCap))
            }
        }

        val samples = collected.toFloatArray()
        val actualStartMs = range.startMs
        val decodedDurMs = ((samples.size * 1_000.0) / PcmResampler.TARGET_SAMPLE_RATE).roundToLong()
        val actualEndMs = if (reachedEof) {
            val eofMs = maxOf(actualStartMs + decodedDurMs, (lastPtsUs + 500L) / 1_000L)
            minOf(range.endMs, eofMs).coerceAtLeast(actualStartMs)
        } else {
            range.endMs
        }

        return DecodedAudioWindow(
            requestedRange = range,
            actualStartMs = actualStartMs,
            actualEndMs = actualEndMs,
            samples16k = samples,
            reachedEof = reachedEof,
        )
    }

    private fun seekAndFlush(dec: MediaCodec, targetUs: Long) {
        extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val landedUs = extractor.sampleTime
        if (landedUs > targetUs + MAX_SEEK_OVERSHOOT_US && targetUs > 0L) {
            // Poorly seekable stream (e.g. VBR MP3 without Xing/VBRI table): decode from start.
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        }
        dec.flush()
        inputEosQueued = false
        resampler?.reset()
        hasPositioned = true
        currentCursorUs = extractor.sampleTime.coerceAtLeast(0L)
    }

    private fun applyOutputFormat(fmt: MediaFormat) {
        val newRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8_000)
        } else {
            sampleRate
        }
        val newCh = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
        } else {
            channelCount
        }
        val newEnc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
        ) {
            fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            pcmEncoding
        }
        if (newRate != sampleRate || newCh != channelCount || resampler == null) {
            sampleRate = newRate
            channelCount = newCh
            resampler = PcmResampler(sampleRate, channelCount, PcmResampler.TARGET_SAMPLE_RATE)
        }
        pcmEncoding = newEnc
    }

    private fun decodeBufferTo16k(buf: ByteBuffer, offset: Int, length: Int): FloatArray {
        val r = resampler ?: PcmResampler(sampleRate, channelCount).also { resampler = it }
        val dup = buf.duplicate()
        dup.position(offset)
        dup.limit(offset + length)
        if (pcmScratch.size < length) {
            pcmScratch = ByteArray(maxOf(length, pcmScratch.size * 2, 8_192))
        }
        val tmp = pcmScratch
        dup.get(tmp, 0, length)
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> r.processPcmFloatBytes(tmp, 0, length)
            AudioFormat.ENCODING_PCM_8BIT -> {
                val floats = FloatArray(length)
                for (i in 0 until length) {
                    floats[i] = ((tmp[i].toInt() and 0xFF) - 128) / 128.0f
                }
                r.processPcmFloat(floats, floats.size)
            }
            else -> r.processPcm16Bytes(tmp, 0, length)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { extractor.release() }
        resampler = null
        pcmScratch = ByteArray(0)
    }

    private class FloatArrayBuilder(initialCapacity: Int) {
        private var data = FloatArray(initialCapacity.coerceAtLeast(256))
        var size: Int = 0
            private set

        fun append(src: FloatArray, count: Int) {
            if (count <= 0) return
            val needed = size + count
            if (needed > data.size) {
                var newCap = data.size * 2
                while (newCap < needed) newCap *= 2
                data = data.copyOf(newCap)
            }
            System.arraycopy(src, 0, data, size, count)
            size = needed
        }

        fun toFloatArray(): FloatArray = if (size == data.size) data else data.copyOf(size)
    }

    class UnsupportedAudioException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

    companion object {
        private const val IDLE_DEQUEUE_TIMEOUT_US = 2_000L
        private const val STALL_TIMEOUT_NS = 5_000_000_000L
        private const val SEQUENTIAL_REUSE_TOLERANCE_US = 150_000L
        private const val MAX_SEEK_OVERSHOOT_US = 500_000L
        private const val MAX_WINDOW_SAMPLES = 90 * PcmResampler.TARGET_SAMPLE_RATE
    }
}
