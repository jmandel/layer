package dev.mandel.layer.helm.call

import android.content.Context
import android.media.AudioFormat
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

interface SpeechSynthesizer : AutoCloseable {
    suspend fun warmUp() {}
    suspend fun speakToSink(
        text: String, generation: Long, itemId: String, sink: InterruptibleAudioSink,
    ): Boolean
    override fun close()
}

class AndroidTtsSynthesizer(context: Context, private val voiceRate: Float = 1f) : SpeechSynthesizer {
    private val cache = context.cacheDir
    private val ready = CompletableDeferred<Boolean>()
    private val engine = TextToSpeech(context.applicationContext) { ready.complete(it == TextToSpeech.SUCCESS) }
    private val mutex = Mutex()
    @Volatile private var current: CompletableDeferred<Boolean>? = null
    @Volatile private var closed = false

    override suspend fun speakToSink(
        text: String, generation: Long, itemId: String, sink: InterruptibleAudioSink,
    ): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!ready.await() || closed) return@withLock false
            val file = File.createTempFile("call-", ".wav", cache)
            val id = UUID.randomUUID().toString()
            val done = CompletableDeferred<Boolean>()
            current = done
            var streamed = false
            val resampler = MonoResampler()
            fun emit(bytes: ByteArray, rate: Int, channels: Int, encoding: Int) {
                require(channels > 0 && rate > 0)
                val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val width = when (encoding) {
                    AudioFormat.ENCODING_PCM_8BIT -> 1
                    AudioFormat.ENCODING_PCM_16BIT -> 2
                    AudioFormat.ENCODING_PCM_FLOAT -> 4
                    else -> error("Unsupported TTS encoding")
                }
                val samples = bytes.size / (channels * width)
                val pcm = ByteArray(samples * 2)
                repeat(samples) { i ->
                    var sum = 0
                    repeat(channels) {
                        sum += when (width) {
                            1 -> ((input.get().toInt() and 255) - 128) * 256
                            2 -> input.short.toInt()
                            else -> (input.float.coerceIn(-1f, 1f) * 32767).toInt()
                        }
                    }
                    pcm.putSample(i, sum / channels)
                }
                sink.offer(AudioChunk(generation, itemId, pcm16k = resampler.convert(pcm, rate)))
            }
            try {
                engine.setSpeechRate(voiceRate)
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    var rate = 0
                    var channels = 1
                    var encoding = AudioFormat.ENCODING_PCM_16BIT
                    override fun onStart(utteranceId: String) {}
                    override fun onBeginSynthesis(utteranceId: String, sampleRateInHz: Int, audioFormat: Int, channelCount: Int) {
                        if (utteranceId == id) {
                            rate = sampleRateInHz
                            channels = channelCount
                            encoding = audioFormat
                        }
                    }
                    override fun onAudioAvailable(utteranceId: String, audio: ByteArray) {
                        if (utteranceId == id && rate > 0 && audio.isNotEmpty() && !done.isCompleted) {
                            runCatching { emit(audio, rate, channels, encoding) }
                                .onSuccess { streamed = true }.onFailure { done.complete(false) }
                        }
                    }
                    override fun onDone(utteranceId: String) { if (utteranceId == id) done.complete(true) }
                    @Deprecated("TTS compatibility")
                    override fun onError(utteranceId: String) { if (utteranceId == id) done.complete(false) }
                    override fun onStop(utteranceId: String, interrupted: Boolean) {
                        if (utteranceId == id) done.complete(false)
                    }
                })
                if (closed || engine.synthesizeToFile(text, Bundle(), file, id) != TextToSpeech.SUCCESS)
                    return@withLock false
                val ok = done.await()
                if (ok && !streamed) readWav(file, ::emit)
                if (ok) sink.offer(AudioChunk(generation, itemId, pcm16k = ByteArray(0), endOfTurn = true))
                ok && generation == sink.generation
            } finally {
                if (!done.isCompleted) engine.stop()
                current = null
                file.delete()
            }
        }
    }

    private fun readWav(file: File, emit: (ByteArray, Int, Int, Int) -> Unit) {
        val data = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        fun tag() = String(ByteArray(4).also { data.get(it) }, Charsets.US_ASCII)
        require(tag() == "RIFF")
        data.int
        require(tag() == "WAVE")
        var rate = 0
        var channels = 0
        var encoding = 0
        while (data.remaining() >= 8) {
            val name = tag()
            val size = data.int
            require(size in 0..data.remaining())
            val end = data.position() + size
            if (name == "fmt ") {
                require(size >= 16 && data.short.toInt() == 1)
                channels = data.short.toInt()
                rate = data.int
                data.int
                data.short
                encoding = when (data.short.toInt()) {
                    8 -> AudioFormat.ENCODING_PCM_8BIT
                    16 -> AudioFormat.ENCODING_PCM_16BIT
                    else -> error("Unsupported WAV depth")
                }
            } else if (name == "data") {
                emit(ByteArray(size).also { data.get(it) }, rate, channels, encoding)
                return
            }
            data.position(end + size % 2)
        }
        error("Missing WAV data")
    }

    override fun close() {
        closed = true
        ready.complete(false)
        current?.complete(false)
        engine.stop()
        engine.shutdown()
    }
}
