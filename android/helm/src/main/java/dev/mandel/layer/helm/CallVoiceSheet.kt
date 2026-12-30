package dev.mandel.layer.helm

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.InferenceWire
import dev.mandel.layer.client.inference.SynthesisCapability
import dev.mandel.layer.client.inference.VoiceReference
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.helm.call.*
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal const val SYSTEM_VOICE = "Android system voice"

internal val TtsVoice.cloned get() = this == TtsVoice.SAVED_CLONE || this == TtsVoice.RECORDED_CLONE

internal fun clipSeconds(ms: Int): String = String.format(Locale.US, "%.1f s", ms / 1000f)

/** What Layer said it can speak with. It mirrors [resolveSpeech], which has the last word when a call is approved. */
internal data class VoiceOptions(val known: Boolean, val protocol: Int, val voices: List<SynthesisCapability>) {
    val outdated get() = known && protocol < InferenceWire.TTS_PROTOCOL_VERSION
    private val ready = if (!known || outdated) emptyList() else voices.filter { it.availability == Availability.READY }
    private val default = ready.find { it.isDefault }
    private val saved = ready.find { it.family == "zonos" && it.supportsCloning }?.takeIf { !it.savedVoiceId.isNullOrBlank() }

    /** Which saved voice [savedName] names. Approval is for this one only. */
    val savedVoiceId get() = saved?.savedVoiceId
    val savedName get() = saved?.savedVoiceName?.takeIf { it.isNotBlank() } ?: "My Voice"

    /** Layer names the ZONOS model for its cloning, but by default it speaks in its stock voice. */
    private val SynthesisCapability.stockName get() = when (family) {
        "zonos" -> "ZONOS3-Mini"
        else -> label.removeSuffix(" TTS")
    }

    val defaultName get() = default?.stockName ?: if (known) SYSTEM_VOICE else "Layer's default"

    fun name(voice: TtsVoice, clipMs: Int): String = when (voice) {
        TtsVoice.DEFAULT -> if (known) "$defaultName (default)" else "Default"
        TtsVoice.SUPERTONIC -> "Supertonic 3"
        TtsVoice.ZONOS -> "ZONOS3-Mini"
        TtsVoice.SAVED_CLONE -> "$savedName (cloned)"
        TtsVoice.RECORDED_CLONE -> "Recorded clip (${clipSeconds(clipMs)})"
    }

    /** Why [voice] can't be used, or null if it can. The default always can: Android's voice stands in for it. */
    fun problem(voice: TtsVoice): String? {
        if (voice == TtsVoice.DEFAULT) return null
        if (!known) return "Checking with Layer…"
        if (outdated) return "Update Layer to use this voice."
        if (voices.isEmpty()) return "Allow on-device AI for Helm in Layer, under AI & Models."
        val family = if (voice == TtsVoice.SUPERTONIC) "supertonic" else "zonos"
        if (ready.none { it.family == family && (!voice.cloned || it.supportsCloning) }) {
            val model = if (family == "zonos") "ZONOS3-Mini" else "Supertonic 3"
            return if (voices.any { it.family == family && it.availability == Availability.DOWNLOADING }) "$model is still downloading in Layer."
            else "$model isn't installed. Get it in Layer, under AI & Models."
        }
        if (voice == TtsVoice.SAVED_CLONE && saved == null) return "No voice saved yet. Save one in Layer, under AI & Models."
        return null
    }
}

/** The recorder says no in its own words. Say it in ours, and by how long it listened. */
internal fun recordingProblem(e: Throwable, elapsedMs: Int): String = when {
    e is IllegalArgumentException && elapsedMs < VoiceReference.MIN_BYTES / 32 -> "Too short. Speak for at least 3 seconds."
    e is IllegalArgumentException -> "Couldn't hear you. Try again."
    else -> e.message ?: "Couldn't record. Try again."
}

private fun Context.openSafely(intent: Intent) {
    runCatching { startActivity(intent) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CallVoiceSheet(
    agent: Agent, detail: CallDetailState, options: VoiceOptions, selected: TtsVoice, onSelect: (TtsVoice) -> Unit, onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val openLayer = { context.openSafely(agent.layerSettingsIntent()) }
    ModalBottomSheet(onDismiss, containerColor = scheme.surfaceContainerLow) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 12.dp)) {
            Text("Voice", Modifier.padding(horizontal = 24.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
            if (options.outdated) Text("Layer needs an update before you can choose a voice. Until then, calls use the $SYSTEM_VOICE.",
                Modifier.padding(horizontal = 24.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = scheme.error)
            Column(Modifier.selectableGroup()) {
                @Composable
                fun option(voice: TtsVoice, title: String, about: String) {
                    val problem = options.problem(voice)
                    ChoiceOption(title, problem ?: about, selected == voice, problem == null) { onSelect(voice); onDismiss() }
                }
                option(TtsVoice.DEFAULT, "Default", if (options.known && options.defaultName == SYSTEM_VOICE)
                    "Layer has no voice ready, so this uses the $SYSTEM_VOICE. Never a clone."
                    else "${options.defaultName} in its stock voice, as set in Layer. Never a clone.")
                option(TtsVoice.SUPERTONIC, "Supertonic 3", "Fast stock voice")
                option(TtsVoice.ZONOS, "ZONOS3-Mini", "Natural stock voice")
                option(TtsVoice.SAVED_CLONE, options.savedName, "Cloned voice saved in Layer")
            }
            if (options.problem(TtsVoice.SAVED_CLONE) != null) TextButton(openLayer,
                Modifier.padding(start = 60.dp).heightIn(min = TouchMin)) { Text("Open AI & Models in Layer") }
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = scheme.outlineVariant)
            VoiceRecorder(agent, detail, options.problem(TtsVoice.RECORDED_CLONE), selected == TtsVoice.RECORDED_CLONE, openLayer) {
                onSelect(TtsVoice.RECORDED_CLONE)
                onDismiss()
            }
        }
    }
}

private enum class ClipWork { RECORD, PREVIEW }

/** Ten seconds of someone's voice, for this call only. Leaving the sheet or the app stops whatever is under way. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoiceRecorder(
    agent: Agent, detail: CallDetailState, unavailable: String?, inUse: Boolean, openLayer: () -> Unit, use: () -> Unit,
) {
    val id = detail.summary.id
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val audio = remember(context) { context.getSystemService(AudioManager::class.java) }
    val calls by agent.calls.allCalls.collectAsState()
    val onCall = calls.any { it.ongoing }
    var job by remember { mutableStateOf<Job?>(null) }
    var work by remember { mutableStateOf<ClipWork?>(null) }
    var stop by remember { mutableStateOf(AtomicBoolean()) }
    var elapsedMs by remember { mutableIntStateOf(0) }
    var level by remember { mutableFloatStateOf(0f) }
    var problem by remember { mutableStateOf<String?>(null) }
    var denied by remember { mutableStateOf(false) }
    fun allowed() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** One at a time, and the last one has let go of the audio before the next begins. */
    fun begin(kind: ClipWork, action: suspend () -> Unit) {
        val previous = job
        problem = null
        job = scope.launch {
            previous?.cancelAndJoin()
            work = kind
            try {
                action()
            } catch (e: CancellationException) {
                // Approving or clearing elsewhere cancels only the operation. That needs no explaining.
                currentCoroutineContext().ensureActive()
            } catch (e: Exception) {
                problem = if (kind == ClipWork.RECORD) recordingProblem(e, elapsedMs) else e.message ?: "Couldn't play the preview."
            } finally {
                work = null
            }
        }
    }
    fun record() = begin(ClipWork.RECORD) {
        val flag = AtomicBoolean()
        stop = flag
        elapsedMs = 0
        level = 0f
        audio.withFocus(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE) {
            agent.calls.recordClip(id, flag::get) { ms, rms ->
                elapsedMs = ms
                level = (rms * 5f).coerceIn(0f, 1f)
            }
        }
    }
    fun preview() = begin(ClipWork.PREVIEW) {
        audio.withFocus(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) {
            // The preview stays the manager's until the last sample is out, so approving a call can still stop it.
            playPcm { finish, play -> agent.calls.previewClip(id, onFinished = finish, play = play) }
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        denied = !granted
        if (granted) record()
    }
    fun ask() {
        if (allowed()) record() else permission.launch(Manifest.permission.RECORD_AUDIO)
    }

    LaunchedEffect(onCall) { if (onCall) job?.cancel() }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) job?.cancel()
            if (event == Lifecycle.Event.ON_RESUME && allowed()) denied = false
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    val hasClip = detail.clipId != null
    val blocked = unavailable ?: if (onCall) "Finish the ongoing call before recording or previewing a voice." else null
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Record a voice", style = MaterialTheme.typography.bodyLarge, color = if (blocked == null) scheme.onSurface else scheme.onSurfaceVariant)
        val secondary = MaterialTheme.typography.bodySmall
        if (work == ClipWork.RECORD) {
            val left = ((VoiceReference.MAX_BYTES / 32 - elapsedMs).coerceAtLeast(0) + 999) / 1000
            Text("Speak naturally. $left s left", style = MaterialTheme.typography.bodyMedium.tabular)
            // The countdown already says it's listening. A level would only be noise to TalkBack.
            LinearProgressIndicator({ level }, Modifier.fillMaxWidth().clearAndSetSemantics { })
            Button({ stop.set(true) }, Modifier.heightIn(min = TouchMin)) { Text("Stop") }
        } else {
            Text(when {
                blocked != null -> blocked
                hasClip -> "${clipSeconds(detail.clipDurationMs)} recorded · this call only"
                else -> "Record yourself, or someone here who has agreed. For this call only."
            }, style = secondary.tabular, color = scheme.onSurfaceVariant)
            if (hasClip) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val tall = Modifier.heightIn(min = TouchMin)
                    val previewing = work == ClipWork.PREVIEW
                    Button(use, tall, enabled = blocked == null && !inUse) { Text(if (inUse) "In use for this call" else "Use for this call") }
                    FilledTonalButton({ if (previewing) job?.cancel() else preview() }, tall, enabled = blocked == null) {
                        Text(if (previewing) "Stop preview" else "Preview")
                    }
                    TextButton({ ask() }, tall, enabled = blocked == null) { Text("Re-record") }
                    TextButton({
                        val previous = job
                        problem = null
                        scope.launch {
                            previous?.cancelAndJoin()
                            agent.callAction { clearClip(id) }
                        }
                    }, tall) { Text("Clear") }
                }
                Text("To keep a voice for later calls, save it as My Voice in Layer.", style = secondary, color = scheme.onSurfaceVariant)
                TextButton(openLayer, Modifier.heightIn(min = TouchMin)) { Text("Open AI & Models in Layer") }
            } else FilledTonalButton({ ask() }, Modifier.heightIn(min = TouchMin), enabled = blocked == null) { Text("Record 10 s") }
        }
        problem?.let {
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = secondary, color = scheme.error)
        }
        if (denied) {
            Text("Helm can't use the microphone. Allow it in Helm's app settings, under Permissions, to record. The other voices still work.",
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = secondary, color = scheme.error)
            TextButton({
                context.openSafely(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
            }, Modifier.heightIn(min = TouchMin)) { Text("Open app settings") }
        }
    }
}

/** Holds audio focus around [action], and ends it if something else takes the focus away. */
private suspend fun AudioManager.withFocus(gain: Int, action: suspend () -> Unit) {
    val lost = AtomicBoolean()
    try {
        coroutineScope {
            val job = coroutineContext.job
            val request = AudioFocusRequest.Builder(gain).setAudioAttributes(speechAudio)
                .setOnAudioFocusChangeListener { change ->
                    if (change < 0) {
                        lost.set(true)
                        job.cancel()
                    }
                }.build()
            check(requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { "Something else is using the audio. Try again." }
            try {
                action()
            } finally {
                abandonAudioFocusRequest(request)
            }
        }
    } catch (e: CancellationException) {
        check(!lost.get()) { "Something else needed the audio. Try again." }
        throw e
    }
}

private val speechAudio get() = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

/**
 * Plays the mono PCM16 that [produce] hands to `play`. Its `finish` waits for the last sample and lets go of the audio.
 * Cancelling goes quiet at once.
 */
internal suspend fun playPcm(
    produce: suspend (finish: suspend () -> Unit, play: suspend (ByteArray) -> Unit) -> Unit,
) = withContext(Dispatchers.IO) {
    val rate = VoiceReference.RATE
    val format = AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
    val track = AudioTrack.Builder().setAudioAttributes(speechAudio).setAudioFormat(format)
        .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(rate * 2).build()
    var released = false
    fun release() {
        if (released) return
        released = true
        runCatching {
            track.pause()
            track.flush()
        }
        track.release()
    }
    try {
        check(track.state == AudioTrack.STATE_INITIALIZED) { "Couldn't play the preview." }
        val cushion = rate / 10
        track.setStartThresholdInFrames(cushion)
        track.play()
        // Never block in write: a cancelled preview has to be able to leave.
        suspend fun write(pcm: ByteArray) {
            var offset = 0
            while (offset < pcm.size) {
                currentCoroutineContext().ensureActive()
                val n = track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                check(n >= 0) { "Couldn't play the preview." }
                offset += n
                if (n == 0) delay(10)
            }
        }
        var frames = 0
        suspend fun drain() {
            // After an underrun the track waits for its threshold again. Silence carries a short tail past it.
            write(ByteArray(cushion * 2))
            withTimeoutOrNull(frames * 1000L / rate + 1_000L) {
                while (track.playbackHeadPosition < frames) delay(20)
            }
        }
        produce({ try { if (frames > 0) drain() } finally { release() } }) { pcm ->
            write(pcm)
            frames += pcm.size / 2
        }
    } finally {
        // If it never got as far as finishing.
        release()
    }
}
