package dev.mandel.layer.inference.ui

import android.Manifest
import dev.mandel.layer.client.inference.LiveTtsVoice
import dev.mandel.layer.client.inference.VoiceReference
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.client.inference.LiveTtsEvent
import dev.mandel.layer.client.inference.LiveTtsRequest
import dev.mandel.layer.inference.ModelCatalog
import dev.mandel.layer.inference.tts.VoiceCloneInfo
import dev.mandel.layer.inference.tts.VoiceCloneStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

private const val RECORD_RATE = 16_000
private const val RECORD_MAX_SECONDS = 10

private data class StockPhrase(val label: String, val text: String)

private val STOCK_PHRASES = listOf(
    StockPhrase(
        "Dental call",
        "Hi, I'm calling to reschedule my cleaning with Doctor Patel for Thursday morning at ten thirty.",
    ),
    StockPhrase(
        "DOB & phone",
        "Sure, my date of birth is April twelfth, nineteen eighty eight, and my callback number is six one seven, five five five, zero one nine two.",
    ),
    StockPhrase(
        "Voicemail",
        "Hi, this is Josh returning your call from earlier today. Please give me a ring back when you have a moment, thanks!",
    ),
    StockPhrase(
        "Long test",
        "Thanks for checking on that for me. On Tuesday I have meetings from nine until noon, so anything in the morning is pretty tight, though an afternoon slot around two thirty or three fifteen would work well. Thursday is much more flexible overall.",
    ),
)

private data class PreviewStats(
    val tapToAudibleMs: Long,
    val prepMs: Long,
    val synthToPlayMs: Long,
    val halLatencyMs: Long,
    val totalMs: Long,
    val audioSec: Float,
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun VoiceCloneCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme

    var info by remember { mutableStateOf<VoiceCloneInfo?>(null) }
    var busyLabel by remember { mutableStateOf<String?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    var phrase by remember { mutableStateOf(STOCK_PHRASES.first().text) }
    var recording by remember { mutableStateOf(false) }
    var recordSecRemaining by remember { mutableIntStateOf(RECORD_MAX_SECONDS) }
    val stopRecordFlag = remember { AtomicBoolean(false) }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    var previewing by remember { mutableStateOf(false) }
    var engineWarm by remember { mutableStateOf(false) }
    var useEarpiece by remember { mutableStateOf(true) }
    val playbackGen = remember { AtomicLong(0L) }
    val activeRun = remember { AtomicReference<PreviewRun?>(null) }
    val disposed = remember { AtomicBoolean(false) }
    // Preview synthesis runs in the isolated :inference process under the shared TTS scheduler
    // and memory admission policy (never loading a duplicate 858 MB engine in the vault process).
    val inference = remember(context) { LayerInference(context.applicationContext) }

    fun stopActivePlaybackNow() {
        playbackGen.incrementAndGet()
        val run = activeRun.getAndSet(null) ?: return
        run.stopFlag.set(true)
        Thread { run.cancelAndSilence() }.start()
    }

    LaunchedEffect(Unit) {
        info = withContext(Dispatchers.IO) { VoiceCloneStore.getMetadata(context) }
    }

    DisposableEffect(Unit) {
        onDispose {
            disposed.set(true)
            stopRecordFlag.set(true)
            stopActivePlaybackNow()
            activeJob?.cancel()
            runCatching { inference.unbind() }
        }
    }

    fun startRecording() {
        if (busyLabel != null || recording || previewing) return
        stopRecordFlag.set(false)
        recording = true
        recordSecRemaining = RECORD_MAX_SECONDS
        statusMessage = null
        isError = false
        activeJob = scope.launch {
            try {
                val pcm = withContext(Dispatchers.IO) {
                    recordMono16k(stopRecordFlag) { secLeft ->
                        recordSecRemaining = secLeft
                    }
                }
                recording = false
                busyLabel = "Extracting voice..."
                val saved = withContext(Dispatchers.IO) {
                    VoiceCloneStore.extractAndSaveFromPcm(context, "My Voice", pcm, RECORD_RATE)
                }
                info = saved
                isError = false
                statusMessage = "Saved voice clone (${String.format(Locale.US, "%.1fs", saved.durationSec)})."
            } catch (_: CancellationException) {
                recording = false
            } catch (t: Throwable) {
                recording = false
                isError = true
                statusMessage = t.message ?: "Recording failed."
            } finally {
                busyLabel = null
            }
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startRecording()
        else {
            isError = true
            statusMessage = "Microphone permission is needed to record a voice sample."
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (busyLabel != null || recording || previewing) return@rememberLauncherForActivityResult
        statusMessage = null
        isError = false
        busyLabel = "Importing voice..."
        activeJob = scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    val name = queryDisplayName(context, uri) ?: "Imported voice"
                    VoiceCloneStore.importFromUri(context, uri, name)
                }
                info = saved
                isError = false
                statusMessage = "Saved voice clone \"${saved.name}\"."
            } catch (_: CancellationException) {
                // ignored
            } catch (t: Throwable) {
                isError = true
                statusMessage = t.message ?: "Could not import voice file."
            } finally {
                busyLabel = null
            }
        }
    }

    fun speakPhrase(textToSpeak: String, restartIfPlaying: Boolean = false, tapNs: Long = System.nanoTime()) {
        if (busyLabel != null || recording) return
        if (previewing) {
            stopActivePlaybackNow()
            if (!restartIfPlaying) return
            val clean = textToSpeak.trim()
            if (clean.isEmpty()) return
            val restartGen = playbackGen.get()
            val prevJob = activeJob
            activeJob = scope.launch {
                runCatching { prevJob?.join() }
                if (playbackGen.get() == restartGen && !disposed.get()) {
                    speakPhrase(clean, restartIfPlaying = false, tapNs = tapNs)
                }
            }
            return
        }
        val clean = textToSpeak.trim()
        if (clean.isEmpty()) return
        val run = PreviewRun()
        activeRun.getAndSet(run)?.let { prev ->
            prev.stopFlag.set(true)
            Thread { prev.cancelAndSilence() }.start()
        }
        previewing = true
        statusMessage = if (!engineWarm) "Loading engine in :inference…" else "Speaking…"
        isError = false
        activeJob = scope.launch {
            try {
                val stats = withContext(Dispatchers.IO) {
                    playInferenceZonosPreview(
                        context = context,
                        inference = inference,
                        text = clean,
                        savedVoiceId = info?.savedVoiceId,
                        tapNs = tapNs,
                        useEarpiece = useEarpiece,
                        disposed = disposed,
                        run = run,
                        onEngineReady = {
                            scope.launch {
                                engineWarm = true
                                if (!run.stopFlag.get()) statusMessage = "Speaking…"
                            }
                        },
                    )
                }
                if (!run.stopFlag.get()) {
                    isError = false
                    val rtf = if (stats.audioSec > 0.05f) (stats.totalMs / 1000f) / stats.audioSec else 0f
                    statusMessage = String.format(
                        Locale.US,
                        "Tap→sound ~%d ms (ready %d · synth %d · HAL ~%d) · %.1fs (%.2f× RTF)",
                        stats.tapToAudibleMs,
                        stats.prepMs,
                        stats.synthToPlayMs,
                        stats.halLatencyMs,
                        stats.audioSec,
                        rtf,
                    )
                } else {
                    statusMessage = null
                }
            } catch (_: CancellationException) {
                // ignored
            } catch (t: Throwable) {
                isError = true
                statusMessage = t.message ?: "Preview failed."
            } finally {
                activeRun.compareAndSet(run, null)
                if (activeRun.get() == null) previewing = false
            }
        }
    }

    Surface(
        color = scheme.surfaceContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = info?.let { "Voice clone · ${it.name}" } ?: "Voice clone",
                        style = MaterialTheme.typography.titleSmall,
                        color = scheme.onSurface,
                    )
                    Text(
                        text = when {
                            recording -> "Speak naturally… ${recordSecRemaining}s left"
                            busyLabel != null -> busyLabel!!
                            info != null -> buildString {
                                append("Saved privately on this phone")
                                if (info!!.durationSec > 0f) {
                                    append(" · ${String.format(Locale.US, "%.1fs", info!!.durationSec)} sample")
                                }
                                if (engineWarm) append(" · engine warm")
                            }
                            else -> "Record 10s or import any audio clip (e.g. Recorder .m4a, .wav, .mp3)"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (recording) {
                    FilledTonalButton(onClick = { stopRecordFlag.set(true) }) {
                        Text("Stop & save")
                    }
                } else {
                    FilledTonalButton(
                        enabled = busyLabel == null && !previewing,
                        onClick = {
                            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                PackageManager.PERMISSION_GRANTED
                            if (granted) startRecording()
                            else micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        },
                    ) {
                        Text("Record 10s")
                    }
                }

                OutlinedButton(
                    enabled = busyLabel == null && !recording && !previewing,
                    onClick = { importLauncher.launch(arrayOf("audio/*", "application/octet-stream", "*/*")) },
                ) {
                    Text("Import clip")
                }

                if (info != null) {
                    TextButton(
                        enabled = busyLabel == null && !recording && !previewing,
                        onClick = {
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) { VoiceCloneStore.clear(context) }
                                    info = withContext(Dispatchers.IO) { VoiceCloneStore.getMetadata(context) }
                                    isError = false
                                    statusMessage = "Cleared custom voice."
                                } catch (t: Throwable) {
                                    info = withContext(Dispatchers.IO) { VoiceCloneStore.getMetadata(context) }
                                    isError = true
                                    statusMessage = t.message ?: "Could not clear custom voice."
                                }
                            }
                        },
                    ) {
                        Text("Clear")
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
            Spacer(Modifier.height(10.dp))

            Text(
                text = "Test phrases",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                STOCK_PHRASES.forEach { preset ->
                    AssistChip(
                        onClick = {
                            phrase = preset.text
                            if (busyLabel == null && !recording) {
                                speakPhrase(preset.text, restartIfPlaying = true)
                            }
                        },
                        label = { Text(preset.label) },
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = phrase,
                onValueChange = { phrase = it },
                label = { Text("Phrase to speak") },
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                FilledTonalButton(
                    enabled = busyLabel == null && !recording && (previewing || phrase.isNotBlank()),
                    onClick = { speakPhrase(phrase) },
                ) {
                    Text(if (previewing) "Stop" else "Speak")
                }
                val outputEnabled = busyLabel == null && !recording && !previewing
                SingleChoiceSegmentedButtonRow {
                    SegmentedButton(
                        selected = useEarpiece,
                        onClick = { useEarpiece = true },
                        enabled = outputEnabled,
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        label = { Text("Earpiece") },
                    )
                    SegmentedButton(
                        selected = !useEarpiece,
                        onClick = { useEarpiece = false },
                        enabled = outputEnabled,
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        label = { Text("Speaker") },
                    )
                }
            }
            if (statusMessage != null) {
                Spacer(Modifier.height(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isError) {
                        androidx.compose.foundation.Canvas(Modifier.size(12.dp)) {
                            val r = 3.5.dp.toPx()
                            val w = 1.5.dp.toPx()
                            drawLine(scheme.error, androidx.compose.ui.geometry.Offset(center.x - r, center.y - r),
                                androidx.compose.ui.geometry.Offset(center.x + r, center.y + r), w, androidx.compose.ui.graphics.StrokeCap.Round)
                            drawLine(scheme.error, androidx.compose.ui.geometry.Offset(center.x + r, center.y - r),
                                androidx.compose.ui.geometry.Offset(center.x - r, center.y + r), w, androidx.compose.ui.graphics.StrokeCap.Round)
                        }
                    }
                    Text(
                        text = statusMessage!!,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (isError) androidx.compose.ui.text.font.FontWeight.Medium else null,
                        color = if (isError) scheme.error else scheme.primary,
                    )
                }
            }
        }
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? =
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment

private suspend fun recordMono16k(stopFlag: AtomicBoolean, onSecondsLeft: (Int) -> Unit): FloatArray {
    val pcm = VoiceReference.record(stopFlag::get) { ms, _ ->
        withContext(Dispatchers.Main) { onSecondsLeft(RECORD_MAX_SECONDS - ms / 1000) }
    }
    val samples = java.nio.ByteBuffer.wrap(pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return FloatArray(samples.remaining()) { samples.get() / 32768f }
}

private class PreviewRun {
    val stopFlag = AtomicBoolean(false)
    val trackLock = Any()
    val activeTrack = AtomicReference<AudioTrack?>(null)
    val playerThread = AtomicReference<Thread?>(null)
    val readPipe = AtomicReference<ParcelFileDescriptor?>(null)

    fun cancelAndSilence() {
        stopFlag.set(true)
        readPipe.getAndSet(null)?.let { runCatching { it.close() } }
        synchronized(trackLock) {
            activeTrack.get()?.let { track ->
                runCatching {
                    track.pause()
                    track.flush()
                }
            }
        }
        playerThread.get()?.interrupt()
    }
}

private suspend fun playInferenceZonosPreview(
    context: Context,
    inference: LayerInference,
    text: String,
    savedVoiceId: String?,
    tapNs: Long,
    useEarpiece: Boolean,
    disposed: AtomicBoolean,
    run: PreviewRun,
    onEngineReady: () -> Unit,
): PreviewStats = coroutineScope {
    if (run.stopFlag.get() || disposed.get()) {
        return@coroutineScope PreviewStats(0L, 0L, 0L, 0L, 0L, 0f)
    }
    val sr = 16_000
    val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
    val prebufferSamples = (sr * 60) / 1000
    // Allocate pipe and AudioTrack before starting playerThread so any initialization failure
    // cleans up deterministically with zero leaked threads, descriptors, or AudioTracks.
    val pipe = ParcelFileDescriptor.createPipe()
    val track = try {
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(if (useEarpiece) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minBuf * 2, (sr / 5) * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
    } catch (t: Throwable) {
        runCatching { pipe[0].close() }
        runCatching { pipe[1].close() }
        throw t
    }
    if (track.state != AudioTrack.STATE_INITIALIZED) {
        runCatching { track.release() }
        runCatching { pipe[0].close() }
        runCatching { pipe[1].close() }
        throw IllegalStateException("Could not initialize audio playback.")
    }
    // Explicitly pin the preferred built-in output device so "Earpiece" routes to the phone ear
    // speaker instead of leaking out the loudspeaker.
    val audioManager = context.getSystemService(AudioManager::class.java)
    val targetType = if (useEarpiece) AudioDeviceInfo.TYPE_BUILTIN_EARPIECE else AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    val preferredDevice = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.firstOrNull { it.type == targetType }
    val routePinned = preferredDevice != null && runCatching { track.setPreferredDevice(preferredDevice) }.getOrDefault(false)
    if (useEarpiece && !routePinned) {
        runCatching { track.release() }
        runCatching { pipe[0].close() }
        runCatching { pipe[1].close() }
        throw IllegalStateException("Phone earpiece is unavailable — switch to Speaker.")
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        runCatching { track.setStartThresholdInFrames(minOf(prebufferSamples, track.bufferSizeInFrames).coerceAtLeast(1)) }
    }
    synchronized(run.trackLock) { run.activeTrack.set(track) }
    run.readPipe.set(pipe[0])

    val queue = LinkedBlockingQueue<ShortArray>()
    val eofSentinel = ShortArray(0)
    val playCalledNs = AtomicLong(0L)
    val measuredHalMs = AtomicLong(0L)
    val totalSamplesWritten = AtomicLong(0L)
    val playerError = AtomicReference<Throwable?>(null)

    fun recordPlayerError(t: Throwable) {
        if (!run.stopFlag.get() && !disposed.get()) {
            playerError.compareAndSet(null, t)
            run.cancelAndSilence()
        }
    }

    val readyNs = AtomicLong(0L)
    var synthSamples = 0L
    var sumSq = 0.0
    var maxAbs = 0
    var playerThread: Thread? = null
    var playerStarted = false
    try {
        val thread = Thread({
            val pending = ArrayList<ShortArray>(4)
            var buffered = 0
            var startedPlay = false
            fun startPlaybackSafely(): Boolean = synchronized(run.trackLock) {
                if (run.stopFlag.get() || disposed.get()) return false
                if (startedPlay) return true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val written = totalSamplesWritten.get().toInt().coerceAtLeast(1)
                    if (written < prebufferSamples) {
                        runCatching { track.setStartThresholdInFrames(minOf(written, track.bufferSizeInFrames)) }
                    }
                }
                track.play()
                playCalledNs.compareAndSet(0L, System.nanoTime())
                val fullLat = runCatching {
                    val m = AudioTrack::class.java.getMethod("getLatency")
                    (m.invoke(track) as? Int)?.toLong()
                }.getOrNull()
                val ringMs = (track.bufferSizeInFrames * 1000L) / sr.coerceAtLeast(1)
                val halOnlyMs = if (fullLat != null) (fullLat - ringMs).coerceIn(20L, 120L) else 45L
                measuredHalMs.compareAndSet(0L, halOnlyMs)
                startedPlay = true
                true
            }
            fun writeAll(buf: ShortArray) {
                var off = 0
                var zeroWrites = 0
                while (off < buf.size && !run.stopFlag.get() && !disposed.get()) {
                    val w = track.write(buf, off, buf.size - off)
                    if (w > 0) {
                        zeroWrites = 0
                        totalSamplesWritten.addAndGet(w.toLong())
                        off += w
                        if (!startedPlay && totalSamplesWritten.get() >= prebufferSamples) {
                            if (!startPlaybackSafely()) return
                        }
                    } else if (w == 0) {
                        if (++zeroWrites > 25) {
                            recordPlayerError(IllegalStateException("Audio playback stalled while writing."))
                            return
                        }
                        Thread.sleep(10L)
                    } else {
                        recordPlayerError(IllegalStateException("Audio playback failed (code=$w)."))
                        return
                    }
                }
            }
            try {
                while (!run.stopFlag.get() && !disposed.get()) {
                    val buf = queue.take()
                    if (buf === eofSentinel) break
                    if (run.stopFlag.get() || disposed.get()) break
                    if (!startedPlay) {
                        pending.add(buf)
                        buffered += buf.size
                        if (buffered >= prebufferSamples) {
                            for (p in pending) {
                                if (run.stopFlag.get() || disposed.get()) break
                                writeAll(p)
                            }
                            pending.clear()
                            startPlaybackSafely()
                        }
                    } else {
                        writeAll(buf)
                    }
                }
                if (!run.stopFlag.get() && !disposed.get() && !startedPlay && pending.isNotEmpty()) {
                    for (p in pending) {
                        if (run.stopFlag.get() || disposed.get()) break
                        writeAll(p)
                    }
                    pending.clear()
                    startPlaybackSafely()
                }
                if (startedPlay && !run.stopFlag.get() && !disposed.get()) {
                    val targetFrames = totalSamplesWritten.get()
                    val estDurationNs = ((targetFrames * 1_000_000_000L) / sr.coerceAtLeast(1)) + 5_000_000_000L
                    val drainDeadline = System.nanoTime() + estDurationNs.coerceIn(15_000_000_000L, 60_000_000_000L)
                    var head = 0L
                    while (!run.stopFlag.get() && !disposed.get() && System.nanoTime() < drainDeadline) {
                        head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                        if (head >= targetFrames) break
                        Thread.sleep(25L)
                    }
                    if (!run.stopFlag.get() && !disposed.get()) {
                        head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                        if (head < targetFrames) {
                            recordPlayerError(IllegalStateException("Audio playback timed out before finishing."))
                        }
                    }
                }
            } catch (_: InterruptedException) {
                // interrupted on stop
            } catch (t: Throwable) {
                recordPlayerError(t)
            } finally {
                synchronized(run.trackLock) {
                    run.activeTrack.compareAndSet(track, null)
                    runCatching {
                        if (run.stopFlag.get() || disposed.get()) {
                            track.pause()
                            track.flush()
                        } else if (startedPlay) {
                            track.stop()
                        }
                    }
                    runCatching { track.release() }
                }
            }
        }, "zonos3-preview-player")
        playerThread = thread
        run.playerThread.set(thread)
        thread.start()
        playerStarted = true
        val terminal = async(Dispatchers.IO) {
            try {
                inference.synthesizeSpeech(
                    LiveTtsRequest(
                        pcm16kFd = pipe[1],
                        voice = if (savedVoiceId == null) LiveTtsVoice.BUILT_IN else LiveTtsVoice.SAVED_CLONE,
                        savedVoiceId = savedVoiceId,
                        text = text,
                        modelId = ModelCatalog.ZONOS3_MINI_TTS_ID,
                        language = "en",
                    ),
                ).onEach { ev ->
                    if (ev is LiveTtsEvent.Ready) {
                        readyNs.compareAndSet(0L, System.nanoTime())
                        onEngineReady()
                    }
                }.first { it !is LiveTtsEvent.Ready }
            } finally {
                runCatching { pipe[1].close() }
            }
        }

        try {
            ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use { input ->
                val buf = ByteArray(4096)
                var carry = 0
                while (!run.stopFlag.get() && !disposed.get()) {
                    val n = input.read(buf, carry, buf.size - carry)
                    if (n < 0) break
                    val totalBytes = carry + n
                    val aligned = totalBytes and -2
                    if (aligned > 0) {
                        val samples = aligned / 2
                        val pcm16 = ShortArray(samples) { i ->
                            val s = ((buf[2 * i].toInt() and 0xFF) or (buf[2 * i + 1].toInt() shl 8)).toShort()
                            val v = s.toInt()
                            val av = if (v < 0) -v else v
                            if (av > maxAbs) maxAbs = av
                            sumSq += (v.toDouble() / 32768.0).let { it * it }
                            s
                        }
                        synthSamples += samples
                        queue.offer(pcm16)
                    }
                    carry = totalBytes and 1
                    if (carry != 0) buf[0] = buf[aligned]
                }
            }
        } catch (t: Throwable) {
            if (!run.stopFlag.get() && !disposed.get()) throw t
        } finally {
            run.readPipe.compareAndSet(pipe[0], null)
        }

        val event = if (run.stopFlag.get() || disposed.get()) {
            terminal.cancel()
            null
        } else {
            terminal.await()
        }

        val synthEndNs = System.nanoTime()
        if (run.stopFlag.get() || disposed.get()) {
            queue.clear()
        }
        queue.offer(eofSentinel)
        if (run.stopFlag.get() || disposed.get()) {
            thread.interrupt()
        }
        val joinTimeoutMs = if (run.stopFlag.get() || disposed.get()) {
            2_000L
        } else {
            ((synthSamples * 1000L) / sr.coerceAtLeast(1) + 5_000L).coerceIn(20_000L, 65_000L)
        }
        runCatching { thread.join(joinTimeoutMs) }
        if (thread.isAlive) {
            run.cancelAndSilence()
            runCatching { thread.join(2_000L) }
            if (playerError.get() == null && !disposed.get()) {
                throw IllegalStateException("Audio playback timed out.")
            }
        }
        playerError.get()?.let { throw it }
        if (!run.stopFlag.get() && !disposed.get()) {
            when (event) {
                is LiveTtsEvent.Completed -> check(synthSamples > 0L) { "No speech audio received." }
                is LiveTtsEvent.Failed -> throw IllegalStateException(event.error.message)
                LiveTtsEvent.Cancelled -> throw CancellationException("Preview cancelled")
                else -> throw IllegalStateException("Synthesis did not complete.")
            }
        }

        val rNs = readyNs.get().takeIf { it > 0L } ?: tapNs
        val prepMs = ((rNs - tapNs) / 1_000_000L).coerceAtLeast(0L)
        val playNs = playCalledNs.get().takeIf { it > 0L } ?: synthEndNs
        val synthToPlayMs = ((playNs - rNs) / 1_000_000L).coerceAtLeast(0L)
        val synthTotalMs = ((synthEndNs - rNs) / 1_000_000L).coerceAtLeast(0L)
        val halMs = measuredHalMs.get()
        val tapToAudibleMs = ((playNs - tapNs) / 1_000_000L).coerceAtLeast(0L) + halMs
        val rmsDb = if (synthSamples > 0L && sumSq > 0.0) 20.0 * kotlin.math.log10(kotlin.math.sqrt(sumSq / synthSamples)) else -99.0
        val peakDb = if (maxAbs > 0) 20.0 * kotlin.math.log10(maxAbs / 32768.0) else -99.0
        android.util.Log.i(
            "LayerVoiceClone",
            "tap->sound=~${tapToAudibleMs}ms (ready=${prepMs}ms synth=${synthToPlayMs}ms hal=~${halMs}ms) total=${synthTotalMs}ms dur=${String.format(Locale.US, "%.2f", synthSamples.toFloat() / sr)}s route=${if (useEarpiece) "earpiece" else "speaker"} rms=${String.format(Locale.US, "%.1f", rmsDb)}dBFS peak=${String.format(Locale.US, "%.1f", peakDb)}dBFS",
        )
        PreviewStats(
            tapToAudibleMs = tapToAudibleMs,
            prepMs = prepMs,
            synthToPlayMs = synthToPlayMs,
            halLatencyMs = halMs,
            totalMs = synthTotalMs,
            audioSec = synthSamples.toFloat() / sr.toFloat(),
        )
    } finally {
        run.readPipe.compareAndSet(pipe[0], null)
        runCatching { pipe[0].close() }
        runCatching { pipe[1].close() }
        queue.offer(eofSentinel)
        if (run.stopFlag.get() || disposed.get()) {
            run.cancelAndSilence()
        }
        if (playerStarted) {
            if (playerThread?.isAlive == true) {
                runCatching { playerThread.join(2_000L) }
            }
        } else {
            // Player thread never started; release AudioTrack directly so nothing leaks.
            synchronized(run.trackLock) {
                run.activeTrack.compareAndSet(track, null)
                runCatching { track.release() }
            }
        }
    }
}
