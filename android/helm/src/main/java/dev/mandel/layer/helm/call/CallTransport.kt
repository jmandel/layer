package dev.mandel.layer.helm.call

import android.os.ParcelFileDescriptor
import dev.mandel.layer.helm.Phone
import dev.mandel.layer.helm.server.IHelmServer
import java.io.DataInputStream
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

fun interface FramePort {
    /** Borrowed 20 ms frames. Fill tx before returning. */
    fun tick(seq: Long, rx: ShortArray, tx: ShortArray)
    fun levels(rx: Float, tx: Float) {}
    fun playoutStats(): PlayoutStats? = null
    /** The same frame once written to the phone line, with muted audio already silenced. */
    fun sent(seq: Long, rx: ShortArray, tx: ShortArray, rxRms: Float, txRms: Float) {}
}

interface CallLine {
    val capabilities: CallCapabilities
    val state: StateFlow<CallState>
    suspend fun open(callId: String, number: String, port: FramePort)
    suspend fun setControl(control: AudioControl)
    suspend fun flush(epoch: Long) {}
    /** Counters from the phone's audio path, if the line has one. Also valid just after the call. */
    suspend fun bridgeState(): JSONObject? = null
    suspend fun hangup()
}

/** One instance per call. The caller redeems the dial grant before opening. */
class CellularCallTransport : CallLine {
    override val capabilities = CallCapabilities(localMonitor = false)
    private val status = MutableStateFlow(CallState.PREPARING)
    override val state: StateFlow<CallState> = status
    private lateinit var server: IHelmServer
    private lateinit var id: String
    private var observer: Job? = null
    private var control: AudioControl? = null
    private val uplink = Mutex()
    private var rxIn: DataInputStream? = null
    private var txOut: ParcelFileDescriptor.AutoCloseOutputStream? = null

    @Synchronized private fun update(value: String) {
        val next = CallState.valueOf(value.uppercase())
        if (next.ordinal > status.value.ordinal) status.value = next
        if (status.value == CallState.ENDED) observer?.cancel()
    }

    override suspend fun open(callId: String, number: String, port: FramePort) {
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
            withContext(Dispatchers.IO) {
                val pair = checkNotNull(server.callOpen(id, normalized)) {
                    JSONObject(server.callState(id)).getString("detail")
                }
                val input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(pair[0]))
                val output = ParcelFileDescriptor.AutoCloseOutputStream(pair[1])
                rxIn = input
                txOut = output
                val snapshot = JSONObject(server.callState(id))
                update(snapshot.getString("state"))
                check(status.value == CallState.ACTIVE) { snapshot.getString("detail") }
                CoroutineScope(Dispatchers.IO).launch {
                    val bytes = ByteArray(FRAME * 2)
                    val rx = ShortArray(FRAME)
                    val tx = ShortArray(FRAME)
                    var seq = 0L
                    try {
                        while (status.value == CallState.ACTIVE) {
                            input.readFully(bytes)
                            uplink.withLock {
                                // Keep preconnected audio queued until the initial controls are applied.
                                val mode = control ?: return@withLock
                                if (mode.agentListen) {
                                    for (i in rx.indices) rx[i] = bytes.sample(i).toShort()
                                } else rx.fill(0)
                                port.tick(seq, rx, tx)
                                if (!mode.agentOutput || mode.localMic) tx.fill(0)
                                val rxRms = rx.rms()
                                val txRms = tx.rms()
                                port.levels(rxRms, txRms)
                                tx.encode(bytes)
                                output.write(bytes)
                                port.sent(seq++, rx, tx, rxRms, txRms)
                            }
                        }
                    } catch (_: IOException) {
                        // EOF or local hangup.
                    } finally {
                        hangup()
                    }
                }
            }
        } catch (e: Exception) {
            if (rxIn == null) update("Ended")
            else withContext(NonCancellable) { runCatching { hangup() } }
            throw e
        }
    }

    override suspend fun setControl(control: AudioControl) = withContext(Dispatchers.IO) {
        uplink.withLock {
            this@CellularCallTransport.control = control
            val result = server.callSetControl(id, control.agentOutput, control.agentListen, control.localMic)
            update(JSONObject(result).getString("state"))
        }
    }

    override suspend fun flush(epoch: Long) = withContext(Dispatchers.IO) {
        // Order the cut after any in-flight tick/write, before the next sink pull.
        uplink.withLock {
            if (status.value == CallState.ACTIVE) update(JSONObject(server.callFlush(id, epoch)).getString("state"))
        }
    }

    // Never waits for the uplink, so polling cannot delay a frame or a flush.
    override suspend fun bridgeState(): JSONObject? = withContext(Dispatchers.IO) {
        if (::server.isInitialized) JSONObject(server.callState(id)) else null
    }

    override suspend fun hangup() = withContext(Dispatchers.IO) {
        try {
            if (::server.isInitialized && status.value != CallState.ENDED) server.callHangup(id)
        } finally {
            update("Ended")
            try { rxIn?.close() } finally { txOut?.close() }
        }
        Unit
    }
}
