package dev.mandel.layer.helm.call

import android.os.ParcelFileDescriptor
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
    suspend fun setControl(control: AudioControl)
    suspend fun flush(epoch: Long) {}
    /** Counters from the phone's audio path, if the line has one. Also valid just after the call. */
    suspend fun bridgeState(): JSONObject? = null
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
    private val minGateRms: Float = 0.0022f,
    private val maxGain: Float = 8.0f,
    private val peakCeiling: Float = 0.85f,
    private val attackUp: Float = 0.10f,
    private val releaseDown: Float = 0.30f,
    private val hangoverFrames: Int = 15,
    private val decayRate: Float = 0.04f,
) {
    var agcGain: Float = 1.0f
        private set
    var appliedGain: Float = 1.0f
        private set
    var noiseFloor: Float = 0.001f
        private set
    private var speechActive = false
    private var quietFrames = 0

    fun reset() {
        agcGain = 1.0f
        appliedGain = 1.0f
        noiseFloor = 0.001f
        speechActive = false
        quietFrames = 0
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

        val enterGate = maxOf(minGateRms, noiseFloor * 3.0f)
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
            quietFrames = 0
            val desired = (targetRms / rms).coerceIn(1.0f, maxGain)
            if (!freezeUp || desired < agcGain) {
                val alpha = if (desired > agcGain) attackUp else releaseDown
                agcGain += alpha * (desired - agcGain)
            }
        }
        agcGain = agcGain.coerceIn(1.0f, maxGain)

        val prevApplied = appliedGain
        val peakCap = if (peakNorm > 0f) peakCeiling / peakNorm else Float.POSITIVE_INFINITY
        val nextApplied = minOf(agcGain, peakCap)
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
                    val rawRx = ShortArray(FRAME)
                    val rx = ShortArray(FRAME)
                    val tx = ShortArray(FRAME)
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
                                lastTxRms = txRms
                                port.levels(leveledRxRms, txRms)
                                tx.encode(bytes)
                                output.write(bytes)
                                // Keep raw RX in diagnostic recordings for direct cross-call comparison.
                                port.sent(seq++, rawRx, tx, rawRxRms, txRms)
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
