package dev.mandel.layer.helm.call

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import dev.mandel.layer.helm.Phone
import dev.mandel.layer.helm.server.IHelmServer
import java.io.DataInputStream
import java.io.IOException
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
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
    suspend fun attach(callId: String, agentOutput: Boolean, port: FramePort): Unit =
        throw UnsupportedOperationException("Attach requires a cellular call")
    suspend fun setControl(control: AudioControl)
    suspend fun flush(epoch: Long) {}
    /** Serializes after any in-flight uplink tick write so the last frame has entered the pipe. */
    suspend fun awaitUplinkWritten() {}
    /** Counters from the phone's audio path, if the line has one. Also valid just after the call. */
    suspend fun bridgeState(): JSONObject? = null
    suspend fun detach() { hangup() }
    suspend fun hangup()
}

/**
 * Speech-qualified automatic gain for quiet cellular downlink (e.g. Pixel earpiece volume 1/15
 * where TELEPHONY_RX sits ~16 dB below Bluetooth SCO). Tracks an adaptive noise floor so steady
 * line noise is never boosted, decays back toward unity after 300 ms of inactivity, freezes
 * upward adaptation during TX speech to avoid amplifying echo, and separates slow AGC from an
 * instantaneous peak limiter below -1.4 dBFS.
 */
internal class CellularRxLeveler(
    private val targetRms: Float = 0.068f,
    private val minGateRms: Float = 0.0040f,
    private val maxGain: Float = 12.0f,
    private val peakCeiling: Float = 0.85f,
    private val attackUp: Float = 0.35f,
    private val releaseDown: Float = 0.30f,
    private val hangoverFrames: Int = 15,
    private val decayRate: Float = 0.05f,
    private val txFreezeHangoverFrames: Int = 8,
) {
    var agcGain: Float = 1.0f
        private set
    var appliedGain: Float = 1.0f
        private set
    var noiseFloor: Float = 0.001f
        private set
    var speechActive = false
        private set
    private var quietFrames = 0
    private var echoFrames = 0

    fun reset() {
        agcGain = 1.0f
        appliedGain = 1.0f
        noiseFloor = 0.001f
        speechActive = false
        quietFrames = 0
        echoFrames = 0
    }

    fun process(frame: ShortArray, freezeUp: Boolean = false) {
        if (frame.isEmpty()) return
        var sumSq = 0.0
        var peak = 0
        for (sample in frame) {
            val v = sample.toInt()
            sumSq += v.toDouble() * v.toDouble()
            val a = abs(v)
            if (a > peak) peak = a
        }
        val rms = sqrt(sumSq / frame.size).toFloat() / 32768f
        val peakNorm = peak / 32768f

        // Keep both envelopes from rebounding between words or just after TX.
        val frozen = freezeUp || echoFrames > 0
        if (freezeUp) echoFrames = txFreezeHangoverFrames else if (echoFrames > 0) echoFrames--

        val enterGate = maxOf(minGateRms, noiseFloor * 2.3f)
        val exitGate = maxOf(minGateRms * 0.7f, noiseFloor * 2.0f)
        speechActive = if (speechActive) rms >= exitGate else rms >= enterGate

        if (!speechActive) {
            // Track ambient noise floor quickly downward and slowly upward on quiet frames.
            val floorAlpha = if (rms < noiseFloor) 0.15f else 0.02f
            noiseFloor = (noiseFloor + floorAlpha * (rms - noiseFloor)).coerceIn(0.0003f, 0.015f)
            if (++quietFrames > hangoverFrames) {
                agcGain += decayRate * (1.0f - agcGain)
            }
        } else {
            // Also track floor slowly upward while active so steady -48 dBFS line noise releases
            // instead of locking speechActive=true and climbing to maxGain forever.
            val activeFloorAlpha = if (rms < noiseFloor) 0.15f else 0.002f
            noiseFloor = (noiseFloor + activeFloorAlpha * (rms - noiseFloor)).coerceIn(0.0003f, 0.015f)
            quietFrames = 0
            val desired = (targetRms / rms).coerceIn(1.0f, maxGain)
            if (!frozen || desired < agcGain) {
                val alpha = if (desired > agcGain) attackUp else releaseDown
                agcGain += alpha * (desired - agcGain)
            }
        }
        agcGain = agcGain.coerceIn(1.0f, maxGain)

        val prevApplied = appliedGain
        val peakCap = if (peakNorm > 0f) peakCeiling / peakNorm else Float.POSITIVE_INFINITY
        val nextApplied = minOf(agcGain, peakCap, if (frozen) prevApplied else maxGain)
        appliedGain = nextApplied

        if (prevApplied == 1.0f && nextApplied == 1.0f && peakNorm <= peakCeiling) return
        val ceilingSample = (peakCeiling * 32768f).roundToInt()
        val step = (nextApplied - prevApplied) / frame.size
        var g = prevApplied
        for (i in frame.indices) {
            g += step
            val scaled = (frame[i] * g).roundToInt()
            val bounded = scaled.coerceIn(-ceilingSample, ceilingSample)
            frame[i] = bounded.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}

/** One instance per call. The caller redeems the dial grant before opening. */
class CellularCallTransport : CallLine {
    override val capabilities = CallCapabilities(localMonitor = false)
    private val status = MutableStateFlow(CallState.PREPARING)
    override val state: StateFlow<CallState> = status
    private lateinit var server: IHelmServer
    private lateinit var id: String
    private var observer: Job? = null
    @Volatile private var control: AudioControl? = null
    @Volatile private var attached = false
    private val uplink = Mutex()
    private var rxIn: DataInputStream? = null
    private var txOut: ParcelFileDescriptor.AutoCloseOutputStream? = null

    @Synchronized private fun update(value: String) {
        val next = CallState.valueOf(value.uppercase())
        if (next.ordinal > status.value.ordinal) status.value = next
        if (status.value == CallState.ENDED) observer?.cancel()
    }

    override suspend fun open(callId: String, number: String, port: FramePort) {
        val normalized = DialPolicy.normalize(number)
        require(!normalized.startsWith(TEST_PREFIX)) { "Virtual lines require the test exchange" }
        connect(callId, port, initialState = CallState.DIALING, attachMode = false) { srv ->
            srv.callOpen(callId, normalized)
        }
    }

    override suspend fun attach(callId: String, agentOutput: Boolean, port: FramePort) {
        connect(callId, port, initialState = CallState.PREPARING, attachMode = true) { srv ->
            srv.callAttach(callId, agentOutput)
        }
    }

    private suspend fun connect(
        callId: String,
        port: FramePort,
        initialState: CallState,
        attachMode: Boolean,
        openPipes: (IHelmServer) -> Array<ParcelFileDescriptor>?,
    ) {
        val srv = checkNotNull(Phone.server.value) { "HelmServer unavailable" }
        // Atomically bind identity and initial state under the same monitor as hangup()/detach()
        // so a concurrent teardown can never be overwritten.
        synchronized(this) {
            check(status.value == CallState.PREPARING) { "Call already ${status.value.name.lowercase()}" }
            server = srv
            id = callId
            attached = attachMode
            if (initialState != CallState.PREPARING) status.value = initialState
        }
        observer = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                Phone.callEvents.collect { if (it.callId == id) update(it.state) }
            }
            Phone.server.collect { if (it !== server) update("Ended") }
        }
        try {
            withContext(Dispatchers.IO) {
                val pair = checkNotNull(openPipes(server)) {
                    JSONObject(server.callState(id)).getString("detail")
                }
                val input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(pair[0]))
                val output = ParcelFileDescriptor.AutoCloseOutputStream(pair[1])
                rxIn = input
                txOut = output
                // Require non-blocking uplink writes so a stalled bridge pipe can never wedge the
                // uplink mutex and break barge-in flush ordering or hangup responsiveness.
                val txFd = pair[1].fileDescriptor
                try {
                    val flags = Os.fcntlInt(txFd, OsConstants.F_GETFL, 0)
                    Os.fcntlInt(txFd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
                } catch (e: ErrnoException) {
                    throw IOException("Failed to configure nonblocking uplink pipe", e)
                }
                val txPoll = arrayOf(StructPollfd().apply {
                    fd = txFd
                    events = OsConstants.POLLOUT.toShort()
                })
                fun writeUplinkFrame(frameBytes: ByteArray): Boolean {
                    // 640 B <= PIPE_BUF (4096 B), so each non-blocking pipe write is atomic (all or EAGAIN).
                    val deadlineNs = System.nanoTime() + 25_000_000L
                    while (true) {
                        try {
                            Os.write(txFd, frameBytes, 0, frameBytes.size)
                            return true
                        } catch (e: ErrnoException) {
                            if (e.errno == OsConstants.EINTR) continue
                            if (e.errno != OsConstants.EAGAIN) throw IOException("Uplink write failed", e)
                            val remMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                            if (remMs <= 0) return false // Drop stale 20 ms frame instead of wedging uplink mutex.
                            val ready = try {
                                Os.poll(txPoll, remMs)
                            } catch (pe: ErrnoException) {
                                if (pe.errno == OsConstants.EINTR) continue
                                throw IOException("Uplink poll failed", pe)
                            }
                            if (ready <= 0) return false
                            val revents = txPoll[0].revents.toInt()
                            if (revents and (OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL) != 0) {
                                throw IOException("Uplink pipe closed")
                            }
                        }
                    }
                }
                val snapshot = JSONObject(server.callState(id))
                update(snapshot.getString("state"))
                check(status.value == CallState.ACTIVE) { snapshot.getString("detail") }
                CoroutineScope(Dispatchers.IO).launch {
                    val bytes = ByteArray(FRAME * 2)
                    val rawRx = ShortArray(FRAME)
                    val rx = ShortArray(FRAME)
                    val tx = ShortArray(FRAME)
                    val silence = ShortArray(FRAME)
                    val rxLeveler = CellularRxLeveler()
                    var lastTxRms = 0f
                    var wasListening = false
                    var seq = 0L
                    try {
                        while (status.value == CallState.ACTIVE) {
                            input.readFully(bytes)
                            uplink.withLock {
                                // Keep preconnected audio queued until the initial controls are applied.
                                val mode = control ?: return@withLock
                                if (mode.agentListen) {
                                    if (!wasListening) rxLeveler.reset()
                                    wasListening = true
                                    for (i in rawRx.indices) {
                                        val s = bytes.sample(i).toShort()
                                        rawRx[i] = s
                                        rx[i] = s
                                    }
                                    rxLeveler.process(rx, freezeUp = lastTxRms > 0.015f)
                                } else {
                                    if (wasListening) rxLeveler.reset()
                                    wasListening = false
                                    rawRx.fill(0)
                                    rx.fill(0)
                                }
                                port.tick(seq, rx, tx)
                                if (!mode.agentOutput || mode.localMic) tx.fill(0)
                                val leveledRxRms = rx.rms()
                                val rawRxRms = rawRx.rms()
                                val txRms = tx.rms()
                                tx.encode(bytes)
                                val sent = writeUplinkFrame(bytes)
                                val actualTxRms = if (sent) txRms else 0f
                                lastTxRms = actualTxRms
                                // Residual gain can keep background noise above the burst threshold.
                                port.levels(if (rxLeveler.speechActive) leveledRxRms else 0f, actualTxRms)
                                // Keep raw RX in diagnostic recordings; never record dropped TX frames as sent.
                                port.sent(seq++, rawRx, if (sent) tx else silence, rawRxRms, actualTxRms)
                            }
                        }
                    } catch (_: IOException) {
                        // EOF, local detach, or local hangup.
                    } finally {
                        if (attached) detach() else hangup()
                    }
                }
            }
        } catch (e: Exception) {
            if (rxIn == null) update("Ended")
            else withContext(NonCancellable) { runCatching { if (attached) detach() else hangup() } }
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
        // Non-blocking uplink writes guarantee uplink.withLock is never wedged by a stalled pipe.
        uplink.withLock {
            if (status.value == CallState.ACTIVE) update(JSONObject(server.callFlush(id, epoch)).getString("state"))
        }
    }

    override suspend fun awaitUplinkWritten() = withContext(Dispatchers.IO) {
        uplink.withLock { }
    }

    // Never waits for the uplink, so polling cannot delay a frame or a flush.
    override suspend fun bridgeState(): JSONObject? = withContext(Dispatchers.IO) {
        if (::server.isInitialized) JSONObject(server.callState(id)) else null
    }

    override suspend fun detach() = withContext(Dispatchers.IO) {
        val target: Pair<IHelmServer, String>? = synchronized(this@CellularCallTransport) {
            val wasEnded = status.value == CallState.ENDED
            update("Ended")
            if (!wasEnded && ::server.isInitialized) server to id else null
        }
        try {
            target?.let { (srv, callId) -> srv.callDetach(callId) }
        } finally {
            try { rxIn?.close() } finally { txOut?.close() }
        }
        Unit
    }

    override suspend fun hangup() = withContext(Dispatchers.IO) {
        val target: Pair<IHelmServer, String>? = synchronized(this@CellularCallTransport) {
            val wasEnded = status.value == CallState.ENDED
            update("Ended")
            if (!wasEnded && ::server.isInitialized) server to id else null
        }
        try {
            target?.let { (srv, callId) -> srv.callHangup(callId) }
        } finally {
            try { rxIn?.close() } finally { txOut?.close() }
        }
        Unit
    }
}
