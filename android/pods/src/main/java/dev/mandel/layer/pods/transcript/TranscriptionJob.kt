package dev.mandel.layer.pods.transcript

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.mandel.layer.client.inference.AudioRange
import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.client.inference.TranscriptionEvent
import dev.mandel.layer.client.inference.TranscriptionPriority
import dev.mandel.layer.client.inference.TranscriptionRequest
import dev.mandel.layer.client.inference.TranscriptionSession
import dev.mandel.layer.client.inference.TranscriptionThermalState
import dev.mandel.layer.client.inference.TranscriptionWire
import dev.mandel.layer.pods.db.PodsRepository
import dev.mandel.layer.pods.db.TranscriptRepository
import dev.mandel.layer.pods.download.EpisodeDownloader
import dev.mandel.layer.pods.model.AudioTimeRange
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.TranscriptCue
import dev.mandel.layer.pods.model.TranscriptLayerReadiness
import dev.mandel.layer.pods.model.TranscriptProvenance
import dev.mandel.layer.pods.model.TranscriptStatus
import dev.mandel.layer.pods.model.TranscriptThermalBanner
import dev.mandel.layer.pods.sync.Keys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class LayerAsrReadiness(
    val readiness: TranscriptLayerReadiness,
    val modelId: String? = null,
    val modelRevision: String? = null,
    val estimatedDownloadBytes: Long? = null,
    val supportedLanguages: Set<String> = setOf("en"),
)

data class LiveTranscriptionTransient(
    val previewCues: List<TranscriptCue> = emptyList(),
    val thermal: TranscriptThermalBanner = TranscriptThermalBanner.NONE,
    val queuedAhead: Int? = null,
    val waitingForDownload: Boolean = false,
    val estimatedRemainingMs: Long? = null,
    val realtimeFactor: Float? = null,
)

data class TranscriptionEtaSnapshot(
    val estimatedRemainingMs: Long? = null,
    val realtimeFactor: Float? = null,
)

/**
 * Pure measured ETA estimator for on-device ASR sessions.
 *
 * Tracks wall-clock timing across finalized chunks (`isPreview == false`), blends instantaneous
 * chunk throughput (`chunkAudioMs / chunkWallMs`) with an exponential moving average (`alpha = 0.35`,
 * seeded on chunk 1 and clamped to `[MIN_SPEED, MAX_SPEED]`), and resets its moving baseline on
 * thermal state transitions (`NORMAL`/`REDUCED`/`PAUSED`/`CRITICAL`) or session resume.
 * Never fabricates an ETA before the first finalized chunk commits.
 */
class TranscriptionEtaEstimator(
    private val alpha: Double = DEFAULT_ALPHA,
) {
    private var windowStartWallMs: Long? = null
    private var emaSpeed: Double? = null
    private var lastThermal: TranscriptionThermalState = TranscriptionThermalState.NORMAL

    fun onStarted(nowWallMs: Long) {
        windowStartWallMs = nowWallMs
        emaSpeed = null
    }

    /**
     * Resets the moving baseline and EMA when thermal state changes between `NORMAL`, `REDUCED`,
     * `PAUSED`, or `CRITICAL`. Returns `true` when a state transition occurred.
     */
    fun onThermalChanged(nextThermal: TranscriptionThermalState, nowWallMs: Long): Boolean {
        if (nextThermal == lastThermal) return false
        lastThermal = nextThermal
        emaSpeed = null
        windowStartWallMs = when (nextThermal) {
            TranscriptionThermalState.NORMAL,
            TranscriptionThermalState.REDUCED,
            -> nowWallMs
            TranscriptionThermalState.PAUSED,
            TranscriptionThermalState.CRITICAL,
            -> null
        }
        return true
    }

    fun onFinalizedChunk(
        chunkAudioMs: Long,
        totalCoveredMs: Long,
        totalDurationMs: Long?,
        nowWallMs: Long,
    ): TranscriptionEtaSnapshot {
        val prevStart = windowStartWallMs
        windowStartWallMs = nowWallMs

        if (prevStart != null && chunkAudioMs > 0L && nowWallMs >= prevStart) {
            val chunkWallMs = (nowWallMs - prevStart).coerceAtLeast(1L)
            val instantSpeed = (chunkAudioMs.toDouble() / chunkWallMs.toDouble())
                .coerceIn(MIN_SPEED, MAX_SPEED)
            val prevEma = emaSpeed
            val nextEma = if (prevEma == null) {
                instantSpeed
            } else {
                alpha * instantSpeed + (1.0 - alpha) * prevEma
            }.coerceIn(MIN_SPEED, MAX_SPEED)
            emaSpeed = nextEma
        }

        return snapshot(totalCoveredMs = totalCoveredMs, totalDurationMs = totalDurationMs)
    }

    fun snapshot(
        totalCoveredMs: Long,
        totalDurationMs: Long?,
    ): TranscriptionEtaSnapshot {
        val speed = emaSpeed ?: return TranscriptionEtaSnapshot()
        if (totalDurationMs == null || totalDurationMs <= 0L) {
            return TranscriptionEtaSnapshot(
                estimatedRemainingMs = null,
                realtimeFactor = speed.toFloat(),
            )
        }
        val remainingAudioMs = (totalDurationMs - totalCoveredMs).coerceAtLeast(0L)
        val etaMs = if (remainingAudioMs == 0L) {
            0L
        } else {
            (remainingAudioMs.toDouble() / speed).toLong().coerceAtLeast(0L)
        }
        return TranscriptionEtaSnapshot(
            estimatedRemainingMs = etaMs,
            realtimeFactor = speed.toFloat(),
        )
    }

    fun reset() {
        windowStartWallMs = null
        emaSpeed = null
        lastThermal = TranscriptionThermalState.NORMAL
    }

    companion object {
        const val DEFAULT_ALPHA = 0.35
        const val MIN_SPEED = 0.05
        const val MAX_SPEED = 100.0
    }
}

data class BackgroundSliceOutcome(
    val result: String,
    val completedNow: Boolean,
    val thermalBlocked: Boolean = false,
    val readinessBlockedReason: String? = null,
)

/**
 * Coordinates interactive & background episode transcription:
 * - Publisher `<podcast:transcript>` first (standalone, works without Layer)
 * - Else Layer Protocol v2 on-device ASR via zero-copy read-only `ParcelFileDescriptor`
 * - Playhead-first `priorityAnchorMs` + 250 ms debounced live `reprioritize()`
 * - Atomic per-chunk SQLite checkpoints via [TranscriptRepository]
 * - Download-then-Transcribe handoff when the episode enclosure isn't downloaded yet
 * - Pause (preserves coverage), Cancel (preserves coverage + sets `auto_blocked = 1`), and Resume
 */
class TranscriptionCoordinator(
    private val context: Context,
    private val repo: PodsRepository,
    private val transcriptRepo: TranscriptRepository,
    private val resolver: TranscriptResolver,
    private val downloader: EpisodeDownloader,
    private val layerInference: LayerInference,
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeSessions = ConcurrentHashMap<String, TranscriptionSession>()
    private val reprioritizeJobs = ConcurrentHashMap<String, Job>()
    private val pendingAfterDownload = ConcurrentHashMap<String, Long>() // mediaId -> anchorMs
    private val stopIntent = ConcurrentHashMap<String, StopKind>() // PAUSE vs CANCEL

    private val _transientByMediaId = MutableStateFlow<Map<String, LiveTranscriptionTransient>>(emptyMap())

    private enum class StopKind { PAUSE, CANCEL }

    fun observeTransient(feedId: String, epId: String): Flow<LiveTranscriptionTransient> {
        val mediaId = Keys.queueId(feedId, epId)
        return _transientByMediaId.map { it[mediaId] ?: LiveTranscriptionTransient() }
    }

    fun isActive(feedId: String, epId: String): Boolean =
        activeJobs[Keys.queueId(feedId, epId)]?.isActive == true

    suspend fun probeLayerReadiness(): LayerAsrReadiness = withContext(Dispatchers.IO) {
        if (!LayerInference.isAvailable(context)) {
            return@withContext LayerAsrReadiness(TranscriptLayerReadiness.LAYER_MISSING)
        }
        val caps = runCatching { layerInference.capabilities() }.getOrNull()
            ?: return@withContext LayerAsrReadiness(TranscriptLayerReadiness.UNSUPPORTED)
        if (caps.protocolVersion < 2) {
            return@withContext LayerAsrReadiness(TranscriptLayerReadiness.UNSUPPORTED)
        }
        if (!caps.localGranted) {
            val firstCap = caps.transcription.firstOrNull()
            return@withContext LayerAsrReadiness(
                readiness = TranscriptLayerReadiness.ACCESS_REQUIRED,
                modelId = firstCap?.modelId,
                modelRevision = firstCap?.revision,
                estimatedDownloadBytes = firstCap?.estimatedDownloadBytes,
            )
        }
        val cap = caps.transcription.firstOrNull { it.availability == Availability.READY }
            ?: caps.transcription.firstOrNull { it.availability == Availability.DOWNLOADING }
            ?: caps.transcription.firstOrNull { it.availability == Availability.DOWNLOADABLE }
            ?: caps.transcription.firstOrNull()
            ?: return@withContext LayerAsrReadiness(TranscriptLayerReadiness.UNSUPPORTED)

        val state = when (cap.availability) {
            Availability.READY -> TranscriptLayerReadiness.READY
            Availability.DOWNLOADING -> TranscriptLayerReadiness.MODEL_DOWNLOADING
            Availability.DOWNLOADABLE -> TranscriptLayerReadiness.MODEL_MISSING
            Availability.LOCKED, Availability.SIGN_IN_REQUIRED -> TranscriptLayerReadiness.ACCESS_REQUIRED
            Availability.UNSUPPORTED -> TranscriptLayerReadiness.UNSUPPORTED
        }
        LayerAsrReadiness(
            readiness = state,
            modelId = cap.modelId,
            modelRevision = cap.revision,
            estimatedDownloadBytes = cap.estimatedDownloadBytes,
            supportedLanguages = cap.languages.ifEmpty { setOf("en") },
        )
    }

    /**
     * Entry point for user-initiated transcription on `EpisodePage`:
     * 1. Publisher transcript first (unless [forceOnDevice] is true or no publisher sources exist).
     * 2. Otherwise checks Layer ASR readiness; if enclosure isn't downloaded yet, enqueues download
     *    and hands off automatically when the file lands.
     * 3. Otherwise starts or resumes playhead-first on-device ASR immediately.
     */
    fun startOrResume(
        feedId: String,
        epId: String,
        rawAnchorMs: Long = 0L,
        preferredSourceUrl: String? = null,
        forceOnDevice: Boolean = false,
        preferredLanguage: String = "en",
    ) {
        val mediaId = Keys.queueId(feedId, epId)
        stopIntent.remove(mediaId)
        if (activeJobs[mediaId]?.isActive == true) {
            reprioritize(feedId, epId, rawAnchorMs)
            return
        }

        val job = scope.launch {
            try {
                val ep = repo.getEpisode(feedId, epId) ?: return@launch
                val sources = transcriptRepo.getTranscriptSources(feedId, epId)
                val shouldTryPublisher = !forceOnDevice && (preferredSourceUrl != null || sources.isNotEmpty())
                if (shouldTryPublisher) {
                    val fetch = resolver.fetchPublisherTranscript(
                        feedId = feedId,
                        epId = epId,
                        preferredSourceUrl = preferredSourceUrl,
                        preferredLanguage = preferredLanguage,
                        durationMs = ep.durationMs.takeIf { it > 0L },
                        forceRefresh = preferredSourceUrl != null,
                    )
                    when (fetch) {
                        is PublisherFetchResult.Success, is PublisherFetchResult.NotModified -> return@launch
                        PublisherFetchResult.NoSources -> Unit // fall through to on-device
                        is PublisherFetchResult.Failed -> {
                            // If user explicitly picked a publisher source or already has a cached transcript, stop here.
                            if (preferredSourceUrl != null || fetch.preservedExisting) return@launch
                            // Otherwise only fall back to on-device if Layer ASR is actually READY
                            val ready = probeLayerReadiness()
                            if (ready.readiness != TranscriptLayerReadiness.READY) return@launch
                        }
                    }
                }

                // On-device ASR path: verify Layer readiness before prompting/triggering audio download
                val asr = probeLayerReadiness()
                if (asr.readiness != TranscriptLayerReadiness.READY) {
                    val msg = readinessMessage(asr.readiness)
                    transcriptRepo.updateStatus(
                        feedId = feedId,
                        epId = epId,
                        status = TranscriptStatus.FAILED,
                        lastError = msg,
                        sourceKey = TranscriptRepository.SOURCE_KEY_MANUAL_ON_DEVICE,
                    )
                    return@launch
                }

                val localFile = ep.localPath?.let(::File)?.takeIf {
                    ep.downloadState == DownloadState.DOWNLOADED && it.exists() && it.length() > 0L
                }
                if (localFile == null) {
                    pendingAfterDownload[mediaId] = rawAnchorMs.coerceAtLeast(0L)
                    updateTransient(mediaId) { it.copy(waitingForDownload = true) }
                    transcriptRepo.updateStatus(
                        feedId = feedId,
                        epId = epId,
                        status = TranscriptStatus.WAITING_AUDIO,
                        autoBlocked = false,
                        sourceKey = TranscriptRepository.SOURCE_KEY_MANUAL_ON_DEVICE,
                    )
                    downloader.enqueue(listOf(feedId to epId), requireUnmetered = false)
                    return@launch
                }

                runOnDeviceSession(
                    episode = ep,
                    file = localFile,
                    asr = asr,
                    rawAnchorMs = rawAnchorMs.coerceAtLeast(0L),
                    priority = TranscriptionPriority.INTERACTIVE,
                    sourceKey = TranscriptRepository.SOURCE_KEY_MANUAL_ON_DEVICE,
                    language = preferredLanguage,
                    clearAutoBlocked = true,
                    sliceDeadlineMs = null,
                )
            } finally {
                activeJobs.remove(mediaId, coroutineContext[Job])
            }
        }
        activeJobs[mediaId] = job
    }

    /** Called when an episode enclosure download finishes; resumes any pending Download-and-Transcribe request. */
    fun onDownloadCompleted(feedId: String, epId: String, file: File) {
        val mediaId = Keys.queueId(feedId, epId)
        val pendingAnchor = pendingAfterDownload.remove(mediaId) ?: return
        updateTransient(mediaId) { it.copy(waitingForDownload = false) }
        if (!file.exists() || file.length() <= 0L) return
        startOrResume(
            feedId = feedId,
            epId = epId,
            rawAnchorMs = pendingAnchor,
            forceOnDevice = true,
        )
    }

    /** Called if a download fails or is cancelled while waiting to transcribe. */
    fun onDownloadAborted(feedId: String, epId: String, reason: String?) {
        val mediaId = Keys.queueId(feedId, epId)
        if (pendingAfterDownload.remove(mediaId) == null) return
        updateTransient(mediaId) { it.copy(waitingForDownload = false) }
        val meta = transcriptRepo.getTranscriptMeta(feedId, epId)
        if (meta?.status == TranscriptStatus.WAITING_AUDIO) {
            transcriptRepo.updateStatus(
                feedId = feedId,
                epId = epId,
                status = if (reason != null) TranscriptStatus.FAILED else TranscriptStatus.PAUSED,
                lastError = reason,
            )
        }
    }

    /**
     * Debounced (250 ms) live reprioritization after an explicit user seek so ASR shifts focus
     * around the new playhead without restarting the decoder or reacting to routine playback ticks.
     */
    fun reprioritize(feedId: String, epId: String, rawAnchorMs: Long) {
        val mediaId = Keys.queueId(feedId, epId)
        val session = activeSessions[mediaId] ?: return
        reprioritizeJobs[mediaId]?.cancel()
        reprioritizeJobs[mediaId] = scope.launch {
            delay(REPRIORITIZE_DEBOUNCE_MS)
            runCatching { session.reprioritize(rawAnchorMs.coerceAtLeast(0L)) }
        }
    }

    /** Pauses active transcription while preserving committed coverage (does NOT block auto-transcribe). */
    fun pause(feedId: String, epId: String) {
        val mediaId = Keys.queueId(feedId, epId)
        stopIntent[mediaId] = StopKind.PAUSE
        pendingAfterDownload.remove(mediaId)
        reprioritizeJobs.remove(mediaId)?.cancel()
        activeSessions.remove(mediaId)?.cancel()
        activeJobs.remove(mediaId)?.cancel()
        clearTransient(mediaId)
        scope.launch {
            val meta = transcriptRepo.getTranscriptMeta(feedId, epId)
            if (meta != null && meta.status != TranscriptStatus.READY) {
                transcriptRepo.updateStatus(
                    feedId = feedId,
                    epId = epId,
                    status = if (meta.coveredMs > 0L) TranscriptStatus.PAUSED else TranscriptStatus.NONE,
                )
            }
        }
    }

    /** Cancels transcription, preserves any already-committed text, and blocks overnight resurrection. */
    fun cancel(feedId: String, epId: String) {
        val mediaId = Keys.queueId(feedId, epId)
        stopIntent[mediaId] = StopKind.CANCEL
        pendingAfterDownload.remove(mediaId)
        reprioritizeJobs.remove(mediaId)?.cancel()
        activeSessions.remove(mediaId)?.cancel()
        activeJobs.remove(mediaId)?.cancel()
        clearTransient(mediaId)
        scope.launch {
            val meta = transcriptRepo.getTranscriptMeta(feedId, epId)
            if (meta == null || meta.status != TranscriptStatus.READY) {
                transcriptRepo.updateStatus(
                    feedId = feedId,
                    epId = epId,
                    status = TranscriptStatus.CANCELLED,
                    autoBlocked = true,
                )
            }
        }
    }

    /** Runs a bounded background transcription slice for [AutoTranscribeWorker]. */
    suspend fun runBackgroundSlice(
        episode: Episode,
        file: File,
        sliceDurationMs: Long = BACKGROUND_SLICE_MS,
        language: String = "en",
    ): BackgroundSliceOutcome = withContext(Dispatchers.IO) {
        val asr = probeLayerReadiness()
        if (asr.readiness != TranscriptLayerReadiness.READY) {
            return@withContext BackgroundSliceOutcome(
                result = AutoTranscribePlanner.RESULT_FAILED,
                completedNow = false,
                readinessBlockedReason = readinessMessage(asr.readiness),
            )
        }
        val mediaId = episode.mediaId
        if (activeJobs[mediaId]?.isActive == true) {
            return@withContext BackgroundSliceOutcome(
                result = AutoTranscribePlanner.RESULT_PAUSED,
                completedNow = false,
            )
        }
        stopIntent.remove(mediaId)
        val deadlineAt = System.currentTimeMillis() + sliceDurationMs
        runOnDeviceSession(
            episode = episode,
            file = file,
            asr = asr,
            rawAnchorMs = 0L,
            priority = TranscriptionPriority.BACKGROUND,
            sourceKey = TranscriptRepository.SOURCE_KEY_AUTO_ON_DEVICE,
            language = language,
            clearAutoBlocked = false,
            sliceDeadlineMs = deadlineAt,
        )
    }

    private suspend fun runOnDeviceSession(
        episode: Episode,
        file: File,
        asr: LayerAsrReadiness,
        rawAnchorMs: Long,
        priority: TranscriptionPriority,
        sourceKey: String,
        language: String,
        clearAutoBlocked: Boolean,
        sliceDeadlineMs: Long?,
    ): BackgroundSliceOutcome {
        val mediaId = episode.mediaId
        val fingerprint = computeMediaFingerprint(file, episode.mediaUrl)
        val rawDur = episode.durationMs.takeIf { it > 0L }
        val meta = transcriptRepo.beginOrResumeOnDeviceTranscript(
            feedId = episode.feedId,
            epId = episode.id,
            sourceKey = sourceKey,
            language = language,
            modelId = asr.modelId,
            modelRevision = asr.modelRevision,
            mediaFingerprint = fingerprint,
            durationMs = rawDur,
            initialStatus = TranscriptStatus.QUEUED,
            clearAutoBlocked = clearAutoBlocked,
        )
        val generation = meta.generation

        val pfd = try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (t: Throwable) {
            transcriptRepo.updateStatus(
                feedId = episode.feedId,
                epId = episode.id,
                status = TranscriptStatus.FAILED,
                generation = generation,
                lastError = "Couldn't open downloaded audio file.",
            )
            return BackgroundSliceOutcome(AutoTranscribePlanner.RESULT_FAILED, completedNow = false)
        }

        val existingRanges = TranscriptionWire.normalizeRanges(
            meta.coverage.map { AudioRange(it.startMs, it.endMs) },
            clampEndMs = rawDur,
        )

        val request = TranscriptionRequest(
            audio = pfd,
            mime = guessAudioMime(episode.mediaUrl, file),
            durationMs = rawDur,
            priorityAnchorMs = rawAnchorMs,
            language = language,
            existingRanges = existingRanges,
            priority = priority,
            modelId = asr.modelId,
            expectedRevision = asr.modelRevision,
        )

        val session = layerInference.transcribe(request, closeAudioFdAfterSubmit = true)
        activeSessions[mediaId] = session
        val sliceExpired = AtomicBoolean(false)
        var activeModelId = asr.modelId
        var activeModelRev = asr.modelRevision
        var effectiveDur = rawDur
        var lastCoveredMs = meta.coveredMs
        val etaEstimator = TranscriptionEtaEstimator()
        var outcome = BackgroundSliceOutcome(AutoTranscribePlanner.RESULT_PAUSED, completedNow = false)

        try {
            val collectBlock: suspend () -> Unit = {
                session.events.collect { ev ->
                    when (ev) {
                        is TranscriptionEvent.Queued -> {
                            updateTransient(mediaId) { it.copy(queuedAhead = ev.ahead) }
                            transcriptRepo.updateStatus(
                                feedId = episode.feedId,
                                epId = episode.id,
                                status = TranscriptStatus.QUEUED,
                                generation = generation,
                            )
                        }
                        is TranscriptionEvent.Started -> {
                            activeModelId = ev.modelId
                            activeModelRev = ev.revision
                            val startedDur = ev.durationMs
                            if (startedDur != null && startedDur > 0L) {
                                effectiveDur = startedDur
                            }
                            etaEstimator.onStarted(monotonicClockMs())
                            updateTransient(mediaId) {
                                it.copy(
                                    queuedAhead = null,
                                    estimatedRemainingMs = null,
                                    realtimeFactor = null,
                                )
                            }
                            transcriptRepo.updateStatus(
                                feedId = episode.feedId,
                                epId = episode.id,
                                status = TranscriptStatus.RUNNING,
                                generation = generation,
                                durationMs = effectiveDur,
                                modelId = activeModelId,
                                modelRevision = activeModelRev,
                            )
                        }
                        is TranscriptionEvent.Segments -> {
                            if (ev.isPreview) {
                                val preview = ev.segments.mapIndexed { idx, s ->
                                    TranscriptCue(
                                        sortMs = s.startMs,
                                        ordinal = idx,
                                        startMs = s.startMs,
                                        endMs = s.endMs,
                                        speaker = null,
                                        text = s.text,
                                    )
                                }
                                updateTransient(mediaId) { it.copy(previewCues = preview) }
                            } else {
                                val cues = ev.segments.mapIndexed { idx, s ->
                                    TranscriptCue(
                                        sortMs = s.startMs,
                                        ordinal = idx,
                                        startMs = s.startMs,
                                        endMs = s.endMs,
                                        speaker = null,
                                        text = s.text,
                                    )
                                }
                                val committed = transcriptRepo.commitChunkAtomic(
                                    feedId = episode.feedId,
                                    epId = episode.id,
                                    generation = generation,
                                    range = AudioTimeRange(ev.range.startMs, ev.range.endMs),
                                    cues = cues,
                                    durationMs = effectiveDur,
                                    modelId = activeModelId,
                                    modelRevision = activeModelRev,
                                )
                                val totalCoveredMs = committed?.coveredMs ?: (lastCoveredMs + ev.range.durationMs)
                                lastCoveredMs = totalCoveredMs
                                val eta = etaEstimator.onFinalizedChunk(
                                    chunkAudioMs = ev.range.durationMs,
                                    totalCoveredMs = totalCoveredMs,
                                    totalDurationMs = effectiveDur,
                                    nowWallMs = monotonicClockMs(),
                                )
                                // Drop preview cues now covered by the finalized chunk and publish measured ETA
                                updateTransient(mediaId) { cur ->
                                    cur.copy(
                                        previewCues = cur.previewCues.filterNot { p ->
                                            val ps = p.startMs ?: p.sortMs
                                            ps >= ev.range.startMs && ps < ev.range.endMs
                                        },
                                        estimatedRemainingMs = eta.estimatedRemainingMs,
                                        realtimeFactor = eta.realtimeFactor,
                                    )
                                }
                            }
                        }
                        is TranscriptionEvent.Progress -> {
                            val totalMs = ev.totalMs
                            if (totalMs != null && totalMs > 0L) {
                                effectiveDur = totalMs
                            }
                            if (ev.completedMs > lastCoveredMs) {
                                lastCoveredMs = ev.completedMs
                            }
                            val thermalReset = etaEstimator.onThermalChanged(ev.thermal, monotonicClockMs())
                            val eta = if (thermalReset) {
                                TranscriptionEtaSnapshot()
                            } else {
                                etaEstimator.snapshot(lastCoveredMs, effectiveDur)
                            }
                            updateTransient(mediaId) {
                                it.copy(
                                    thermal = mapThermal(ev.thermal),
                                    estimatedRemainingMs = eta.estimatedRemainingMs,
                                    realtimeFactor = eta.realtimeFactor,
                                )
                            }
                        }
                        is TranscriptionEvent.ThermalChanged -> {
                            val banner = mapThermal(ev.thermal)
                            val thermalReset = etaEstimator.onThermalChanged(ev.thermal, monotonicClockMs())
                            updateTransient(mediaId) { cur ->
                                if (thermalReset) {
                                    cur.copy(
                                        thermal = banner,
                                        estimatedRemainingMs = null,
                                        realtimeFactor = null,
                                    )
                                } else {
                                    cur.copy(thermal = banner)
                                }
                            }
                            if (priority == TranscriptionPriority.BACKGROUND &&
                                (ev.thermal == TranscriptionThermalState.PAUSED || ev.thermal == TranscriptionThermalState.CRITICAL)
                            ) {
                                outcome = BackgroundSliceOutcome(
                                    result = AutoTranscribePlanner.RESULT_PAUSED,
                                    completedNow = false,
                                    thermalBlocked = true,
                                )
                                session.cancel()
                            }
                        }
                        is TranscriptionEvent.Completed -> {
                            etaEstimator.reset()
                            updateTransient(mediaId) {
                                it.copy(estimatedRemainingMs = null, realtimeFactor = null)
                            }
                            val finalDur = ev.totalMs.takeIf { it > 0L } ?: effectiveDur
                            transcriptRepo.updateStatus(
                                feedId = episode.feedId,
                                epId = episode.id,
                                status = TranscriptStatus.READY,
                                generation = generation,
                                durationMs = finalDur,
                                modelId = activeModelId,
                                modelRevision = activeModelRev,
                            )
                            outcome = BackgroundSliceOutcome(
                                result = AutoTranscribePlanner.RESULT_READY,
                                completedNow = true,
                            )
                        }
                        is TranscriptionEvent.Failed -> {
                            etaEstimator.reset()
                            updateTransient(mediaId) {
                                it.copy(estimatedRemainingMs = null, realtimeFactor = null)
                            }
                            val isThermal = ev.error.code == InferenceErrorCode.INTERRUPTED &&
                                ev.error.message.contains("cool", ignoreCase = true)
                            val targetStatus = if (ev.resumable && priority == TranscriptionPriority.BACKGROUND) {
                                TranscriptStatus.PAUSED
                            } else {
                                TranscriptStatus.FAILED
                            }
                            transcriptRepo.updateStatus(
                                feedId = episode.feedId,
                                epId = episode.id,
                                status = targetStatus,
                                generation = generation,
                                lastError = ev.error.message,
                            )
                            outcome = BackgroundSliceOutcome(
                                result = if (ev.resumable) AutoTranscribePlanner.RESULT_PAUSED else AutoTranscribePlanner.RESULT_FAILED,
                                completedNow = false,
                                thermalBlocked = isThermal,
                            )
                        }
                        TranscriptionEvent.Cancelled -> {
                            etaEstimator.reset()
                            updateTransient(mediaId) {
                                it.copy(estimatedRemainingMs = null, realtimeFactor = null)
                            }
                            val intent = stopIntent.remove(mediaId)
                            val nextStatus = when {
                                sliceExpired.get() -> TranscriptStatus.PAUSED
                                intent == StopKind.CANCEL -> TranscriptStatus.CANCELLED
                                else -> TranscriptStatus.PAUSED
                            }
                            transcriptRepo.updateStatus(
                                feedId = episode.feedId,
                                epId = episode.id,
                                status = nextStatus,
                                generation = generation,
                                autoBlocked = if (intent == StopKind.CANCEL) true else null,
                            )
                            outcome = BackgroundSliceOutcome(
                                result = when {
                                    sliceExpired.get() -> AutoTranscribePlanner.RESULT_SLICE_LIMIT
                                    intent == StopKind.CANCEL -> AutoTranscribePlanner.RESULT_CANCELLED
                                    else -> AutoTranscribePlanner.RESULT_PAUSED
                                },
                                completedNow = false,
                            )
                        }
                    }
                }
            }

            if (sliceDeadlineMs != null) {
                val timeoutMs = (sliceDeadlineMs - System.currentTimeMillis()).coerceAtLeast(1_000L)
                val finished = withTimeoutOrNull(timeoutMs) {
                    collectBlock()
                    true
                }
                if (finished == null) {
                    sliceExpired.set(true)
                    session.cancel()
                    transcriptRepo.updateStatus(
                        feedId = episode.feedId,
                        epId = episode.id,
                        status = TranscriptStatus.PAUSED,
                        generation = generation,
                    )
                    outcome = BackgroundSliceOutcome(
                        result = AutoTranscribePlanner.RESULT_SLICE_LIMIT,
                        completedNow = false,
                    )
                }
            } else {
                collectBlock()
            }
        } catch (ce: CancellationException) {
            session.cancel()
            val intent = stopIntent.remove(mediaId)
            val latest = transcriptRepo.getTranscriptMeta(episode.feedId, episode.id)
            if (latest != null && latest.status != TranscriptStatus.READY) {
                transcriptRepo.updateStatus(
                    feedId = episode.feedId,
                    epId = episode.id,
                    status = if (intent == StopKind.CANCEL) TranscriptStatus.CANCELLED else TranscriptStatus.PAUSED,
                    generation = generation,
                    autoBlocked = if (intent == StopKind.CANCEL) true else null,
                )
            }
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Transcription failed for ${episode.mediaId}: ${t.javaClass.simpleName}: ${t.message}")
            transcriptRepo.updateStatus(
                feedId = episode.feedId,
                epId = episode.id,
                status = TranscriptStatus.FAILED,
                generation = generation,
                lastError = t.message?.take(120) ?: "Transcription failed",
            )
            outcome = BackgroundSliceOutcome(AutoTranscribePlanner.RESULT_FAILED, completedNow = false)
        } finally {
            activeSessions.remove(mediaId, session)
            reprioritizeJobs.remove(mediaId)?.cancel()
            runCatching { session.close() }
            clearTransient(mediaId)
        }
        return outcome
    }

    private fun updateTransient(
        mediaId: String,
        transform: (LiveTranscriptionTransient) -> LiveTranscriptionTransient,
    ) {
        _transientByMediaId.update { map ->
            val cur = map[mediaId] ?: LiveTranscriptionTransient()
            map + (mediaId to transform(cur))
        }
    }

    private fun clearTransient(mediaId: String) {
        _transientByMediaId.update { map ->
            if (mediaId in map) map - mediaId else map
        }
    }

    companion object {
        private const val TAG = "TranscriptionJob"
        const val REPRIORITIZE_DEBOUNCE_MS = 250L
        const val BACKGROUND_SLICE_MS = 8L * 60_000L

        internal fun mapThermal(state: TranscriptionThermalState): TranscriptThermalBanner = when (state) {
            TranscriptionThermalState.NORMAL -> TranscriptThermalBanner.NONE
            TranscriptionThermalState.REDUCED -> TranscriptThermalBanner.REDUCED
            TranscriptionThermalState.PAUSED -> TranscriptThermalBanner.PAUSED
            TranscriptionThermalState.CRITICAL -> TranscriptThermalBanner.CRITICAL
        }

        internal fun readinessMessage(readiness: TranscriptLayerReadiness): String = when (readiness) {
            TranscriptLayerReadiness.READY -> ""
            TranscriptLayerReadiness.LAYER_MISSING -> "Install Personal Layer for on-device transcription."
            TranscriptLayerReadiness.ACCESS_REQUIRED -> "Allow local inference access in Personal Layer."
            TranscriptLayerReadiness.MODEL_MISSING -> "Download the English transcription model in Layer AI & Models."
            TranscriptLayerReadiness.MODEL_DOWNLOADING -> "English transcription model is still downloading in Layer."
            TranscriptLayerReadiness.UNSUPPORTED -> "Update Personal Layer for on-device transcription."
        }

        internal fun guessAudioMime(mediaUrl: String, file: File): String {
            val clean = mediaUrl.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
            return when {
                clean.endsWith(".m4a") || clean.endsWith(".mp4") -> "audio/mp4"
                clean.endsWith(".ogg") || clean.endsWith(".oga") -> "audio/ogg"
                clean.endsWith(".opus") -> "audio/opus"
                clean.endsWith(".wav") -> "audio/wav"
                clean.endsWith(".aac") -> "audio/aac"
                clean.endsWith(".flac") -> "audio/flac"
                else -> "audio/mpeg"
            }
        }

        /**
         * Bounded content fingerprint (`size + mtime + first/last 4 KiB SHA-256`) so replaced audio
         * files invalidate stale ASR coverage without reading a 2-hour enclosure into memory.
         */
        fun computeMediaFingerprint(file: File, mediaUrl: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            val len = file.length()
            md.update(mediaUrl.toByteArray(Charsets.UTF_8))
            md.update(":$len:${file.lastModified()}:".toByteArray(Charsets.UTF_8))
            runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    val sampleSize = 4096
                    val buf = ByteArray(sampleSize)
                    val head = raf.read(buf, 0, minOf(sampleSize.toLong(), len).toInt())
                    if (head > 0) md.update(buf, 0, head)
                    if (len > sampleSize) {
                        raf.seek((len - sampleSize).coerceAtLeast(0L))
                        val tail = raf.read(buf, 0, sampleSize)
                        if (tail > 0) md.update(buf, 0, tail)
                    }
                }
            }
            return md.digest().take(12).joinToString("") { "%02x".format(it) }
        }
    }
}
