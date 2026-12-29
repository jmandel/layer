package dev.mandel.layer.helm.call

import android.media.*
import java.io.DataInputStream
import java.io.File
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

const val TEST_PREFIX = "+999"

sealed interface VirtualPeerSpec {
    sealed interface TimelineStep {
        data class PlayPcm(val pcm16k: ByteArray, val allowBargeIn: Boolean = false) : TimelineStep
        data class PlayTone(val hz: Int, val durationMs: Int) : TimelineStep
        data class Pause(val durationMs: Int) : TimelineStep
        data class WaitDtmf(val digit: Char, val timeoutMs: Long = 10_000L) : TimelineStep
        data class WaitSpeech(val minSpeechMs: Int = 200, val timeoutMs: Long = 10_000L) : TimelineStep
        data object Hangup : TimelineStep
    }
    data class Timeline(val steps: List<TimelineStep>) : VirtualPeerSpec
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

class VirtualExchange internal constructor(
    private val synthFactory: () -> SpeechSynthesizer = { error("Speech synthesis unavailable") },
    private val recognizer: PeerSpeechRecognizer? = null,
    private val liveVoice: LiveVoiceTransport? = null,
    private val liveVoiceProviders: () -> Set<String> = { emptySet() },
    private val recordingDir: File? = null,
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

    @Synchronized fun openLine(number: String): CallLine {
        val line = requireNotNull(lines[DialPolicy.normalize(number)]) { "Unknown virtual line" }
        return VirtualLine(line, synthFactory, recognizer, liveVoice, liveVoiceProviders, recordingDir)
    }
}

internal class VirtualLine(
    private val line: VirtualLineInfo, private val synthFactory: () -> SpeechSynthesizer,
    private val recognizer: PeerSpeechRecognizer?,
    private val liveVoice: LiveVoiceTransport?, private val liveVoiceProviders: () -> Set<String>,
    private val recordingDir: File?,
) : CallLine {
    private val status = MutableStateFlow(CallState.PREPARING)
    override val state = status.asStateFlow()
    override val capabilities = CallCapabilities()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val socket = if (line.spec is VirtualPeerSpec.TcpBridge) Socket() else null
    private val mic = dropOldest<ShortArray>(4)
    private val monitor = Monitor()
    private val peer = InterruptibleAudioSink()
    private val control = MutableStateFlow(AudioControl())
    private val rx = ShortArray(FRAME)
    private val silence = ShortArray(FRAME)
    private val tx = ShortArray(FRAME)
    private val bytes = ByteArray(FRAME * 2)
    @Volatile var recorder: CallDiagnosticsRecorder? = null
        private set

    override suspend fun setControl(control: AudioControl) {
        this.control.value = control
        if (!control.monitor) monitor.off()
    }

    override suspend fun open(callId: String, number: String, port: FramePort) = withContext(Dispatchers.IO) {
        require(DialPolicy.normalize(number) == line.number)
        check(status.compareAndSet(CallState.PREPARING, CallState.DIALING))
        delay(150)
        check(status.compareAndSet(CallState.DIALING, CallState.RINGING))
        delay(350)
        val spec = line.spec
        if (spec is VirtualPeerSpec.TcpBridge) {
            require(spec.scenario.matches(Regex("[a-zA-Z0-9_.-]+")))
            checkNotNull(socket).apply {
                connect(InetSocketAddress(spec.host, spec.port), 5000)
                tcpNoDelay = true
                getOutputStream().write("SCENARIO ${spec.scenario} ${line.number}\n".toByteArray())
            }
        }
        synchronized(this@VirtualLine) {
            check(status.compareAndSet(CallState.RINGING, CallState.ACTIVE))
            recorder = recordingDir?.let { CallDiagnosticsRecorder(it, callId) }
            recorder?.event("state") { put("state", "ACTIVE") }
        }
        scope.launch {
            try {
                coroutineScope {
                    monitor.start()
                    launch { readMic() }
                    if (socket != null) {
                        bridge(socket, port)
                    } else {
                        val synth = lazy(synthFactory)
                        val runner = VirtualPeerRunner(callId, line, synth, peer, recognizer, liveVoice, liveVoiceProviders)
                        val clock = launch { clock(port, runner::accept) }
                        try {
                            runner.run()
                            if (spec !is VirtualPeerSpec.Timeline) delay(600)
                        } finally {
                            clock.cancel()
                            if (synth.isInitialized()) synth.value.close()
                        }
                    }
                    coroutineContext.cancelChildren()
                }
            } catch (e: Exception) {
                if (isActive) recorder?.event("state") { put("error", e.javaClass.simpleName) }
            } finally {
                withContext(NonCancellable) { hangup() }
            }
        }
        Unit
    }

    private suspend fun bridge(socket: Socket, port: FramePort) = coroutineScope {
        val outgoing = dropOldest<ByteArray>(8)
        launch {
            socket.getOutputStream().use { out ->
                for (frame in outgoing) out.write(frame)
            }
        }
        launch { clock(port) { outgoing.trySend(it.copyOf()) } }
        DataInputStream(socket.getInputStream()).use { input ->
            val frame = ByteArray(FRAME * 2)
            while (isActive) {
                input.readFully(frame)
                peer.offer(AudioChunk(0, "bridge", pcm16k = frame))
            }
        }
        coroutineContext.cancelChildren()
    }

    private suspend fun clock(port: FramePort, send: (ByteArray) -> Unit) {
        val context = currentCoroutineContext()
        var seq = 0L
        var next = System.nanoTime()
        while (context.isActive) {
            val remaining = next - System.nanoTime()
            if (remaining > 0) {
                LockSupport.parkNanos(remaining)
                continue
            }
            if (remaining < -100_000_000L) next = System.nanoTime()
            next += 20_000_000L
            tick(seq++, port, send)
        }
    }

    internal fun tick(seq: Long, port: FramePort, send: (ByteArray) -> Unit) {
        val mode = control.value
        peer.pull(rx)
        port.tick(seq, if (mode.agentListen) rx else silence, tx)
        when {
            mode.localMic -> (mic.tryReceive().getOrNull() ?: silence).copyInto(tx)
            !mode.agentOutput -> tx.fill(0)
        }
        tx.encode(bytes)
        send(bytes)
        if (mode.monitor) monitor.offer(rx, tx)
        val left = rx.rms()
        val right = tx.rms()
        port.levels(left, right)
        recorder?.frame(seq, rx, tx, left, right,
            if (seq % 50 == 49L) port.playoutStats() ?: peer.stats else null)
    }

    private suspend fun readMic() {
        while (currentCoroutineContext().isActive) {
            control.first { it.localMic }
            val record = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(format(AudioFormat.CHANNEL_IN_MONO)).build()
            try {
                record.startRecording()
                while (currentCoroutineContext().isActive && control.value.localMic) {
                    val frame = ShortArray(FRAME)
                    val n = record.read(frame, 0, FRAME, AudioRecord.READ_BLOCKING)
                    check(n > 0)
                    mic.trySend(frame)
                }
            } finally {
                record.release()
                while (mic.tryReceive().isSuccess) Unit
            }
        }
    }

    override suspend fun hangup() {
        synchronized(this) {
            if (status.getAndUpdate { CallState.ENDED } == CallState.ENDED) return
        }
        scope.cancel()
        runCatching { socket?.close() }
        monitor.close()
        peer.close()
        recorder?.apply {
            event("state") { put("state", "ENDED") }
            close()
        }
    }
}

private fun format(channel: Int) = AudioFormat.Builder().setSampleRate(16000)
    .setChannelMask(channel).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()

private class Monitor {
    private val frames = dropOldest<ShortArray?>(8)

    fun offer(rx: ShortArray, tx: ShortArray) {
        frames.trySend(ShortArray(FRAME) { (rx[it] + tx[it]).coerceIn(-32768, 32767).toShort() })
    }

    fun off() { frames.trySend(null) }
    fun close() { frames.close() }

    fun start() {
        thread(name = "helm-call-monitor", isDaemon = true) {
            var track: AudioTrack? = null
            try {
                runBlocking {
                    for (frame in frames) {
                        if (frame == null) {
                            track?.release()
                            track = null
                            continue
                        }
                        val player = track ?: AudioTrack.Builder().setAudioFormat(format(AudioFormat.CHANNEL_OUT_MONO))
                            .setBufferSizeInBytes(16384).build().also { track = it; it.play() }
                        player.write(frame, 0, frame.size, AudioTrack.WRITE_BLOCKING)
                    }
                }
            } catch (_: Exception) {
                frames.cancel()
            } finally {
                track?.release()
            }
        }
    }
}
