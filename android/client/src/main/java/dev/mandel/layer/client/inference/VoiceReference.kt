package dev.mandel.layer.client.inference

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

/** Mono little-endian PCM16. The caller owns microphone permission and audio focus. */
object VoiceReference {
    const val RATE = 16_000
    const val MIN_BYTES = RATE * 2 * 3
    const val MAX_BYTES = RATE * 2 * 10

    @SuppressLint("MissingPermission")
    suspend fun record(
        stop: () -> Boolean,
        onLevel: suspend (elapsedMs: Int, rms: Float) -> Unit = { _, _ -> },
    ): ByteArray = withContext(Dispatchers.IO) {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val min = AudioRecord.getMinBufferSize(RATE, channel, format)
        check(min > 0) { "Microphone format unavailable." }
        val pcm = ByteArray(MAX_BYTES)
        val chunk = ShortArray(RATE / 20)
        var size = 0
        var audible = 0
        val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, channel, format, maxOf(min * 2, 6400))
        try {
            check(mic.state == AudioRecord.STATE_INITIALIZED) { "Could not initialize microphone." }
            ensureActive()
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Could not start microphone." }
            while (size < pcm.size && !stop()) {
                ensureActive()
                val n = mic.read(chunk, 0, minOf(chunk.size, (pcm.size - size) / 2))
                check(n > 0) { "Microphone read failed." }
                var energy = 0.0
                for (i in 0 until n) {
                    val sample = chunk[i].toInt()
                    energy += sample.toDouble() * sample
                    pcm[size++] = sample.toByte()
                    pcm[size++] = (sample shr 8).toByte()
                }
                val rms = sqrt(energy / n).toFloat() / 32768f
                if (rms > .003f) audible += n
                onLevel(size / 32, rms)
            }
            ensureActive()
            require(size >= MIN_BYTES) { "Speak for at least 3 seconds." }
            require(audible >= RATE / 4) { "Recording is too quiet. Try speaking closer to the microphone." }
            pcm.copyOf(size)
        } finally {
            runCatching { mic.stop() }
            mic.release()
        }
    }
}
