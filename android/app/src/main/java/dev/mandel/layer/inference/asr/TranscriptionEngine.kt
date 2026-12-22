package dev.mandel.layer.inference.asr

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import dev.mandel.layer.client.inference.AudioRange
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.TranscriptSegment
import dev.mandel.layer.client.inference.TranscriptionEvent
import dev.mandel.layer.client.inference.TranscriptionPriority
import dev.mandel.layer.client.inference.TranscriptionThermalState
import dev.mandel.layer.client.inference.TranscriptionWire
import dev.mandel.layer.inference.LocalInferenceScheduler
import dev.mandel.layer.inference.LocalModelSlot
import dev.mandel.layer.inference.LocalWorkPriority
import dev.mandel.layer.inference.ModelCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Live control handle for an in-flight transcription request inside `InferenceService`.
 */
class ActiveTranscriptionHandle {
    private val cancelled = AtomicBoolean(false)
    private val plannerRef = AtomicReference<WindowPlanner?>(null)
    private val pendingAnchorRef = AtomicReference<Long?>(null)

    val isCancelled: Boolean
        get() = cancelled.get()

    internal fun attachPlanner(planner: WindowPlanner) {
        plannerRef.set(planner)
        pendingAnchorRef.getAndSet(null)?.let { planner.reprioritize(it) }
    }

    fun reprioritize(anchorMs: Long) {
        val clamped = anchorMs.coerceAtLeast(0L)
        val planner = plannerRef.get()
        if (planner != null) {
            planner.reprioritize(clamped)
        } else {
            pendingAnchorRef.set(clamped)
        }
    }

    fun cancel() {
        cancelled.set(true)
    }
}

/**
 * Shared on-device ASR orchestration engine inside Layer's `:inference` process.
 *
 * Pipeline:
 * `Read-only FD -> AudioWindowDecoder -> SileroSegmenter -> ParakeetRecognizer -> TranscriptAssembler`
 *
 * Guarantees:
 * - Exclusive local residency via [LocalInferenceScheduler] (never co-resident with Gemma 4).
 * - Interactive preempts background cleanly at the next chunk boundary.
 * - Thermal safety via [ThermalGovernor] with hysteresis (`NORMAL`/`REDUCED`/`PAUSED`/`CRITICAL`).
 * - Playhead-first radiating scheduling with live `reprioritize(anchorMs)`.
 * - Real measured progress (`completedMs = union(finalizedRanges)` / `totalMs`).
 * - Strictly local execution (never transmits audio over the network).
 */
class TranscriptionEngine(
    context: Context,
    private val scheduler: LocalInferenceScheduler,
    private val thermalGovernor: ThermalGovernor,
    val recognizer: ParakeetRecognizer = ParakeetRecognizer(context),
) {
    private val appContext = context.applicationContext

    fun transcribe(
        req: TranscriptionWire.WireRequest,
        fd: ParcelFileDescriptor,
        handle: ActiveTranscriptionHandle,
        closeFdOnFinish: Boolean = false,
    ): Flow<TranscriptionEvent> = channelFlow {
        val modelSpec = resolveModelSpec(req)
        if (modelSpec == null) {
            send(
                TranscriptionEvent.Failed(
                    error = InferenceError(
                        InferenceErrorCode.MODEL_MISSING,
                        "Requested transcription model '${req.modelId}' isn't available.",
                    ),
                    resumable = false,
                ),
            )
            return@channelFlow
        }

        if (!ModelCatalog.isInstalled(appContext, modelSpec.id)) {
            send(
                TranscriptionEvent.Failed(
                    error = InferenceError(
                        InferenceErrorCode.MODEL_MISSING,
                        "${modelSpec.label} isn't downloaded yet. Open Layer → AI & Models to download it.",
                    ),
                    resumable = true,
                ),
            )
            return@channelFlow
        }

        if (req.expectedRevision != null && req.expectedRevision != modelSpec.revision) {
            send(
                TranscriptionEvent.Failed(
                    error = InferenceError(
                        InferenceErrorCode.MODEL_MISSING,
                        "Installed model revision (${modelSpec.revision}) doesn't match requested revision (${req.expectedRevision}).",
                    ),
                    resumable = false,
                ),
            )
            return@channelFlow
        }

        if (req.language.lowercase().substringBefore('-').substringBefore('_') !in modelSpec.languages) {
            send(
                TranscriptionEvent.Failed(
                    error = InferenceError(
                        InferenceErrorCode.UNSUPPORTED_INPUT,
                        "${modelSpec.label} currently supports English transcription only.",
                    ),
                    resumable = false,
                ),
            )
            return@channelFlow
        }

        val workPriority = when (req.priority) {
            TranscriptionPriority.INTERACTIVE -> LocalWorkPriority.INTERACTIVE
            TranscriptionPriority.BACKGROUND -> LocalWorkPriority.BACKGROUND
        }

        val ahead = scheduler.queuedAhead(workPriority)
        if (ahead > 0) {
            send(TranscriptionEvent.Queued(ahead))
        }

        var activeLease: LocalInferenceScheduler.Lease? = try {
            scheduler.acquire(
                slot = LocalModelSlot.ASR,
                priority = workPriority,
            )
        } catch (oom: LocalInferenceScheduler.InsufficientMemoryException) {
            send(
                TranscriptionEvent.Failed(
                    error = InferenceError(InferenceErrorCode.BUSY, oom.message ?: "Not enough memory for on-device transcription."),
                    resumable = true,
                ),
            )
            return@channelFlow
        }

        val thermalBinding = thermalGovernor.attach(appContext)
        var decoder: AudioWindowDecoder? = null
        var segmenter: SileroSegmenter? = null
        var prefetcher: WindowPrefetcher? = null

        try {
            var lastThermal = thermalGovernor.evaluate()
            if (lastThermal != TranscriptionThermalState.NORMAL) {
                send(TranscriptionEvent.ThermalChanged(lastThermal))
            }

            if (thermalGovernor.shouldStopAndDefer(req.priority)) {
                if (lastThermal == TranscriptionThermalState.CRITICAL) {
                    recognizer.unloadNow()
                }
                send(
                    TranscriptionEvent.Failed(
                        error = InferenceError(
                            if (lastThermal == TranscriptionThermalState.CRITICAL) InferenceErrorCode.INTERRUPTED else InferenceErrorCode.BUSY,
                            if (lastThermal == TranscriptionThermalState.CRITICAL) "Stopped to protect your phone · Resume later."
                            else "Paused while your phone cools.",
                        ),
                        resumable = true,
                    ),
                )
                return@channelFlow
            }

            val activeDecoder = try {
                AudioWindowDecoder(fd).also { decoder = it }
            } catch (ue: AudioWindowDecoder.UnsupportedAudioException) {
                send(
                    TranscriptionEvent.Failed(
                        error = InferenceError(InferenceErrorCode.UNSUPPORTED_INPUT, ue.message ?: "Unsupported audio format."),
                        resumable = false,
                    ),
                )
                return@channelFlow
            }
            val activePrefetcher = WindowPrefetcher(
                scope = this,
                decodeDispatcher = Dispatchers.IO,
                decodeFn = { range, cancelCheck -> activeDecoder.decodeWindow(range, cancelCheck) },
            ).also { prefetcher = it }

            val rawDurationMs = activeDecoder.durationMs ?: req.durationMs
            val vadFile = File(ModelCatalog.installedDir(appContext, modelSpec.id), ModelCatalog.ASSET_SILERO_VAD)
            val activeSegmenter = SileroSegmenter(vadFile.absolutePath).also { segmenter = it }

            val planner = WindowPlanner(
                totalDurationMs = rawDurationMs,
                initialAnchorMs = req.priorityAnchorMs,
                existingRanges = req.existingRanges,
                priority = req.priority,
            )
            handle.attachPlanner(planner)

            send(
                TranscriptionEvent.Started(
                    modelId = modelSpec.id,
                    revision = modelSpec.revision,
                    durationMs = rawDurationMs,
                ),
            )

            // Emit initial truthful coverage progress (for resumed episodes).
            send(
                TranscriptionEvent.Progress(
                    completedMs = planner.completedMs,
                    totalMs = planner.knownTotalMs,
                    thermal = lastThermal,
                ),
            )

            var lastProgressEmitMs = System.currentTimeMillis()
            var completedAnyWindow = false

            while (true) {
                currentCoroutineContext().ensureActive()
                if (handle.isCancelled) {
                    send(TranscriptionEvent.Cancelled)
                    return@channelFlow
                }
                if (activeLease?.isPreempted == true) {
                    send(
                        TranscriptionEvent.Failed(
                            error = InferenceError(InferenceErrorCode.BUSY, "Paused for an active on-device request."),
                            resumable = true,
                        ),
                    )
                    return@channelFlow
                }

                // Check thermal policy with pause loop for interactive SEVERE state;
                // always discard any in-flight prefetch and release the exclusive ASR lease
                // before PAUSED cooldown delays.
                val thermalOk = awaitSafeThermalState(
                    thermalGovernor = thermalGovernor,
                    priority = req.priority,
                    handle = handle,
                    getLease = { activeLease },
                    releaseLease = {
                        activePrefetcher.discard()
                        activeLease?.let {
                            activeLease = null
                            it.release()
                        }
                    },
                    lastThermal = lastThermal,
                    onThermalChanged = { nextThermal ->
                        lastThermal = nextThermal
                        send(TranscriptionEvent.ThermalChanged(nextThermal))
                    },
                    onAbort = { code, message ->
                        if (code == InferenceErrorCode.INTERRUPTED) {
                            recognizer.unloadNow()
                        }
                        send(TranscriptionEvent.Failed(InferenceError(code, message), resumable = true))
                    },
                )
                if (!thermalOk) {
                    if (handle.isCancelled) {
                        send(TranscriptionEvent.Cancelled)
                    }
                    return@channelFlow
                }

                // Yield between windows if a peer waiter (e.g. Reed on-device Gemma) is queued,
                // or re-acquire after releasing the lease for a thermal cooldown.
                val shouldYield = completedAnyWindow && scheduler.hasWaiting(workPriority)
                if (activeLease == null || shouldYield) {
                    activePrefetcher.discard()
                    completedAnyWindow = false
                    val prevLease = activeLease
                    activeLease = null
                    activeLease = try {
                        yieldAndReacquireIfWaiting(
                            scheduler = scheduler,
                            currentLease = prevLease,
                            workPriority = workPriority,
                            forceYield = shouldYield,
                        )
                    } catch (oom: LocalInferenceScheduler.InsufficientMemoryException) {
                        send(
                            TranscriptionEvent.Failed(
                                error = InferenceError(
                                    InferenceErrorCode.BUSY,
                                    oom.message ?: "Not enough memory for on-device transcription.",
                                ),
                                resumable = true,
                            ),
                        )
                        return@channelFlow
                    }
                    continue
                }

                if (!ModelCatalog.isInstalled(appContext, modelSpec.id)) {
                    recognizer.unloadNow()
                    send(
                        TranscriptionEvent.Failed(
                            error = InferenceError(InferenceErrorCode.MODEL_MISSING, "${modelSpec.label} was removed."),
                            resumable = true,
                        ),
                    )
                    return@channelFlow
                }

                val planned = planner.nextWindow() ?: break

                val callCtx = currentCoroutineContext()
                val decoded = activePrefetcher.obtain(
                    planned = planned,
                    isCancelled = { handle.isCancelled || !callCtx.isActive },
                )

                // If the user reprioritized while decoding a non-critical window, drop stale preview work.
                if (planned.isPreview && planner.currentEpoch != planned.epoch) {
                    continue
                }

                if (decoded.reachedEof) {
                    val maxCoveredEnd = planner.coveredRanges().maxOfOrNull { it.endMs } ?: 0L
                    val eofMs = maxOf(decoded.actualEndMs, maxCoveredEnd)
                    if (planner.knownTotalMs == null || decoded.actualEndMs < planned.range.endMs) {
                        planner.setKnownDuration(eofMs)
                    }
                }

                val effectiveRange = AudioRange(
                    startMs = decoded.actualStartMs,
                    endMs = decoded.actualEndMs.coerceAtLeast(decoded.actualStartMs),
                )

                if (effectiveRange.isEmpty && decoded.reachedEof) {
                    val maxCoveredEnd = planner.coveredRanges().maxOfOrNull { it.endMs } ?: 0L
                    val knownDuration = maxOf(decoded.actualStartMs, maxCoveredEnd)
                    val prevDuration = planner.knownTotalMs
                    if (knownDuration <= 0L) {
                        break
                    }
                    planner.setKnownDuration(knownDuration)
                    if (planner.isComplete()) {
                        break
                    }
                    // Guard against repeating an interior gap on a malformed/unseekable file if duration didn't shrink.
                    if (prevDuration != null && knownDuration >= prevDuration && decoded.actualStartMs < maxCoveredEnd) {
                        planner.markCovered(planned.range)
                        if (planner.isComplete()) break
                    }
                    continue
                }

                // Overlap MediaCodec decode of window N+1 on Dispatchers.IO while Silero VAD +
                // Parakeet ONNX recognize window N on this coroutine. At most 1 decode is ever in
                // flight, preserving strict single-owner MediaExtractor/MediaCodec access.
                if (!decoded.reachedEof && !handle.isCancelled && activeLease?.isPreempted != true) {
                    val assumingCovered = if (planned.isPreview) null else effectiveRange
                    val nextCandidate = planner.peekNextWindow(assumingCovered = assumingCovered)
                    if (nextCandidate != null) {
                        activePrefetcher.prefetch(
                            candidate = nextCandidate,
                            isCancelled = {
                                handle.isCancelled ||
                                    !callCtx.isActive ||
                                    activeLease?.isPreempted == true ||
                                    planner.currentEpoch != nextCandidate.epoch
                            },
                        )
                    }
                }

                val threads = thermalGovernor.recommendedThreads(req.priority).coerceAtLeast(1)

                if (planned.isPreview) {
                    val previewSegments = recognizePreview(
                        modelId = modelSpec.id,
                        samples16k = decoded.samples16k,
                        range = effectiveRange,
                        numThreads = threads,
                        segmenter = activeSegmenter,
                    )
                    if (previewSegments.isNotEmpty() && !handle.isCancelled && planner.currentEpoch == planned.epoch) {
                        val ev = TranscriptionEvent.Segments(
                            range = effectiveRange,
                            segments = previewSegments,
                            isPreview = true,
                        )
                        for (split in TranscriptionWire.splitOversizedSegments(ev)) {
                            send(split)
                        }
                    }
                    completedAnyWindow = true
                    continue
                }

                // Durable finalized window: Silero VAD -> Parakeet recognition -> overlap reconciliation.
                val speechChunks = activeSegmenter.segment(decoded.samples16k, effectiveRange.startMs)
                val allWindowSegments = ArrayList<TranscriptSegment>()

                if (speechChunks.isNotEmpty()) {
                    val chunkWordLists = ArrayList<Pair<SpeechChunk, List<TimedWord>>>(speechChunks.size)
                    for (chunk in speechChunks) {
                        currentCoroutineContext().ensureActive()
                        if (handle.isCancelled) {
                            send(TranscriptionEvent.Cancelled)
                            return@channelFlow
                        }
                        if (activeLease?.isPreempted == true) {
                            send(
                                TranscriptionEvent.Failed(
                                    error = InferenceError(InferenceErrorCode.BUSY, "Paused for an active on-device request."),
                                    resumable = true,
                                ),
                            )
                            return@channelFlow
                        }

                        val curThermal = thermalGovernor.evaluate()
                        if (curThermal != lastThermal) {
                            lastThermal = curThermal
                            send(TranscriptionEvent.ThermalChanged(curThermal))
                        }
                        if (curThermal == TranscriptionThermalState.CRITICAL) {
                            recognizer.unloadNow()
                            send(
                                TranscriptionEvent.Failed(
                                    error = InferenceError(InferenceErrorCode.INTERRUPTED, "Stopped to protect your phone · Resume later."),
                                    resumable = true,
                                ),
                            )
                            return@channelFlow
                        }

                        val activeThreads = thermalGovernor.recommendedThreads(req.priority).coerceAtLeast(1)
                        val recOut = recognizer.recognize(
                            modelId = modelSpec.id,
                            samples16k = chunk.samples,
                            numThreads = activeThreads,
                        )
                        val words = TranscriptAssembler.tokensToWords(recOut.tokens, chunk.startMs, chunk.endMs)
                        if (words.isNotEmpty()) {
                            chunkWordLists += chunk to words
                        } else {
                            val fallback = recOut.text.trim().replace(Regex("\\s+"), " ")
                            if (fallback.isNotEmpty()) {
                                chunkWordLists += chunk to listOf(TimedWord(fallback, chunk.startMs, chunk.endMs))
                            }
                        }
                    }

                    // Reconcile any forced-split 1.5s overlaps between consecutive chunks inside this window.
                    for (i in 1 until chunkWordLists.size) {
                        val (curChunk, curWords) = chunkWordLists[i]
                        val ovStart = curChunk.overlapStartMs
                        val ovEnd = curChunk.overlapEndMs
                        if (ovStart != null && ovEnd != null) {
                            val (prevChunk, prevWords) = chunkWordLists[i - 1]
                            val (fixedPrev, fixedCur) = TranscriptAssembler.reconcileOverlap(
                                previous = prevWords,
                                next = curWords,
                                overlapStartMs = ovStart,
                                overlapEndMs = ovEnd,
                            )
                            chunkWordLists[i - 1] = prevChunk to fixedPrev
                            chunkWordLists[i] = curChunk to fixedCur
                        }
                    }

                    val mergedWords = chunkWordLists.flatMap { it.second }
                    allWindowSegments += TranscriptAssembler.wordsToSegments(
                        words = mergedWords,
                        rangeStartMs = effectiveRange.startMs,
                        rangeEndMs = effectiveRange.endMs,
                    )
                }

                // Emit finalized chunk atomically (even if silence-only with empty segments!).
                val segmentsEvent = TranscriptionEvent.Segments(
                    range = effectiveRange,
                    segments = allWindowSegments,
                    isPreview = false,
                )
                for (split in TranscriptionWire.splitOversizedSegments(segmentsEvent)) {
                    send(split)
                }

                val completedMs = planner.markCovered(effectiveRange)
                val now = System.currentTimeMillis()
                if (now - lastProgressEmitMs >= MIN_PROGRESS_INTERVAL_MS || planner.isComplete()) {
                    lastProgressEmitMs = now
                    send(
                        TranscriptionEvent.Progress(
                            completedMs = completedMs,
                            totalMs = planner.knownTotalMs,
                            thermal = lastThermal,
                        ),
                    )
                }

                completedAnyWindow = true

                if (decoded.reachedEof && planner.isComplete()) {
                    break
                }
            }

            val finalTotal = planner.knownTotalMs ?: planner.completedMs
            send(
                TranscriptionEvent.Progress(
                    completedMs = planner.completedMs,
                    totalMs = finalTotal,
                    thermal = lastThermal,
                ),
            )
            send(TranscriptionEvent.Completed(totalMs = finalTotal))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Transcription failed", t)
            send(
                TranscriptionEvent.Failed(
                    error = InferenceError(
                        InferenceErrorCode.ENGINE_FAILED,
                        t.message?.takeIf { it.isNotBlank() } ?: "On-device transcription failed.",
                    ),
                    resumable = true,
                ),
            )
        } finally {
            withContext(NonCancellable) {
                runCatching { prefetcher?.discard() }
            }
            runCatching { segmenter?.close() }
            runCatching { decoder?.close() }
            runCatching { thermalBinding.close() }
            if (closeFdOnFinish) {
                runCatching { fd.close() }
            }
            activeLease?.let {
                activeLease = null
                it.release()
            }
        }
    }.flowOn(Dispatchers.Default)

    suspend fun unloadIfIdle(idleMs: Long = 90_000L) {
        if (recognizer.unloadIfIdle(idleMs)) {
            scheduler.markUnloaded(LocalModelSlot.ASR)
        }
    }

    suspend fun unloadNow() {
        recognizer.unloadNow()
        scheduler.markUnloaded(LocalModelSlot.ASR)
    }

    private suspend fun recognizePreview(
        modelId: String,
        samples16k: FloatArray,
        range: AudioRange,
        numThreads: Int,
        segmenter: SileroSegmenter,
    ): List<TranscriptSegment> {
        if (samples16k.isEmpty()) return emptyList()
        val chunks = segmenter.segment(samples16k, range.startMs)
        if (chunks.isEmpty()) return emptyList()
        val out = ArrayList<TranscriptSegment>()
        for (c in chunks) {
            val recOut = recognizer.recognize(modelId, c.samples, numThreads)
            out += TranscriptAssembler.assemble(recOut.tokens, recOut.text, c.startMs, c.endMs)
        }
        return out
    }

    private fun resolveModelSpec(req: TranscriptionWire.WireRequest) =
        req.modelId?.takeIf { it.isNotBlank() }?.let { ModelCatalog.asrById(it) }
            ?: ModelCatalog.ASR_MODELS.firstOrNull()

    companion object {
        private const val TAG = "LayerTranscriptionEng"
        private const val MIN_PROGRESS_INTERVAL_MS = 250L
        private const val THERMAL_PAUSE_POLL_MS = 2_000L

        /**
         * Yields [currentLease] if a waiter with priority at least [workPriority] is queued (or if
         * [forceYield] is true), or acquires a fresh [LocalModelSlot.ASR] lease when [currentLease]
         * was previously released (e.g. during a thermal cooldown).
         */
        internal suspend fun yieldAndReacquireIfWaiting(
            scheduler: LocalInferenceScheduler,
            currentLease: LocalInferenceScheduler.Lease?,
            workPriority: LocalWorkPriority,
            forceYield: Boolean = false,
        ): LocalInferenceScheduler.Lease {
            if (currentLease != null) {
                if (!forceYield && !scheduler.hasWaiting(workPriority)) {
                    return currentLease
                }
                currentLease.release()
            }
            return scheduler.acquire(
                slot = LocalModelSlot.ASR,
                priority = workPriority,
            )
        }

        /**
         * Evaluates [thermalGovernor] and waits out `PAUSED` cooldowns for interactive transcription.
         * Always invokes [releaseLease] BEFORE delaying so queued on-device Gemma requests are never
         * blocked while the device cools down.
         */
        internal suspend fun awaitSafeThermalState(
            thermalGovernor: ThermalGovernor,
            priority: TranscriptionPriority,
            handle: ActiveTranscriptionHandle,
            getLease: () -> LocalInferenceScheduler.Lease?,
            releaseLease: suspend () -> Unit,
            lastThermal: TranscriptionThermalState,
            onThermalChanged: suspend (TranscriptionThermalState) -> Unit,
            onAbort: suspend (InferenceErrorCode, String) -> Unit,
            pollDelayMs: Long = THERMAL_PAUSE_POLL_MS,
        ): Boolean {
            var observed = lastThermal
            while (true) {
                currentCoroutineContext().ensureActive()
                if (handle.isCancelled) return false
                if (getLease()?.isPreempted == true) {
                    onAbort(InferenceErrorCode.BUSY, "Paused for an active on-device request.")
                    return false
                }

                val cur = thermalGovernor.evaluate()
                if (cur != observed) {
                    observed = cur
                    onThermalChanged(cur)
                }

                if (cur == TranscriptionThermalState.CRITICAL) {
                    onAbort(InferenceErrorCode.INTERRUPTED, "Stopped to protect your phone · Resume later.")
                    return false
                }
                if (cur == TranscriptionThermalState.PAUSED) {
                    if (priority == TranscriptionPriority.BACKGROUND) {
                        onAbort(InferenceErrorCode.BUSY, "Deferred while your phone cools.")
                        return false
                    }
                    releaseLease()
                    delay(pollDelayMs)
                    continue
                }
                return true
            }
        }
    }
}

/**
 * Single-slot decode-ahead pipeline that overlaps MediaCodec decoding of window `N+1` with
 * Parakeet ONNX recognition of window `N` while enforcing strict single-owner sequential access
 * to [AudioWindowDecoder] (at most one `decodeFn` invocation is ever active at a time).
 */
internal class WindowPrefetcher(
    private val scope: CoroutineScope,
    private val decodeDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val decodeFn: (AudioRange, () -> Boolean) -> DecodedAudioWindow,
) {
    private data class InFlight(
        val planned: PlannedWindow,
        val cancelFlag: AtomicBoolean,
        val deferred: Deferred<Result<DecodedAudioWindow>>,
    )

    private var inFlight: InFlight? = null

    fun prefetch(
        candidate: PlannedWindow,
        isCancelled: () -> Boolean,
    ) {
        check(inFlight == null) { "Previous prefetch must be consumed or discarded before starting a new one." }
        val localCancel = AtomicBoolean(false)
        val deferred = scope.async(decodeDispatcher) {
            runCatching {
                decodeFn(candidate.range) { localCancel.get() || isCancelled() }
            }
        }
        inFlight = InFlight(candidate, localCancel, deferred)
    }

    suspend fun obtain(
        planned: PlannedWindow,
        isCancelled: () -> Boolean,
    ): DecodedAudioWindow {
        val current = inFlight
        if (current != null) {
            if (current.planned == planned) {
                try {
                    val res = current.deferred.await()
                    inFlight = null
                    val err = res.exceptionOrNull()
                    if (err == null) {
                        return res.getOrThrow()
                    }
                    if (err !is CancellationException || isCancelled()) {
                        throw err
                    }
                } catch (ce: CancellationException) {
                    inFlight = null
                    current.cancelFlag.set(true)
                    current.deferred.cancel()
                    withContext(NonCancellable) {
                        runCatching { current.deferred.join() }
                    }
                    throw ce
                }
            } else {
                inFlight = null
                current.cancelFlag.set(true)
                current.deferred.cancel()
                withContext(NonCancellable) {
                    runCatching { current.deferred.join() }
                }
            }
        }
        return withContext(decodeDispatcher) {
            decodeFn(planned.range, isCancelled)
        }
    }

    suspend fun discard() {
        val current = inFlight ?: return
        inFlight = null
        current.cancelFlag.set(true)
        current.deferred.cancel()
        withContext(NonCancellable) {
            runCatching { current.deferred.join() }
        }
    }
}
