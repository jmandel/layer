package dev.mandel.layer.helm

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Dictation into the box, on the phone when it can. Main thread only. */
class Voice(private val ctx: Context) {
    var listening by mutableStateOf(false)
        private set
    private var rec: SpeechRecognizer? = null

    /** [onText] gets the words so far; its second argument is true for the last call. */
    fun start(onText: (String, Boolean) -> Unit) {
        stop()
        val r = when {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx) -> SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
            SpeechRecognizer.isRecognitionAvailable(ctx) -> SpeechRecognizer.createSpeechRecognizer(ctx)
            else -> return
        }
        rec = r
        listening = true
        r.setRecognitionListener(object : RecognitionListener {
            private fun words(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            override fun onPartialResults(b: Bundle?) { words(b).takeIf { it.isNotBlank() }?.let { onText(it, false) } }
            override fun onResults(b: Bundle?) { stop(); words(b).takeIf { it.isNotBlank() }?.let { onText(it, true) } }
            override fun onError(error: Int) = stop()
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true),
        )
    }

    fun stop() {
        listening = false
        rec?.destroy()
        rec = null
    }
}
