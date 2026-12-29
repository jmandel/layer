package dev.mandel.layer.inference.live

import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.LiveVoiceEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.UUID

internal fun json(vararg fields: Pair<String, Any>) = JSONObject().apply {
    for ((key, value) in fields) put(key, value)
}

internal fun array(vararg values: Any) = JSONArray(values.toList())

internal fun JSONArray?.objects() = sequence {
    val items = this@objects ?: return@sequence
    for (i in 0 until items.length()) items.optJSONObject(i)?.let { yield(it) }
}

internal fun JSONObject.firstText(vararg keys: String): String =
    keys.firstNotNullOfOrNull { (opt(it) as? String)?.takeIf(String::isNotEmpty) }.orEmpty()

internal class VoicePipes(
    val readAudio: suspend (ByteArray) -> Int,
    val readControl: suspend (ByteArray) -> Int,
    val writeAudio: suspend (ByteArray) -> Unit,
)

// Disable redirects so a credential-bearing handshake always stays on the configured endpoint.
internal val voiceClient = OkHttpClient.Builder().followRedirects(false).build()

/** One serialized session loop owns provider state, even across socket replacement. */
internal abstract class LiveVoiceBridge(
    private val factory: WebSocket.Factory,
    private val request: Request,
    protected val model: String,
    protected val voice: String,
    protected val emit: (LiveVoiceEvent) -> Unit,
) {
    private sealed interface Input {
        data class Server(
            val source: WebSocket,
            val message: String?,
            val failed: Boolean = false,
            val authFailed: Boolean = false,
            val detail: String = "",
        ) : Input
        data class Audio(val pcm: ByteArray) : Input
        data class Control(val command: JSONObject) : Input
        data object KeepAlive : Input
    }

    private val inputs = Channel<Input>(Channel.UNLIMITED)
    private val output = Channel<ByteArray>(Channel.UNLIMITED)
    private val downsample = PcmLiveResampler(24_000, 16_000)
    private lateinit var socket: WebSocket
    private val initialSetup = CompletableDeferred<Unit>()
    private var ready = false
    private var closed = false
    private var hold = false
    private var loggedTx = false
    private var loggedRx = false
    private val frame = ByteArray(1280) // 40 ms at 16 kHz
    private var frameSize = 0
    private val pending = ArrayDeque<JSONObject>()
    private val reconnectAudio = ArrayDeque<ByteArray>()

    protected abstract fun setup(): JSONObject
    protected abstract fun audio(pcm: ByteArray): JSONObject
    protected abstract fun message(o: JSONObject)
    protected abstract fun control(o: JSONObject)
    protected open fun beforeClose() {}
    protected open fun keepAlive() {}

    protected fun logInfo(msg: String) {
        val safe = msg.replace(Regex("key=[^&\\s]+"), "key=<redacted>")
            .replace(Regex("Bearer\\s+\\S+"), "Bearer <redacted>")
        runCatching { android.util.Log.i("LayerLiveVoice", safe) }
    }

    protected fun logWarn(msg: String) {
        val safe = msg.replace(Regex("key=[^&\\s]+"), "key=<redacted>")
            .replace(Regex("Bearer\\s+\\S+"), "Bearer <redacted>")
        runCatching { android.util.Log.w("LayerLiveVoice", safe) }
    }

    protected fun send(o: JSONObject) {
        if (!socket.send(o.toString())) {
            logWarn("send dropped on closing socket ($model)")
        }
    }

    protected fun play(data: String) {
        val pcm = downsample.convert(Base64.getDecoder().decode(data))
        if (pcm.isNotEmpty()) {
            if (!loggedRx) {
                loggedRx = true
                logInfo("first output audio chunk (${pcm.size}B @16kHz) from $model")
            }
            output.trySend(pcm)
        }
    }

    protected fun clearOutput() {
        while (output.tryReceive().isSuccess) Unit
    }

    protected fun started(id: String) {
        ready = true
        initialSetup.complete(Unit)
        logInfo("ready ($model voice=$voice)")
        emit(LiveVoiceEvent.Ready(id.ifBlank { UUID.randomUUID().toString() }, model, voice))
        while (pending.isNotEmpty()) control(pending.removeFirst())
        while (reconnectAudio.isNotEmpty()) send(audio(reconnectAudio.removeFirst()))
    }

    protected fun reconnect() {
        ready = false
        emit(LiveVoiceEvent.Reconnecting("goAway"))
        socket.close(1000, null)
        connect()
    }

    protected fun finish(event: LiveVoiceEvent = LiveVoiceEvent.Closed("remote")) {
        closed = true
        socket.close(1000, null)
        emit(event)
    }

    protected fun fail(
        code: InferenceErrorCode = InferenceErrorCode.PROVIDER_ERROR,
        message: String = "Live voice session failed.",
    ) = finish(LiveVoiceEvent.Failed(InferenceError(code, message)))

    private fun connect() {
        socket = factory.newWebSocket(request, object : WebSocketListener() {
            private fun post(event: Input.Server) {
                if (!inputs.trySend(event).isSuccess) inputs.close(IllegalStateException("Voice queue full"))
            }

            override fun onMessage(webSocket: WebSocket, text: String) = post(Input.Server(webSocket, text))
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onMessage(webSocket, bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                val failed = code != 1000 && code != 1001
                if (failed) logWarn("ws closing ($model): code=$code reason=$reason")
                val auth = code == 1008 && (reason.contains("API key", ignoreCase = true) ||
                    reason.contains("auth", ignoreCase = true) || reason.contains("permission", ignoreCase = true))
                post(Input.Server(webSocket, null, failed = failed, authFailed = auth, detail = "code=$code"))
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = onClosing(webSocket, code, reason)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val httpCode = response?.code
                logWarn("ws failure ($model): http=$httpCode err=${t.javaClass.simpleName}: ${t.message}")
                val auth = httpCode == 401 || httpCode == 403
                post(Input.Server(webSocket, null, failed = true, authFailed = auth, detail = "http=$httpCode"))
            }
        })
        // OkHttp queues this while the handshake is in progress.
        send(setup())
    }

    suspend fun run(pipes: VoicePipes) = coroutineScope {
        val writer = launch(Dispatchers.IO) {
            for (pcm in output) pipes.writeAudio(pcm)
        }
        val controls = launch(Dispatchers.IO) { readCommands(pipes) }
        val reader = launch(Dispatchers.IO) {
            initialSetup.await()
            val buffer = ByteArray(frame.size)
            while (true) {
                val n = pipes.readAudio(buffer)
                inputs.send(Input.Audio(buffer.copyOf(n.coerceAtLeast(0))))
                if (n <= 0) break
            }
        }
        val timer = launch {
            while (true) {
                delay(15_000)
                inputs.send(Input.KeepAlive)
            }
        }
        try {
            connect()
            var setupDeadline = System.nanoTime() + 30_000_000_000L
            while (!closed) {
                ensureActive()
                val input = if (ready) inputs.receive() else {
                    val remaining = (setupDeadline - System.nanoTime()) / 1_000_000
                    withTimeoutOrNull(remaining) { inputs.receive() } ?: return@coroutineScope fail(InferenceErrorCode.NETWORK)
                }
                when (input) {
                    is Input.Server -> if (input.source === socket) {
                        when {
                            input.authFailed -> fail(
                                InferenceErrorCode.SIGN_IN_REQUIRED,
                                "Voice provider rejected credentials (${input.detail}). Check Layer → AI & Models.",
                            )
                            input.failed -> fail(InferenceErrorCode.NETWORK)
                            input.message == null -> finish()
                            else -> {
                                message(JSONObject(input.message))
                                if (input.source !== socket) setupDeadline = System.nanoTime() + 30_000_000_000L
                            }
                        }
                    }
                    is Input.Audio -> if (!hold) appendAudio(input.pcm)
                    Input.KeepAlive -> if (ready && hold) keepAlive()
                    is Input.Control -> {
                        val o = input.command
                        when (o.optString("type")) {
                            "close" -> {
                                beforeClose()
                                finish(LiveVoiceEvent.Closed(o.optString("reason")))
                                continue
                            }
                            "phase" -> {
                                hold = o.optString("phase") == "HOLD"
                                if (hold) {
                                    frameSize = 0
                                    reconnectAudio.clear()
                                }
                            }
                        }
                        if (ready) control(o) else {
                            require(pending.size < 64)
                            pending.addLast(o)
                        }
                    }
                }
            }
        } finally {
            if (!closed && ::socket.isInitialized) socket.cancel()
            reader.cancel()
            controls.cancel()
            timer.cancel()
            writer.cancel()
            inputs.cancel()
            output.cancel()
        }
    }

    private fun submitFrame(pcm: ByteArray) {
        if (ready) {
            if (!loggedTx) {
                loggedTx = true
                logInfo("first input audio frame (${pcm.size}B @16kHz) to $model")
            }
            send(audio(pcm))
        } else {
            // Retain at most two seconds while the replacement socket negotiates setup.
            if (reconnectAudio.size == 50) reconnectAudio.removeFirst()
            reconnectAudio.addLast(pcm.copyOf())
        }
    }

    private fun appendAudio(bytes: ByteArray) {
        if (bytes.isEmpty()) {
            if (frameSize > 0) submitFrame(frame.copyOf(frameSize))
            return
        }
        val count = minOf(frame.size - frameSize, bytes.size)
        bytes.copyInto(frame, frameSize, 0, count)
        frameSize += count
        if (frameSize == frame.size) {
            submitFrame(frame)
            bytes.copyInto(frame, 0, count)
            frameSize = bytes.size - count
        }
    }

    private suspend fun readCommands(pipes: VoicePipes) {
        val buffer = ByteArray(4096)
        val line = java.io.ByteArrayOutputStream()
        while (true) {
            val n = pipes.readControl(buffer)
            if (n <= 0) break
            for (i in 0 until n) {
                if (buffer[i] == 10.toByte()) {
                    val command = runCatching { JSONObject(line.toString("UTF-8")) }.getOrNull()
                    line.reset()
                    if (command != null) inputs.send(Input.Control(command))
                } else {
                    require(line.size() < 64 * 1024)
                    line.write(buffer[i].toInt())
                }
            }
        }
    }

    private class Utterance(val id: String) {
        var rev = 0
        var text = ""
    }

    private val active = mutableMapOf<String, Utterance>()

    protected fun transcript(speaker: String, text: String, final: Boolean = false, id: String = "") {
        if (text.isEmpty() && (!final || speaker !in active)) return
        val item = active.getOrPut(speaker) { Utterance(id.ifBlank { UUID.randomUUID().toString() }) }
        if (final) active.remove(speaker)
        item.text = if (final && text.isNotEmpty()) text else item.text + text
        emit(LiveVoiceEvent.TranscriptDelta(
            item.id, ++item.rev, speaker, item.text, if (final) "FINAL" else "PARTIAL", System.currentTimeMillis(),
        ))
    }
}
