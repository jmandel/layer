package dev.mandel.layer.helm.call

import android.os.ParcelFileDescriptor
import dev.mandel.layer.helm.Phone
import dev.mandel.layer.helm.server.IHelmServer
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

data class DuplexAudioPipes(val rxIn: InputStream, val txOut: OutputStream) : Closeable {
    override fun close() {
        try { rxIn.close() } finally { txOut.close() }
    }
}

interface CallTransport {
    val capabilities: CallCapabilities
    val state: StateFlow<CallState>
    suspend fun open(callId: String, number: String): DuplexAudioPipes
    suspend fun setControl(control: AudioControl)
    suspend fun hangup()
}

/** One instance per call. The caller redeems the dial grant before opening. */
class CellularCallTransport : CallTransport {
    override val capabilities = CallCapabilities(localMonitor = false)
    private val status = MutableStateFlow(CallState.PREPARING)
    override val state: StateFlow<CallState> = status
    private lateinit var server: IHelmServer
    private lateinit var id: String
    private var observer: Job? = null
    private var pipes: DuplexAudioPipes? = null

    @Synchronized private fun update(value: String) {
        val next = CallState.valueOf(value.uppercase())
        if (next.ordinal > status.value.ordinal) status.value = next
        if (status.value == CallState.ENDED) observer?.cancel()
    }

    override suspend fun open(callId: String, number: String): DuplexAudioPipes {
        check(status.value == CallState.PREPARING)
        val normalized = DialPolicy.normalize(number)
        require(!normalized.startsWith(TEST_PREFIX)) { "Virtual lines require the test exchange" }
        server = checkNotNull(Phone.server.value) { "HelmServer unavailable" }
        id = callId
        status.value = CallState.DIALING
        observer = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                Phone.callEvents.collect { if (it.callId == id) update(it.state) }
            }
            Phone.server.collect { if (it !== server) update("Ended") }
        }
        try {
            return withContext(Dispatchers.IO) {
                val pair = checkNotNull(server.callOpen(id, normalized)) {
                    JSONObject(server.callState(id)).getString("detail")
                }
                val audio = DuplexAudioPipes(
                    ParcelFileDescriptor.AutoCloseInputStream(pair[0]),
                    ParcelFileDescriptor.AutoCloseOutputStream(pair[1]),
                )
                pipes = audio
                val snapshot = JSONObject(server.callState(id))
                update(snapshot.getString("state"))
                check(status.value == CallState.ACTIVE) { snapshot.getString("detail") }
                audio
            }
        } catch (e: Exception) {
            if (pipes == null) update("Ended")
            else withContext(NonCancellable) { runCatching { hangup() } }
            throw e
        }
    }

    override suspend fun setControl(control: AudioControl) = withContext(Dispatchers.IO) {
        val result = server.callSetControl(id, control.agentOutput, control.agentListen, control.localMic)
        update(JSONObject(result).getString("state"))
    }

    override suspend fun hangup() = withContext(Dispatchers.IO) {
        try {
            if (::server.isInitialized && status.value != CallState.ENDED) server.callHangup(id)
        } finally {
            update("Ended")
            pipes?.close()
        }
        Unit
    }
}

class LoopbackCallTransport : CallTransport {
    override val capabilities = CallCapabilities(localMonitor = false)
    private val status = MutableStateFlow(CallState.PREPARING)
    override val state: StateFlow<CallState> = status
    @Volatile private var control = AudioControl()
    private val rx = PipedInputStream(65536)
    private val tx = PipedInputStream(65536)
    private fun output(input: PipedInputStream, enabled: () -> Boolean) =
        object : PipedOutputStream(input) {
            override fun write(b: Int) { if (enabled()) super.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (enabled()) { super.write(b, off, len); flush() }
            }
        }
    val remote = DuplexAudioPipes(tx, output(rx) { control.agentListen })
    private val local = DuplexAudioPipes(rx, output(tx) { control.agentOutput && !control.localMic })

    override suspend fun open(callId: String, number: String): DuplexAudioPipes {
        check(status.compareAndSet(CallState.PREPARING, CallState.ACTIVE))
        return local
    }

    override suspend fun setControl(control: AudioControl) { this.control = control }
    override suspend fun hangup() {
        status.value = CallState.ENDED
        local.close()
        remote.close()
    }
}
