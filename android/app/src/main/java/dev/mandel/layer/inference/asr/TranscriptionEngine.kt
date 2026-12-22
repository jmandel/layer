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
import dev.mandel.layer.inference.AsrArchitecture
import dev.mandel.layer.inference.LocalInferenceScheduler
import dev.mandel.layer.inference.LocalModelSlot
import dev.mandel.layer.inference.LocalModelSpec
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
    val liteRtTranscriber: LiteRtAudioTranscriber = LiteRtAudioTranscriber(context),
    private val preferredAsrModelIdProvider: () -> String? = { null },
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

        val reqLang = req.language.trim().lowercase().substringBefore('-').substringBefore('_')
        val langSupported = reqLang in modelSpec.languages ||
            (modelSpec.architecture == AsrArchitecture.SENSE_VOICE && (reqLang.isEmpty() || reqLang == "auto")) ||
            (modelSpec.architecture == AsrArchitecture.LITERT_AUDIO_TRANSCRIBER && (reqLang.isEmpty() || reqLang == "auto"))
        if (!langSupported) {
            val supportedDesc = if (modelSpec.languages == setOf("en")) {
                "English transcription only"
            } else {
                "languages: ${modelSpec.languages.sorted().joinToString(", ")}"
            }
            send(
                TranscriptionEvent.Failed(
                    error = InferenceError(
                        InferenceErrorCode.UNSUPPORTED_INPUT,
                        "${modelSpec.label} currently supports $supportedDesc.",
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
                    unloadBackendsNow()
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

            val isLiteRt = modelSpec.architecture == AsrArchitecture.LITERT_AUDIO_TRANSCRIBER
            // Never allow two ASR engines (LiteRT TPU/CPU vs Sherpa-ONNX) to overlap in RAM.
            if (isLiteRt) {
                recognizer.unloadNow()
            } else {
                liteRtTranscriber.unloadNow()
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
            val activeSegmenter = if (isLiteRt) {
                null
            } else {
                val vadFile = File(ModelCatalog.installedDir(appContext, modelSpec.id), ModelCatalog.ASSET_SILERO_VAD)
                SileroSegmenter(vadFile.absolutePath).also { segmenter = it }
            }

            val windowSizeMs = windowSizeFor(modelSpec)
            val planner = WindowPlanner(
                totalDurationMs = rawDurationMs,
                initialAnchorMs = req.priorityAnchorMs,
                existingRanges = req.existingRanges,
                priority = req.priority,
                windowSizeMs = windowSizeMs,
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

            windowLoop@ while (true) {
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
                        recognizer.shrinkPool(1)
                        activeLease?.let {
                            activeLease = null
                            it.release()
                        }
                    },
                    lastThermal = lastThermal,
                    onThermalChanged = { nextThermal ->
                        lastThermal = nextThermal
                        if (nextThermal == TranscriptionThermalState.REDUCED ||
                            nextThermal == TranscriptionThermalState.PAUSED
                        ) {
                            recognizer.shrinkPool(1)
                        }
                        send(TranscriptionEvent.ThermalChanged(nextThermal))
                    },
                    onAbort = { code, message ->
                        if (code == InferenceErrorCode.INTERRUPTED) {
                            unloadBackendsNow()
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
                    unloadBackendsNow()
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

                val topology = thermalGovernor.recommendedWorkerTopology(req.priority, modelSpec.parallelWorkersCap)
                val previewThreads = topology.threadsPerWorker.coerceAtLeast(1)

                if (planned.isPreview) {
                    val previewSegments = if (isLiteRt) {
                        liteRtTranscriber.transcribeWindow(
                            modelId = modelSpec.id,
                            samples16k = decoded.samples16k,
                            windowStartMs = effectiveRange.startMs,
                            windowEndMs = effectiveRange.endMs,
                        )
                    } else {
                        recognizePreview(
                            modelId = modelSpec.id,
                            samples16k = decoded.samples16k,
                            range = effectiveRange,
                            numThreads = previewThreads,
                            language = req.language,
                            segmenter = activeSegmenter!!,
                        )
                    }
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

                val allWindowSegments = ArrayList<TranscriptSegment>()

                if (isLiteRt) {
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

                    val preThermal = thermalGovernor.evaluate()
                    if (preThermal != lastThermal) {
                        lastThermal = preThermal
                        send(TranscriptionEvent.ThermalChanged(preThermal))
                    }
                    if (preThermal == TranscriptionThermalState.CRITICAL) {
                        unloadBackendsNow()
                        send(
                            TranscriptionEvent.Failed(
                                error = InferenceError(InferenceErrorCode.INTERRUPTED, "Stopped to protect your phone · Resume later."),
                                resumable = true,
                            ),
                        )
                        return@channelFlow
                    }
                    if (preThermal == TranscriptionThermalState.PAUSED) {
                        if (req.priority == TranscriptionPriority.BACKGROUND) {
                            send(
                                TranscriptionEvent.Failed(
                                    error = InferenceError(InferenceErrorCode.BUSY, "Deferred while your phone cools."),
                                    resumable = true,
                                ),
                            )
                            return@channelFlow
                        }
                        activePrefetcher.discard()
                        continue@windowLoop
                    }

                    allWindowSegments += liteRtTranscriber.transcribeWindow(
                        modelId = modelSpec.id,
                        samples16k = decoded.samples16k,
                        windowStartMs = effectiveRange.startMs,
                        windowEndMs = effectiveRange.endMs,
                    )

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
                    val postThermal = thermalGovernor.evaluate()
                    if (postThermal != lastThermal) {
                        lastThermal = postThermal
                        send(TranscriptionEvent.ThermalChanged(postThermal))
                    }
                    if (postThermal == TranscriptionThermalState.CRITICAL) {
                        unloadBackendsNow()
                        send(
                            TranscriptionEvent.Failed(
                                error = InferenceError(InferenceErrorCode.INTERRUPTED, "Stopped to protect your phone · Resume later."),
                                resumable = true,
                            ),
                        )
                        return@channelFlow
                    }
                } else {
                    // Durable finalized window: Silero VAD -> multi-worker/single-worker ONNX recognition -> overlap reconciliation.
                    val speechChunks = activeSegmenter!!.segment(decoded.samples16k, effectiveRange.startMs)

                    if (speechChunks.isNotEmpty()) {
                        val chunkWordLists = ArrayList<Pair<SpeechChunk, List<TimedWord>>>(speechChunks.size)
                        val curTopology = thermalGovernor.recommendedWorkerTopology(req.priority, modelSpec.parallelWorkersCap)
                        if (curTopology.workers >= 2 && speechChunks.size >= 2) {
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
                            val batchOutputs = recognizer.recognizeBatch(
                                modelId = modelSpec.id,
                                chunks = speechChunks.map { it.samples },
                                workers = curTopology.workers,
                                threadsPerWorker = curTopology.threadsPerWorker,
                                language = req.language,
                                shouldContinue = {
                                    !handle.isCancelled &&
                                        activeLease?.isPreempted != true &&
                                        thermalGovernor.evaluate() != TranscriptionThermalState.CRITICAL
                                },
                            )

                            // Re-check control & thermal state immediately after batch completes.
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
                            val postThermal = thermalGovernor.evaluate()
                            if (postThermal != lastThermal) {
                                lastThermal = postThermal
                                if (postThermal == TranscriptionThermalState.REDUCED ||
                                    postThermal == TranscriptionThermalState.PAUSED
                                ) {
                                    recognizer.shrinkPool(1)
                                }
                                send(TranscriptionEvent.ThermalChanged(postThermal))
                            }
                            if (postThermal == TranscriptionThermalState.CRITICAL) {
                                unloadBackendsNow()
                                send(
                                    TranscriptionEvent.Failed(
                                        error = InferenceError(InferenceErrorCode.INTERRUPTED, "Stopped to protect your phone · Resume later."),
                                        resumable = true,
                                    ),
                                )
                                return@channelFlow
                            }

                            for (idx in speechChunks.indices) {
                                val chunk = speechChunks[idx]
                                val recOut = batchOutputs.getOrNull(idx) ?: continue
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
                        } else {
                            if (curTopology.workers <= 1 && recognizer.loadedWorkerCount > 1) {
                                recognizer.shrinkPool(1)
                            }
                            when (
                                val outcome = recognizeChunksSequentially(
                                    speechChunks = speechChunks,
                                    modelSpec = modelSpec,
                                    priority = req.priority,
                                    language = req.language,
                                    thermalGovernor = thermalGovernor,
                                    recognizer = recognizer,
                                    handle = handle,
                                    isPreempted = { activeLease?.isPreempted == true },
                                    lastThermal = lastThermal,
                                    onThermalChanged = { nextThermal ->
                                        lastThermal = nextThermal
                                        send(TranscriptionEvent.ThermalChanged(nextThermal))
                                    },
                                    onCriticalUnload = { unloadBackendsNow() },
                                )
                            ) {
                                is ChunkLoopOutcome.Completed -> chunkWordLists += outcome.chunkWordLists
                                ChunkLoopOutcome.Cancelled -> {
                                    send(TranscriptionEvent.Cancelled)
                                    return@channelFlow
                                }
                                ChunkLoopOutcome.PausedForCooldown -> {
                                    activePrefetcher.discard()
                                    continue@windowLoop
                                }
                                is ChunkLoopOutcome.Failed -> {
                                    send(
                                        TranscriptionEvent.Failed(
                                            error = InferenceError(outcome.code, outcome.message),
                                            resumable = true,
                                        ),
                                    )
                                    return@channelFlow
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

    suspend fun unloadBackendsNow() {
        recognizer.unloadNow()
        liteRtTranscriber.unloadNow()
    }

    suspend fun unloadIfIdle(idleMs: Long = 90_000L) {
        val unloadedSherpa = recognizer.unloadIfIdle(idleMs)
        val unloadedLiteRt = liteRtTranscriber.unloadIfIdle(idleMs)
        if ((unloadedSherpa || unloadedLiteRt) && !recognizer.isLoaded && !liteRtTranscriber.isLoaded) {
            scheduler.markUnloaded(LocalModelSlot.ASR)
        }
    }

    suspend fun unloadNow() {
        unloadBackendsNow()
        scheduler.markUnloaded(LocalModelSlot.ASR)
    }

    private suspend fun recognizePreview(
        modelId: String,
        samples16k: FloatArray,
        range: AudioRange,
        numThreads: Int,
        language: String,
        segmenter: SileroSegmenter,
    ): List<TranscriptSegment> {
        if (samples16k.isEmpty()) return emptyList()
        val chunks = segmenter.segment(samples16k, range.startMs)
        if (chunks.isEmpty()) return emptyList()
        val out = ArrayList<TranscriptSegment>()
        for (c in chunks) {
            val recOut = recognizer.recognize(modelId, c.samples, numThreads, language = language)
            out += TranscriptAssembler.assemble(recOut.tokens, recOut.text, c.startMs, c.endMs)
        }
        return out
    }

    private fun resolveModelSpec(req: TranscriptionWire.WireRequest): LocalModelSpec? {
        val explicit = req.modelId?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) {
            return ModelCatalog.asrById(explicit)
        }
        return ModelCatalog.resolvePreferredAsr(appContext, preferredAsrModelIdProvider())
    }

    internal sealed interface ChunkLoopOutcome {
        data class Completed(val chunkWordLists: List<Pair<SpeechChunk, List<TimedWord>>>) : ChunkLoopOutcome
        data object Cancelled : ChunkLoopOutcome
        data object PausedForCooldown : ChunkLoopOutcome
        data class Failed(val code: InferenceErrorCode, val message: String) : ChunkLoopOutcome
    }

    companion object {
        private const val TAG = "LayerTranscriptionEng"
        private const val MIN_PROGRESS_INTERVAL_MS = 250L
        private const val THERMAL_PAUSE_POLL_MS = 2_000L

        /**
         * Sequential speech-chunk recognition loop used for single-worker models, reduced-thermal
         * windows, and 1-chunk windows of 2-worker models:
         * - Uses [ThermalGovernor.recommendedWorkerTopology] so a 1-chunk window on a warm 2×2
         *   model keeps `threadsPerWorker = 2` instead of tearing down both sessions for 1×4.
         * - Handles `PAUSED` transitions cleanly before invoking [ParakeetRecognizer.recognize]:
         *   `BACKGROUND` defers with a resumable `BUSY` failure, while `INTERACTIVE` breaks back
         *   to the outer `awaitSafeThermalState` cooldown loop without committing the window or
         *   loading a 1-thread ONNX session.
         */
        internal suspend fun recognizeChunksSequentially(
            speechChunks: List<SpeechChunk>,
            modelSpec: LocalModelSpec,
            priority: TranscriptionPriority,
            language: String,
            thermalGovernor: ThermalGovernor,
            recognizer: ParakeetRecognizer,
            handle: ActiveTranscriptionHandle,
            isPreempted: () -> Boolean,
            lastThermal: TranscriptionThermalState,
            onThermalChanged: suspend (TranscriptionThermalState) -> Unit,
            onCriticalUnload: suspend () -> Unit,
        ): ChunkLoopOutcome {
            var observedThermal = lastThermal
            val chunkWordLists = ArrayList<Pair<SpeechChunk, List<TimedWord>>>(speechChunks.size)

            for (chunk in speechChunks) {
                currentCoroutineContext().ensureActive()
                if (handle.isCancelled) {
                    return ChunkLoopOutcome.Cancelled
                }
                if (isPreempted()) {
                    return ChunkLoopOutcome.Failed(
                        code = InferenceErrorCode.BUSY,
                        message = "Paused for an active on-device request.",
                    )
                }

                val curThermal = thermalGovernor.evaluate()
                if (curThermal != observedThermal) {
                    observedThermal = curThermal
                    if (curThermal == TranscriptionThermalState.REDUCED ||
                        curThermal == TranscriptionThermalState.PAUSED
                    ) {
                        recognizer.shrinkPool(1)
                    }
                    onThermalChanged(curThermal)
                }
                if (curThermal == TranscriptionThermalState.CRITICAL) {
                    onCriticalUnload()
                    return ChunkLoopOutcome.Failed(
                        code = InferenceErrorCode.INTERRUPTED,
                        message = "Stopped to protect your phone · Resume later.",
                    )
                }
                if (curThermal == TranscriptionThermalState.PAUSED) {
                    recognizer.shrinkPool(1)
                    return if (priority == TranscriptionPriority.BACKGROUND) {
                        ChunkLoopOutcome.Failed(
                            code = InferenceErrorCode.BUSY,
                            message = "Deferred while your phone cools.",
                        )
                    } else {
                        ChunkLoopOutcome.PausedForCooldown
                    }
                }

                val activeTopology = thermalGovernor.recommendedWorkerTopology(
                    priority = priority,
                    maxWorkers = modelSpec.parallelWorkersCap,
                )
                if (activeTopology.workers <= 0 || activeTopology.threadsPerWorker <= 0) {
                    val latest = thermalGovernor.evaluate()
                    if (latest != observedThermal) {
                        observedThermal = latest
                        onThermalChanged(latest)
                    }
                    if (latest == TranscriptionThermalState.CRITICAL) {
                        onCriticalUnload()
                        return ChunkLoopOutcome.Failed(
                            code = InferenceErrorCode.INTERRUPTED,
                            message = "Stopped to protect your phone · Resume later.",
                        )
                    }
                    recognizer.shrinkPool(1)
                    return if (priority == TranscriptionPriority.BACKGROUND) {
                        ChunkLoopOutcome.Failed(
                            code = InferenceErrorCode.BUSY,
                            message = "Deferred while your phone cools.",
                        )
                    } else {
                        ChunkLoopOutcome.PausedForCooldown
                    }
                }

                val activeThreads = activeTopology.threadsPerWorker.coerceAtLeast(1)
                val recOut = recognizer.recognize(
                    modelId = modelSpec.id,
                    samples16k = chunk.samples,
                    numThreads = activeThreads,
                    language = language,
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

            return ChunkLoopOutcome.Completed(chunkWordLists)
        }

        /**
         * Fast non-autoregressive CTC models (`parallelWorkersCap >= 2`) use 60 s windows so each
         * window naturally yields 2–4 VAD speech chunks for 2-way parallel recognition; larger
         * transducer models keep 30 s windows so first text still lands fast.
         */
        internal fun windowSizeFor(spec: LocalModelSpec): Long =
            if (spec.parallelWorkersCap >= 2) WindowPlanner.FAST_CTC_WINDOW_MS else WindowPlanner.DEFAULT_WINDOW_MS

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
