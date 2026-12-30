package dev.mandel.layer.inference.live

import dev.mandel.layer.client.inference.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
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
import java.util.concurrent.TimeUnit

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

internal const val PROVIDER_RATE = 24_000

// Disable redirects so a credential-bearing handshake always stays on the configured endpoint.
internal val voiceClient = OkHttpClient.Builder()
    .followRedirects(false)
    .pingInterval(10, TimeUnit.SECONDS)
    .build()

/** One serialized session loop owns provider state, even across socket replacement. */
internal abstract class LiveVoiceBridge(
    private val factory: WebSocket.Factory,
    private val request: Request,
    protected val model: String,
    protected val voice: String,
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
        data object Eof : Input
        data object Disconnected : Input
        data object KeepAlive : Input
    }

    private val inputs = Channel<Input>(Channel.UNLIMITED)
    private val output = LiveVoiceOutbox()
    private var providerRate = PROVIDER_RATE
    private var downsample = PcmLiveResampler(providerRate, 16_000)
    protected var outputEpoch = 1L
        private set
    private var outputSeq = 0L
    protected var hasTurnAudio = false
        private set
    private var eofDeadline: Long? = null
    private var nextWarning = System.nanoTime()
    private lateinit var socket: WebSocket
    protected var ready = false
        private set
    private var terminal: LiveVoiceEvent? = null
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
    protected open fun onInputEof() {}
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

    protected fun applyOptions(raw: String, target: JSONObject, allowed: (String, Any) -> Boolean) {
        val options = runCatching { JSONObject(raw) }.getOrNull() ?: return
        fun copy(source: JSONObject, dest: JSONObject, prefix: String) {
            for (key in source.keys()) {
                val value = source.get(key)
                val path = prefix + key
                if ('.' in key || !allowed(path, value)) {
                    logWarn("Ignoring voice option $path")
                } else if (value is JSONObject) {
                    val child = dest.optJSONObject(key) ?: JSONObject()
                    copy(value, child, "$path.")
                    if (child.length() > 0) dest.put(key, child)
                } else dest.put(key, value)
            }
        }
        copy(options, target, "")
    }

    protected fun send(o: JSONObject) {
        if (!socket.send(o.toString())) {
            logWarn("send dropped on closing socket ($model)")
        }
    }

    protected fun play(data: String, rate: Int = PROVIDER_RATE) {
        if (eofDeadline != null || terminal != null) return
        if (rate != providerRate) {
            logWarn("output audio changed from $providerRate to $rate Hz ($model)")
            // At the wrong rate speech is garbled. End the session with a reason instead.
            if (rate !in PcmLiveResampler.RATES) return fail(message = "Voice provider sent unsupported $rate Hz audio.")
            providerRate = rate
            downsample = PcmLiveResampler(rate, 16_000)
        }
        val pcm = downsample.convert(Base64.getDecoder().decode(data))
        if (pcm.isNotEmpty()) {
            if (!loggedRx) {
                loggedRx = true
                logInfo("first output audio chunk (${pcm.size}B @16kHz) from $model")
            }
            hasTurnAudio = true
            output.enqueue(LiveVoicePacket(TYPE_AUDIO_OUT, outputEpoch, ++outputSeq, pcm))
        }
    }

    protected fun emit(event: LiveVoiceEvent) = output.enqueue(LiveVoicePacket.event(event))

    protected fun resetOutputResampler() {
        downsample = PcmLiveResampler(providerRate, 16_000)
    }

    protected fun bargeIn() {
        outputEpoch++
        hasTurnAudio = false
        resetOutputResampler()
        active.remove("AGENT")?.let {
            emit(LiveVoiceEvent.TranscriptDelta(it.id, ++it.rev, "AGENT", it.text, "INTERRUPTED", System.currentTimeMillis()))
        }
        output.enqueue(LiveVoicePacket(TYPE_FLUSH, outputEpoch))
    }

    protected fun turnEnd() {
        hasTurnAudio = false
        output.enqueue(LiveVoicePacket(TYPE_TURN_END, outputEpoch, outputSeq))
    }

    protected fun started(id: String) {
        ready = true
        logInfo("ready ($model voice=$voice)")
        emit(LiveVoiceEvent.Ready(id.ifBlank { UUID.randomUUID().toString() }, model, voice))
        while (pending.isNotEmpty()) control(pending.removeFirst())
        while (reconnectAudio.isNotEmpty()) submitFrame(reconnectAudio.removeFirst())
        if (eofDeadline != null) onInputEof()
    }

    protected fun reconnect() {
        ready = false
        emit(LiveVoiceEvent.Reconnecting("goAway"))
        socket.close(1000, null)
        connect()
    }

    protected fun finish(event: LiveVoiceEvent = LiveVoiceEvent.Closed(if (eofDeadline == null) "remote" else "eof")) {
        if (terminal != null) return
        if (::socket.isInitialized) socket.close(1000, null)
        emit(event)
        terminal = event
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

    suspend fun run(channel: LiveVoiceChannel): LiveVoiceEvent = coroutineScope {
        val writer = launch(Dispatchers.IO) { output.writeTo(channel) }
        val reader = launch(Dispatchers.IO) {
            try {
                while (isActive) {
                    val packet = runInterruptible { channel.read() }
                    if (packet == null) {
                        inputs.send(Input.Disconnected)
                        break
                    }
                    inputs.send(when (packet.type) {
                        TYPE_AUDIO_IN -> Input.Audio(packet.payload)
                        TYPE_AUDIO_IN_EOF -> Input.Eof
                        TYPE_CONTROL -> Input.Control(JSONObject(packet.payload.decodeToString()))
                        else -> error("Invalid live voice input")
                    })
                }
            } catch (e: Exception) {
                // Closing the descriptor wakes a blocked Android read with an IOException.
                ensureActive()
                inputs.close(e)
            }
        }
        val timer = launch {
            while (true) {
                delay(15_000)
                inputs.send(Input.KeepAlive)
            }
        }
        try {
            try {
                session()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fail(InferenceErrorCode.ENGINE_FAILED)
            }
            output.close()
            writer.join()
            checkNotNull(terminal)
        } finally {
            if (terminal == null && ::socket.isInitialized) socket.cancel()
            reader.cancel()
            timer.cancel()
            runCatching { channel.close() }
            inputs.cancel()
        }
    }

    private suspend fun session() {
        connect()
        var setupDeadline = System.nanoTime() + 30_000_000_000L
        while (terminal == null) {
            currentCoroutineContext().ensureActive()
            val deadline = eofDeadline ?: setupDeadline.takeUnless { ready }
            val input = if (deadline == null) inputs.receive() else {
                val remaining = (deadline - System.nanoTime()) / 1_000_000
                withTimeoutOrNull(remaining) { inputs.receive() }
                    ?: return if (eofDeadline != null) finish() else fail(InferenceErrorCode.NETWORK)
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
                is Input.Audio -> if (!hold && eofDeadline == null) appendAudio(input.pcm)
                Input.Eof -> if (eofDeadline == null) {
                    eofDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500L)
                    if (frameSize > 0) submitFrame(frame.copyOf(frameSize))
                    frameSize = 0
                    if (ready) onInputEof()
                }
                Input.Disconnected -> finish()
                Input.KeepAlive -> if (ready && hold && eofDeadline == null) keepAlive()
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
    }

    private fun submitFrame(pcm: ByteArray) {
        if (ready) {
            if (socket.queueSize() > 256 * 1024L) {
                val now = System.nanoTime()
                if (now - nextWarning >= 0) {
                    nextWarning = now + 5_000_000_000L
                    logWarn("Dropping congested uplink audio ($model)")
                }
                return
            }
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
        var offset = 0
        while (offset < bytes.size) {
            val count = minOf(frame.size - frameSize, bytes.size - offset)
            bytes.copyInto(frame, frameSize, offset, offset + count)
            frameSize += count
            offset += count
            if (frameSize == frame.size) {
                submitFrame(frame)
                frameSize = 0
            }
        }
    }

    private class Utterance(val id: String) {
        var rev = 0
        var text = ""
    }

    private val active = mutableMapOf<String, Utterance>()

    protected fun transcript(speaker: String, text: String, final: Boolean = false, id: String = "") {
        if (eofDeadline != null && speaker == "AGENT" && speaker !in active) return
        if (text.isEmpty() && (!final || speaker !in active)) return
        val item = active.getOrPut(speaker) { Utterance(id.ifBlank { UUID.randomUUID().toString() }) }
        if (final) active.remove(speaker)
        item.text = if (final && text.isNotEmpty()) text else item.text + text
        emit(LiveVoiceEvent.TranscriptDelta(
            item.id, ++item.rev, speaker, item.text, if (final) "FINAL" else "PARTIAL", System.currentTimeMillis(),
        ))
    }
}
