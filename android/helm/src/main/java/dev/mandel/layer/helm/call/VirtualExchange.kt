package dev.mandel.layer.helm.call

import android.media.*
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

const val TEST_PREFIX = "+999"

sealed interface VirtualPeerSpec {
    data object Echo : VirtualPeerSpec
    data object ApexIvr : VirtualPeerSpec
    data object CedarDental : VirtualPeerSpec
    data object HoldTransfer : VirtualPeerSpec
    data class Scripted(
        val greeting: String, val dtmfRoutes: Map<String, String> = emptyMap(),
        val turns: List<String> = emptyList(), val holdSec: Int = 0,
    ) : VirtualPeerSpec
    data class Persona(
        val name: String, val systemPrompt: String, val openingLine: String,
        val ivrPrompt: String? = null, val ivrAcceptDigit: String? = null,
    ) : VirtualPeerSpec
    data class TcpBridge(
        val host: String = "127.0.0.1", val port: Int = 18400, val scenario: String = "cedar_dental",
    ) : VirtualPeerSpec
}

data class VirtualLineInfo(val number: String, val label: String, val spec: VirtualPeerSpec, val builtIn: Boolean)

class VirtualExchange(
    private val synthFactory: () -> SpeechSynthesizer = { error("Speech synthesis unavailable") },
    private val recognizer: PeerSpeechRecognizer? = null,
    private val llm: CallLlmClient? = null,
) {
    private val lines = listOf(
        VirtualLineInfo("+9995550100", "Echo & DTMF Test Line", VirtualPeerSpec.Echo, true),
        VirtualLineInfo("+9995550101", "Apex Health IVR Labyrinth", VirtualPeerSpec.ApexIvr, true),
        VirtualLineInfo("+9995550102", "Cedar Street Dental — Front Desk (Maya)", VirtualPeerSpec.CedarDental, true),
        VirtualLineInfo("+9995550103", "Hold & Cold-Transfer Stress Line", VirtualPeerSpec.HoldTransfer, true),
    ).associateByTo(linkedMapOf()) { it.number }

    @Synchronized fun directory() = lines.values.toList()

    @Synchronized fun allocate(label: String, spec: VirtualPeerSpec, number: String? = null): VirtualLineInfo {
        val key = number?.let(DialPolicy::normalize) ?: (200..999).firstOrNull { "+9995550$it" !in lines }
            ?.let { "+9995550$it" } ?: error("Test directory full")
        require(key.startsWith(TEST_PREFIX) && key !in lines)
        return VirtualLineInfo(key, label, spec, false).also { lines[key] = it }
    }

    @Synchronized fun release(number: String): Boolean {
        val key = DialPolicy.normalize(number)
        return lines[key]?.builtIn == false && lines.remove(key) != null
    }

    @Synchronized fun openTransport(number: String): CallTransport {
        val line = requireNotNull(lines[DialPolicy.normalize(number)]) { "Unknown virtual line" }
        return VirtualPeerTransport(line, synthFactory, recognizer, llm)
    }
}

class RoutingCallTransport(
    private val cellularFactory: () -> CallTransport, private val exchange: VirtualExchange,
) : CallTransport {
    @Volatile private var delegate: CallTransport? = null
    private val status = MutableStateFlow(CallState.PREPARING)
    override val state = status.asStateFlow()
    override val capabilities get() = delegate?.capabilities ?: CallCapabilities()
    private var observer: Job? = null

    override suspend fun open(callId: String, number: String): DuplexAudioPipes {
        val normalized = DialPolicy.normalize(number)
        val route = synchronized(this) {
            check(delegate == null && status.value == CallState.PREPARING)
            val next = if (normalized.startsWith(TEST_PREFIX)) exchange.openTransport(normalized) else cellularFactory()
            delegate = next
            observer = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
                next.state.first { value ->
                    status.update { if (it == CallState.ENDED) it else value }
                    value == CallState.ENDED
                }
            }
            next
        }
        return try {
            route.open(callId, normalized).also { status.update { if (it == CallState.ENDED) it else route.state.value } }
        } catch (e: Exception) {
            withContext(NonCancellable) { runCatching { hangup() } }
            throw e
        }
    }

    override suspend fun setControl(control: AudioControl) = checkNotNull(delegate).setControl(control)
    override suspend fun hangup() {
        val route = synchronized(this) {
            observer?.cancel()
            status.value = CallState.ENDED
            delegate
        }
        route?.hangup()
    }
}

internal class VirtualPeerTransport(
    private val line: VirtualLineInfo, private val synthFactory: () -> SpeechSynthesizer,
    private val recognizer: PeerSpeechRecognizer?, private val llm: CallLlmClient?,
) : CallTransport {
    private val status = MutableStateFlow(CallState.PREPARING)
    override val state = status.asStateFlow()
    override val capabilities = CallCapabilities()
    private val loop = LoopbackCallTransport()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val socket = if (line.spec is VirtualPeerSpec.TcpBridge) Socket() else null
    @Volatile private var control = AudioControl()

    override suspend fun setControl(control: AudioControl) {
        this.control = control
        loop.setControl(control)
    }

    override suspend fun open(callId: String, number: String): DuplexAudioPipes = withContext(Dispatchers.IO) {
        require(DialPolicy.normalize(number) == line.number)
        check(status.compareAndSet(CallState.PREPARING, CallState.DIALING))
        delay(150)
        check(status.compareAndSet(CallState.DIALING, CallState.RINGING))
        delay(350)
        val local = loop.open(callId, number)
        val spec = line.spec
        if (spec is VirtualPeerSpec.TcpBridge) {
            require(spec.scenario.matches(Regex("[a-zA-Z0-9_.-]+")))
            checkNotNull(socket).apply {
                connect(InetSocketAddress(spec.host, spec.port), 5000)
                tcpNoDelay = true
                getOutputStream().write("SCENARIO ${spec.scenario} ${line.number}\n".toByteArray())
            }
        }
        check(status.compareAndSet(CallState.RINGING, CallState.ACTIVE))
        scope.launch {
            try {
                if (socket != null) bridge(socket) else runPeer(callId)
            } catch (e: Exception) {
                ensureActive() // EOF or a peer failure terminates this line only.
            } finally {
                withContext(NonCancellable) { hangup() }
            }
        }
        local
    }

    private suspend fun bridge(socket: Socket) = coroutineScope {
        launch { inputClock { socket.getOutputStream().write(it) } }
        Monitor().use { monitor ->
            val input = socket.getInputStream()
            val frame = ByteArray(640)
            while (isActive) {
                val n = input.read(frame)
                if (n < 0) break
                loop.remote.txOut.write(frame, 0, n)
                monitor.play(frame, n)
            }
        }
        coroutineContext.cancelChildren()
    }

    // Keep both ASR clocks advancing even when the corresponding TTS sink is idle.
    private suspend fun inputClock(send: (ByteArray) -> Unit) {
        val txMonitor = Monitor()
        var mic: AudioRecord? = null
        try {
            val input = loop.remote.rxIn
            while (currentCoroutineContext().isActive) {
                val frame = ByteArray(640)
                val count = minOf(frame.size, input.available())
                if (count > 0) input.read(frame, 0, count)
                if (control.localMic) {
                    txMonitor.close()
                    if (mic == null) {
                        mic = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                            .setAudioFormat(format(AudioFormat.CHANNEL_IN_MONO)).build()
                        mic.startRecording()
                    }
                    frame.fill(0)
                    check(mic.read(frame, 0, frame.size) >= 0)
                } else {
                    mic?.release()
                    mic = null
                    txMonitor.play(frame, frame.size)
                    delay(20)
                }
                send(frame)
            }
        } finally {
            txMonitor.close()
            mic?.release()
        }
    }

    private suspend fun runPeer(callId: String) = coroutineScope {
        PipedInputStream(8192).use { speech ->
            InterruptibleAudioSink(PipedOutputStream(speech)).use { sink ->
                synthFactory().use { synth ->
                    val runner = VirtualPeerRunner(callId, line, synth, sink, recognizer, llm)
                    val listener = launch { inputClock(runner::accept) }
                    val output = launch {
                        Monitor().use { monitor ->
                            while (isActive) {
                                val frame = ByteArray(640)
                                val count = minOf(frame.size, speech.available())
                                if (count > 0) speech.read(frame, 0, count)
                                loop.remote.txOut.write(frame)
                                monitor.play(frame, frame.size)
                                delay(20)
                            }
                        }
                    }
                    try {
                        runner.run()
                        while (speech.available() > 0) delay(20)
                        delay(600)
                    } finally {
                        listener.cancelAndJoin()
                        output.cancelAndJoin()
                    }
                }
            }
        }
    }

    private fun format(channel: Int) = AudioFormat.Builder().setSampleRate(16000)
        .setChannelMask(channel).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()

    private inner class Monitor : AutoCloseable {
        private var track: AudioTrack? = null
        private var failed = false
        fun play(frame: ByteArray, n: Int) {
            if (!control.monitor) return close()
            if (failed) return
            runCatching {
                val player = track ?: AudioTrack.Builder().setAudioFormat(format(AudioFormat.CHANNEL_OUT_MONO))
                    .setBufferSizeInBytes(8192).build().also { track = it; it.play() }
                player.write(frame, 0, n, AudioTrack.WRITE_NON_BLOCKING)
            }.onFailure { failed = true; close() }
        }
        override fun close() {
            track?.release()
            track = null
        }
    }

    override suspend fun hangup() {
        if (status.getAndUpdate { CallState.ENDED } == CallState.ENDED) return
        scope.cancel()
        try { socket?.close() } finally { loop.hangup() }
    }
}
