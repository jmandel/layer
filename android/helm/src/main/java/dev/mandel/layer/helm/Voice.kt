package dev.mandel.layer.helm

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Dictation into the box, on the phone when it can. Main thread only.
 *
 * Keeps the [SpeechRecognizer] binder alive across cancel calls so Android System Intelligence
 * (`com.google.android.as`) reliably receives `onCancel()` and closes its `AudioRecord` instead of
 * leaking a zombie recorder on an immediate `destroy()` unbind race.
 */
class Voice(private val ctx: Context) {
    var listening by mutableStateOf(false)
        private set

    private var rec: SpeechRecognizer? = null
    private var session = 0
    private val main = Handler(Looper.getMainLooper())
    private val safetyStop = Runnable { stop() }

    private fun ensureRecognizer(): SpeechRecognizer? {
        rec?.let { return it }
        val created = when {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) -> SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
            SpeechRecognizer.isRecognitionAvailable(ctx) -> SpeechRecognizer.createSpeechRecognizer(ctx)
            else -> null
        } ?: return null
        rec = created
        return created
    }

    /** [onText] gets the words so far; its second argument is true for the last call. */
    fun start(onText: (String, Boolean) -> Unit) {
        stop()
        val r = ensureRecognizer() ?: return
        val mySession = ++session
        listening = true
        main.postDelayed(safetyStop, MAX_SESSION_MS)
        r.setRecognitionListener(object : RecognitionListener {
            private fun words(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            override fun onPartialResults(b: Bundle?) {
                if (session != mySession) return
                words(b).takeIf { it.isNotBlank() }?.let { onText(it, false) }
            }
            override fun onResults(b: Bundle?) {
                if (session != mySession) return
                finishSession()
                words(b).takeIf { it.isNotBlank() }?.let { onText(it, true) }
            }
            override fun onError(error: Int) {
                if (session != mySession) return
                stop()
            }
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        runCatching {
            r.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true),
            )
        }.onFailure {
            stop()
        }
    }

    private fun finishSession() {
        main.removeCallbacks(safetyStop)
        listening = false
        session++
    }

    /** Cancels any active or pending recognition without tearing down the binder mid-IPC. */
    fun stop() {
        main.removeCallbacks(safetyStop)
        val wasListening = listening
        listening = false
        session++
        if (wasListening) {
            rec?.let { r -> runCatching { r.cancel() } }
        }
    }

    /** Call from Activity.onDestroy() to cancel and release the recognizer binder. */
    fun release() {
        main.removeCallbacks(safetyStop)
        listening = false
        session++
        val r = rec ?: return
        rec = null
        runCatching { r.cancel() }
        runCatching { r.setRecognitionListener(null) }
        runCatching { r.destroy() }
    }

    companion object {
        private const val MAX_SESSION_MS = 60_000L
    }
}
