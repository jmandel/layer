package dev.mandel.layer.inference

import android.content.Context
import android.os.StatFs
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Resumable, byte-accurate HTTP Range downloader for pinned local models:
 * - Single-file Gemma 4 `.litertlm` artifacts
 * - Multi-file verified manifests (e.g. Parakeet TDT 0.6B v2 int8 + Silero VAD)
 *
 * Downloads execute inside [ModelDownloadWorker] (a foreground `WorkManager` `CoroutineWorker`
 * using `DATA_SYNC` with graceful FGS-refusal fallback) so transfers survive backgrounding and
 * activity teardown while keeping the UI API (`states`, `startOrResume`, `pause`, `cancel`,
 * `deleteInstalled`, `refreshFromDisk`) reactive and single-owner per model.
 */
class ModelDownloader(
    context: Context,
    private val store: InferenceStore,
) {
    private val appContext = context.applicationContext
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleanupJobs = ConcurrentHashMap<String, Job>()

    val states: StateFlow<Map<String, ModelDownloadRecord>> = sharedStates.asStateFlow()

    init {
        refreshFromDisk()
    }

    fun refreshFromDisk() {
        val persisted = store.listDownloadStates()
        val out = LinkedHashMap<String, ModelDownloadRecord>()
        synchronized(publishLock) {
            for (spec in ModelCatalog.ALL_MODELS) {
                val prev = persisted[spec.id]
                val active = isDownloadActive(appContext, spec.id)
                val rec = reconcileDiskState(appContext, spec, prev, active)
                if (!active && prev != rec) {
                    if (rec.status == STATUS_NONE && rec.error == null) {
                        if (prev != null) {
                            store.deleteDownloadState(spec.id)
                        }
                    } else {
                        store.saveDownloadState(rec)
                    }
                }
                out[spec.id] = rec
            }
            sharedStates.value = out
        }
    }

    fun startOrResume(modelId: String) {
        val spec = ModelCatalog.byId(modelId) ?: return
        if (ModelCatalog.isInstalled(appContext, modelId)) {
            refreshFromDisk()
            return
        }
        if (isDownloadActive(appContext, modelId)) return
        if (spec.id == ModelCatalog.ZONOS3_MINI_TTS_ID && !dev.mandel.layer.inference.tts.Zonos3Native.isAvailable()) {
            val gen = nextGeneration(modelId)
            publishIfCurrent(
                store = store,
                gen = gen,
                record = ModelDownloadRecord(
                    modelId = modelId,
                    status = STATUS_ERROR,
                    bytesDownloaded = 0L,
                    totalBytes = spec.expectedBytes,
                    etag = null,
                    error = "ZONOS3-Mini requires an ARMv9 SME2 processor.",
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
            return
        }

        val gen = nextGeneration(modelId)
        val existingBytes = currentStagedBytes(appContext, spec)
        val safetyHeadroom = if (spec.isMultiFile) 256L * 1024L * 1024L else 128L * 1024L * 1024L
        val extractionOverhead = pendingExtractionBytes(appContext, spec)
        val neededBytes = (spec.expectedBytes - existingBytes).coerceAtLeast(0L) + extractionOverhead + safetyHeadroom
        val availBytes = availableStorageBytes(appContext)
        if (availBytes < neededBytes) {
            publishIfCurrent(
                store = store,
                gen = gen,
                record = ModelDownloadRecord(
                    modelId = modelId,
                    status = STATUS_ERROR,
                    bytesDownloaded = existingBytes.coerceAtMost(spec.expectedBytes),
                    totalBytes = spec.expectedBytes,
                    etag = null,
                    error = "Not enough free storage (need ${formatSize(neededBytes)}, have ${formatSize(availBytes)}).",
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
            return
        }

        publishIfCurrent(
            store = store,
            gen = gen,
            record = ModelDownloadRecord(
                modelId = modelId,
                status = STATUS_DOWNLOADING,
                bytesDownloaded = existingBytes.coerceAtMost(spec.expectedBytes),
                totalBytes = spec.expectedBytes,
                etag = store.getDownloadState(modelId)?.etag,
                error = null,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
        ModelDownloadWorker.enqueue(appContext, modelId)
    }

    fun pause(modelId: String) {
        val gen = nextGeneration(modelId)
        val prevWorkerJob = activeWorkerJobs.remove(modelId)
        prevWorkerJob?.cancel()
        ModelDownloadWorker.cancel(appContext, modelId)

        val spec = ModelCatalog.byId(modelId) ?: return
        val prevCleanup = cleanupJobs[modelId]
        val immediateBytes = currentStagedBytes(appContext, spec)
        publishIfCurrent(
            store = store,
            gen = gen,
            record = ModelDownloadRecord(
                modelId = modelId,
                status = if (immediateBytes > 0L) STATUS_PAUSED else STATUS_NONE,
                bytesDownloaded = immediateBytes.coerceAtMost(spec.expectedBytes),
                totalBytes = spec.expectedBytes,
                etag = store.getDownloadState(modelId)?.etag,
                error = null,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
        val cleanupRef = AtomicReference<Job?>(null)
        val cleanup = cleanupScope.launch {
            try {
                prevCleanup?.join()
                prevWorkerJob?.join()
                modelMutex(modelId).withLock {
                    if (currentGeneration(modelId) != gen) return@withLock
                    val finalBytes = currentStagedBytes(appContext, spec)
                    publishIfCurrent(
                        store = store,
                        gen = gen,
                        record = ModelDownloadRecord(
                            modelId = modelId,
                            status = if (finalBytes > 0L) STATUS_PAUSED else STATUS_NONE,
                            bytesDownloaded = finalBytes.coerceAtMost(spec.expectedBytes),
                            totalBytes = spec.expectedBytes,
                            etag = store.getDownloadState(modelId)?.etag,
                            error = null,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                }
            } finally {
                cleanupRef.get()?.let { cleanupJobs.remove(modelId, it) }
            }
        }
        cleanupRef.set(cleanup)
        cleanupJobs[modelId] = cleanup
    }

    fun cancel(modelId: String) {
        val gen = nextGeneration(modelId)
        val prevWorkerJob = activeWorkerJobs.remove(modelId)
        prevWorkerJob?.cancel()
        ModelDownloadWorker.cancel(appContext, modelId)

        val spec = ModelCatalog.byId(modelId) ?: return
        val prevCleanup = cleanupJobs[modelId]
        synchronized(publishLock) {
            if (currentGeneration(modelId) == gen) {
                store.deleteDownloadState(modelId)
                sharedStates.update { cur ->
                    cur + (
                        modelId to ModelDownloadRecord(
                            modelId = modelId,
                            status = STATUS_NONE,
                            bytesDownloaded = 0L,
                            totalBytes = spec.expectedBytes,
                            etag = null,
                            error = null,
                            updatedAtMs = System.currentTimeMillis(),
                        )
                    )
                }
            }
        }
        val cleanupRef = AtomicReference<Job?>(null)
        val cleanup = cleanupScope.launch {
            try {
                prevCleanup?.join()
                prevWorkerJob?.join()
                modelMutex(modelId).withLock {
                    if (currentGeneration(modelId) != gen) return@withLock
                    if (spec.isMultiFile) {
                        runCatching { ModelCatalog.stagingDir(appContext, modelId).deleteRecursively() }
                    } else {
                        runCatching { ModelCatalog.partFile(appContext, modelId).delete() }
                    }
                    synchronized(publishLock) {
                        if (currentGeneration(modelId) == gen) {
                            store.deleteDownloadState(modelId)
                        }
                    }
                }
            } finally {
                cleanupRef.get()?.let { cleanupJobs.remove(modelId, it) }
            }
        }
        cleanupRef.set(cleanup)
        cleanupJobs[modelId] = cleanup
    }

    fun deleteInstalled(modelId: String) {
        val gen = nextGeneration(modelId)
        val prevWorkerJob = activeWorkerJobs.remove(modelId)
        prevWorkerJob?.cancel()
        ModelDownloadWorker.cancel(appContext, modelId)

        val spec = ModelCatalog.byId(modelId) ?: return
        val prevCleanup = cleanupJobs[modelId]
        // Immediately hide READY marker / installed file so concurrent callers observe uninstalled state.
        if (spec.isMultiFile) {
            runCatching { ModelCatalog.readyMarker(appContext, modelId).delete() }
        } else {
            runCatching { ModelCatalog.installedFile(appContext, modelId).delete() }
        }
        synchronized(publishLock) {
            if (currentGeneration(modelId) == gen) {
                store.deleteDownloadState(modelId)
                sharedStates.update { cur ->
                    cur + (
                        modelId to ModelDownloadRecord(
                            modelId = modelId,
                            status = STATUS_NONE,
                            bytesDownloaded = 0L,
                            totalBytes = spec.expectedBytes,
                            etag = null,
                            error = null,
                            updatedAtMs = System.currentTimeMillis(),
                        )
                    )
                }
            }
        }
        val cleanupRef = AtomicReference<Job?>(null)
        val cleanup = cleanupScope.launch {
            try {
                prevCleanup?.join()
                prevWorkerJob?.join()
                modelMutex(modelId).withLock {
                    if (currentGeneration(modelId) != gen) return@withLock
                    if (spec.isMultiFile) {
                        runCatching { ModelCatalog.readyMarker(appContext, modelId).delete() }
                        runCatching { ModelCatalog.stagingDir(appContext, modelId).deleteRecursively() }
                        val modelRoot = File(ModelCatalog.modelsRoot(appContext), modelId)
                        runCatching { modelRoot.deleteRecursively() }
                    } else {
                        runCatching { ModelCatalog.partFile(appContext, modelId).delete() }
                        val installed = ModelCatalog.installedFile(appContext, modelId)
                        runCatching { installed.delete() }
                        runCatching { installed.parentFile?.delete() }
                    }
                    synchronized(publishLock) {
                        if (currentGeneration(modelId) == gen) {
                            store.deleteDownloadState(modelId)
                        }
                    }
                }
            } finally {
                cleanupRef.get()?.let { cleanupJobs.remove(modelId, it) }
            }
        }
        cleanupRef.set(cleanup)
        cleanupJobs[modelId] = cleanup
    }

    companion object {
        private const val TAG = "LayerModelDownload"
        const val STATUS_NONE = "none"
        const val STATUS_DOWNLOADING = "downloading"
        const val STATUS_PAUSED = "paused"
        const val STATUS_VERIFYING = "verifying"
        const val STATUS_READY = "ready"
        const val STATUS_ERROR = "error"

        private val sharedHttp = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        private val publishLock = Any()
        private val sharedStates = MutableStateFlow<Map<String, ModelDownloadRecord>>(emptyMap())
        private val generations = ConcurrentHashMap<String, AtomicLong>()
        private val modelMutexes = ConcurrentHashMap<String, Mutex>()
        private val activeWorkerJobs = ConcurrentHashMap<String, Job>()

        private fun nextGeneration(modelId: String): Long =
            generations.computeIfAbsent(modelId) { AtomicLong(0L) }.incrementAndGet()

        private fun currentGeneration(modelId: String): Long =
            generations.computeIfAbsent(modelId) { AtomicLong(0L) }.get()

        private fun modelMutex(modelId: String): Mutex =
            modelMutexes.computeIfAbsent(modelId) { Mutex() }

        internal fun isDownloadActive(context: Context, modelId: String): Boolean =
            activeWorkerJobs[modelId]?.isActive == true || ModelDownloadWorker.isWorkActive(context, modelId)

        internal fun currentStagedBytes(context: Context, spec: LocalModelSpec): Long =
            if (spec.isMultiFile) {
                stagedBytesFor(context, spec)
            } else {
                val part = ModelCatalog.partFile(context, spec.id)
                if (part.exists()) part.length() else 0L
            }

        /**
         * Pure state-reconciliation helper for single-file models.
         * When [active] is false, any stale `downloading`/`verifying` DB state is downgraded to
         * `paused` (if partial bytes exist) or `none` (if 0 bytes).
         */
        internal fun reconcileSingleFileState(
            spec: LocalModelSpec,
            prev: ModelDownloadRecord?,
            active: Boolean,
            installedExists: Boolean,
            installedBytes: Long,
            installedLastModified: Long,
            partExists: Boolean,
            partBytes: Long,
            partLastModified: Long,
        ): ModelDownloadRecord = when {
            installedExists && installedBytes == spec.expectedBytes -> ModelDownloadRecord(
                modelId = spec.id,
                status = STATUS_READY,
                bytesDownloaded = spec.expectedBytes,
                totalBytes = spec.expectedBytes,
                etag = prev?.etag,
                error = null,
                updatedAtMs = installedLastModified,
            )
            active && prev != null -> prev
            partExists && partBytes > 0L -> ModelDownloadRecord(
                modelId = spec.id,
                status = STATUS_PAUSED,
                bytesDownloaded = partBytes.coerceAtMost(spec.expectedBytes),
                totalBytes = prev?.totalBytes?.takeIf { it > 0L } ?: spec.expectedBytes,
                etag = prev?.etag,
                error = prev?.error,
                updatedAtMs = partLastModified,
            )
            else -> ModelDownloadRecord(
                modelId = spec.id,
                status = STATUS_NONE,
                bytesDownloaded = 0L,
                totalBytes = spec.expectedBytes,
                etag = null,
                error = prev?.error,
                updatedAtMs = prev?.updatedAtMs ?: 0L,
            )
        }

        /**
         * Pure state-reconciliation helper for multi-file models.
         * When [active] is false, any stale `downloading`/`verifying` DB state is downgraded to
         * `paused` (if staged bytes exist) or `none` (if 0 bytes).
         */
        internal fun reconcileMultiFileState(
            spec: LocalModelSpec,
            prev: ModelDownloadRecord?,
            active: Boolean,
            installedReady: Boolean,
            readyMarkerLastModified: Long,
            stagedBytes: Long,
            stagingLastModified: Long,
        ): ModelDownloadRecord {
            if (installedReady) {
                return ModelDownloadRecord(
                    modelId = spec.id,
                    status = STATUS_READY,
                    bytesDownloaded = spec.expectedBytes,
                    totalBytes = spec.expectedBytes,
                    etag = null,
                    error = null,
                    updatedAtMs = readyMarkerLastModified,
                )
            }
            if (active && prev != null) return prev
            return if (stagedBytes > 0L) {
                ModelDownloadRecord(
                    modelId = spec.id,
                    status = STATUS_PAUSED,
                    bytesDownloaded = stagedBytes.coerceAtMost(spec.expectedBytes),
                    totalBytes = spec.expectedBytes,
                    etag = prev?.etag,
                    error = prev?.error,
                    updatedAtMs = stagingLastModified,
                )
            } else {
                ModelDownloadRecord(
                    modelId = spec.id,
                    status = STATUS_NONE,
                    bytesDownloaded = 0L,
                    totalBytes = spec.expectedBytes,
                    etag = null,
                    error = prev?.error,
                    updatedAtMs = prev?.updatedAtMs ?: 0L,
                )
            }
        }

        private fun reconcileDiskState(
            context: Context,
            spec: LocalModelSpec,
            prev: ModelDownloadRecord?,
            active: Boolean,
        ): ModelDownloadRecord = if (spec.isMultiFile) {
            val ready = ModelCatalog.isInstalled(context, spec.id)
            val marker = ModelCatalog.readyMarker(context, spec.id)
            val staged = if (ready) 0L else stagedBytesFor(context, spec)
            reconcileMultiFileState(
                spec = spec,
                prev = prev,
                active = active,
                installedReady = ready,
                readyMarkerLastModified = if (ready) marker.lastModified() else 0L,
                stagedBytes = staged,
                stagingLastModified = ModelCatalog.stagingDir(context, spec.id).lastModified(),
            )
        } else {
            val installed = ModelCatalog.installedFile(context, spec.id)
            val part = ModelCatalog.partFile(context, spec.id)
            reconcileSingleFileState(
                spec = spec,
                prev = prev,
                active = active,
                installedExists = installed.exists(),
                installedBytes = if (installed.exists()) installed.length() else 0L,
                installedLastModified = if (installed.exists()) installed.lastModified() else 0L,
                partExists = part.exists(),
                partBytes = if (part.exists()) part.length() else 0L,
                partLastModified = if (part.exists()) part.lastModified() else 0L,
            )
        }

        /**
         * Runs the full resumable download, SHA-256 verification, and atomic install for [modelId]
         * inside [ModelDownloadWorker]. Serialized per model via [modelMutex] so concurrent pause,
         * cancel, delete, or worker replacement never collide on `.part` or `.staging` files.
         */
        internal suspend fun executeWorkerDownload(
            context: Context,
            modelId: String,
            isWorkerStopped: () -> Boolean = { false },
            onProgressRecord: (ModelDownloadRecord) -> Unit = {},
            http: OkHttpClient = sharedHttp,
        ): Boolean = withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            val spec = ModelCatalog.byId(modelId) ?: return@withContext false
            val store = InferenceStore.shared(appContext)
            val myJob = currentCoroutineContext()[Job]

            modelMutex(modelId).withLock {
                currentCoroutineContext().ensureActive()
                if (isWorkerStopped()) return@withLock true

                val gen = currentGeneration(modelId)
                if (myJob != null) {
                    activeWorkerJobs[modelId] = myJob
                }

                try {
                    if (ModelCatalog.isInstalled(appContext, modelId)) {
                        val readyRec = reconcileDiskState(appContext, spec, store.getDownloadState(modelId), active = false)
                        publishIfCurrent(store, gen, readyRec)
                        return@withLock true
                    }

                    val existingBytes = currentStagedBytes(appContext, spec)
                    val safetyHeadroom = if (spec.isMultiFile) 256L * 1024L * 1024L else 128L * 1024L * 1024L
                    val extractionOverhead = pendingExtractionBytes(appContext, spec)
                    val neededBytes = (spec.expectedBytes - existingBytes).coerceAtLeast(0L) + extractionOverhead + safetyHeadroom
                    val availBytes = availableStorageBytes(appContext)
                    if (availBytes < neededBytes) {
                        publishIfCurrent(
                            store = store,
                            gen = gen,
                            record = ModelDownloadRecord(
                                modelId = modelId,
                                status = STATUS_ERROR,
                                bytesDownloaded = existingBytes.coerceAtMost(spec.expectedBytes),
                                totalBytes = spec.expectedBytes,
                                etag = null,
                                error = "Not enough free storage (need ${formatSize(neededBytes)}, have ${formatSize(availBytes)}).",
                                updatedAtMs = System.currentTimeMillis(),
                            ),
                        )
                        return@withLock false
                    }

                    val startRec = ModelDownloadRecord(
                        modelId = modelId,
                        status = STATUS_DOWNLOADING,
                        bytesDownloaded = existingBytes.coerceAtMost(spec.expectedBytes),
                        totalBytes = spec.expectedBytes,
                        etag = store.getDownloadState(modelId)?.etag,
                        error = null,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    publishIfCurrent(store, gen, startRec)
                    onProgressRecord(startRec)

                    if (spec.isMultiFile) {
                        downloadAndInstallMultiFile(appContext, store, http, spec, gen, onProgressRecord)
                    } else {
                        val part = ModelCatalog.partFile(appContext, modelId)
                        downloadSingleResumable(appContext, store, http, spec, part, gen, onProgressRecord)
                        verifyAndPublishSingle(appContext, store, spec, part, gen, onProgressRecord)
                    }
                    true
                } catch (ce: CancellationException) {
                    // If WorkManager / system stopped the worker (not user pause/cancel/delete),
                    // immediately reconcile SQLite so it is never left wedged in STATUS_DOWNLOADING.
                    withContext(NonCancellable) {
                        if (currentGeneration(modelId) == gen) {
                            val cur = store.getDownloadState(modelId)
                            if (cur != null && (cur.status == STATUS_DOWNLOADING || cur.status == STATUS_VERIFYING)) {
                                val reconciled = reconcileDiskState(appContext, spec, cur, active = false)
                                publishIfCurrent(store, gen, reconciled)
                            }
                        }
                    }
                    throw ce
                } catch (t: Throwable) {
                    if (!currentCoroutineContext().isActive || isWorkerStopped() || currentGeneration(modelId) != gen) {
                        throw CancellationException("Download cancelled", t)
                    }
                    Log.w(TAG, "Download failed for $modelId", t)
                    val savedBytes = currentStagedBytes(appContext, spec)
                    publishIfCurrent(
                        store = store,
                        gen = gen,
                        record = ModelDownloadRecord(
                            modelId = modelId,
                            status = STATUS_ERROR,
                            bytesDownloaded = savedBytes.coerceAtMost(spec.expectedBytes),
                            totalBytes = spec.expectedBytes,
                            etag = store.getDownloadState(modelId)?.etag,
                            error = friendlyDownloadError(t),
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    false
                } finally {
                    if (myJob != null) {
                        activeWorkerJobs.remove(modelId, myJob)
                    }
                }
            }
        }

        // ---- Multi-file manifest download, SHA-256 verification, and atomic READY publication ----

        private suspend fun downloadAndInstallMultiFile(
            appContext: Context,
            store: InferenceStore,
            http: OkHttpClient,
            spec: LocalModelSpec,
            gen: Long,
            onProgressRecord: (ModelDownloadRecord) -> Unit,
        ) {
            val staging = ModelCatalog.stagingDir(appContext, spec.id).apply { mkdirs() }
            runCatching { File(staging, "READY").delete() }
            runCatching { File(staging, "manifest.json").delete() }
            val etags = loadStagedEtags(store.getDownloadState(spec.id)?.etag)
            var completedPriorBytes = 0L

            for (asset in spec.assets) {
                val doneFile = File(staging, asset.fileName)
                val alreadyReady = isArchiveExtractedInStaging(staging, asset) || isPostQuantizedInStaging(staging, asset)
                if (alreadyReady || (doneFile.exists() && doneFile.length() == asset.sizeBytes)) {
                    completedPriorBytes += asset.sizeBytes
                }
            }

            for (asset in spec.assets) {
                currentCoroutineContext().ensureActive()
                val doneFile = File(staging, asset.fileName)
                if (isArchiveExtractedInStaging(staging, asset) ||
                    isPostQuantizedInStaging(staging, asset) ||
                    (doneFile.exists() && doneFile.length() == asset.sizeBytes)
                ) {
                    continue
                }
                if (doneFile.exists()) doneFile.delete()

                val partFile = File(staging, "${asset.fileName}.part")
                val newEtag = downloadFileResumable(
                    http = http,
                    url = asset.url,
                    expectedBytes = asset.sizeBytes,
                    part = partFile,
                    savedEtag = etags[asset.fileName],
                    onProgress = { fileDownloaded, fileEtag ->
                        if (!fileEtag.isNullOrBlank()) etags[asset.fileName] = fileEtag
                        val aggregate = (completedPriorBytes + fileDownloaded).coerceAtMost(spec.expectedBytes)
                        val rec = ModelDownloadRecord(
                            modelId = spec.id,
                            status = STATUS_DOWNLOADING,
                            bytesDownloaded = aggregate,
                            totalBytes = spec.expectedBytes,
                            etag = encodeStagedEtags(etags),
                            error = null,
                            updatedAtMs = System.currentTimeMillis(),
                        )
                        publishIfCurrent(store, gen, rec)
                        onProgressRecord(rec)
                    },
                )
                if (!newEtag.isNullOrBlank()) etags[asset.fileName] = newEtag

                if (partFile.length() != asset.sizeBytes) {
                    throw IllegalStateException("Incomplete download for ${asset.fileName}.")
                }
                if (!partFile.renameTo(doneFile)) {
                    throw IllegalStateException("Couldn't stage ${asset.fileName}.")
                }
                completedPriorBytes += asset.sizeBytes
                val rec = ModelDownloadRecord(
                    modelId = spec.id,
                    status = STATUS_DOWNLOADING,
                    bytesDownloaded = completedPriorBytes.coerceAtMost(spec.expectedBytes),
                    totalBytes = spec.expectedBytes,
                    etag = encodeStagedEtags(etags),
                    error = null,
                    updatedAtMs = System.currentTimeMillis(),
                )
                publishIfCurrent(store, gen, rec)
                onProgressRecord(rec)
            }

            val verifyTotalBytes = spec.assets.sumOf { asset ->
                if (asset.isTarBz2Archive) {
                    val archiveFile = File(staging, asset.fileName)
                    val membersBytes = asset.archiveMembers.sumOf { it.sizeBytes }
                    if (archiveFile.exists()) asset.sizeBytes + membersBytes else membersBytes
                } else {
                    asset.sizeBytes
                }
            }.coerceAtLeast(1L)

            val verifyStart = ModelDownloadRecord(
                modelId = spec.id,
                status = STATUS_VERIFYING,
                bytesDownloaded = 0L,
                totalBytes = verifyTotalBytes,
                etag = null,
                error = null,
                updatedAtMs = System.currentTimeMillis(),
            )
            publishIfCurrent(store, gen, verifyStart)
            onProgressRecord(verifyStart)

            var verifiedAggregate = 0L
            var lastEmitMs = 0L
            fun emitVerifyDelta(delta: Long) {
                verifiedAggregate += delta
                val now = System.currentTimeMillis()
                if (now - lastEmitMs >= 250L || verifiedAggregate >= verifyTotalBytes) {
                    lastEmitMs = now
                    val rec = ModelDownloadRecord(
                        modelId = spec.id,
                        status = STATUS_VERIFYING,
                        bytesDownloaded = verifiedAggregate.coerceAtMost(verifyTotalBytes),
                        totalBytes = verifyTotalBytes,
                        etag = null,
                        error = null,
                        updatedAtMs = now,
                    )
                    publishIfCurrent(store, gen, rec)
                    onProgressRecord(rec)
                }
            }

            for (asset in spec.assets) {
                currentCoroutineContext().ensureActive()
                if (asset.isTarBz2Archive) {
                    val archiveFile = File(staging, asset.fileName)
                    if (archiveFile.exists()) {
                        if (archiveFile.length() != asset.sizeBytes) {
                            archiveFile.delete()
                            throw IllegalStateException("Missing or truncated archive ${asset.fileName}.")
                        }
                        val archiveSha = computeSha256(archiveFile, ::emitVerifyDelta)
                        if (!archiveSha.equals(asset.sha256, ignoreCase = true)) {
                            archiveFile.delete()
                            throw IllegalStateException("Checksum mismatch on ${asset.fileName} — please retry.")
                        }
                        extractPinnedTarBz2(
                            archiveFile = archiveFile,
                            targetDir = staging,
                            members = asset.archiveMembers,
                            onBytesExtracted = ::emitVerifyDelta,
                        )
                        // Remove archive temp file immediately after verified extraction.
                        runCatching { archiveFile.delete() }
                    } else {
                        // Archive was already extracted & deleted on a prior interrupted verify attempt:
                        // verify every pinned extracted member file before committing.
                        for (member in asset.archiveMembers) {
                            currentCoroutineContext().ensureActive()
                            val extracted = File(staging, member.fileName)
                            if (!extracted.exists() || extracted.length() != member.sizeBytes) {
                                extracted.delete()
                                throw IllegalStateException("Missing or truncated extracted file ${member.fileName}.")
                            }
                            val actualSha = computeSha256(extracted, ::emitVerifyDelta)
                            if (!actualSha.equals(member.sha256, ignoreCase = true)) {
                                extracted.delete()
                                throw IllegalStateException("Checksum mismatch on ${member.fileName} — please retry.")
                            }
                        }
                    }
                } else if (asset.postQuantizeQ8 != null) {
                    val targetSpec = asset.postQuantizeQ8
                    val targetFile = File(staging, targetSpec.fileName)
                    val stagedFile = File(staging, asset.fileName)
                    if (stagedFile.exists()) {
                        if (stagedFile.length() != asset.sizeBytes) {
                            stagedFile.delete()
                            throw IllegalStateException("Missing or truncated file ${asset.fileName}.")
                        }
                        val actualSha = computeSha256(stagedFile, ::emitVerifyDelta)
                        if (!actualSha.equals(asset.sha256, ignoreCase = true)) {
                            stagedFile.delete()
                            throw IllegalStateException("Checksum mismatch on ${asset.fileName} — please retry.")
                        }
                        val tmpOut = File(staging, "${targetSpec.fileName}.tmp")
                        runCatching { tmpOut.delete() }
                        check(dev.mandel.layer.inference.tts.Zonos3Native.isAvailable()) {
                            "ZONOS3-Mini requires an ARMv9 SME2 processor."
                        }
                        val ok = dev.mandel.layer.inference.tts.Zonos3Native.quantizeZacQ8(
                            stagedFile.absolutePath,
                            tmpOut.absolutePath,
                        )
                        if (!ok || !tmpOut.exists() || tmpOut.length() != targetSpec.sizeBytes) {
                            runCatching { tmpOut.delete() }
                            throw IllegalStateException("Failed to optimize ${asset.fileName} for this device.")
                        }
                        if (targetFile.exists()) targetFile.delete()
                        if (!tmpOut.renameTo(targetFile)) {
                            runCatching { tmpOut.delete() }
                            throw IllegalStateException("Couldn't finalize ${targetSpec.fileName}.")
                        }
                        runCatching { stagedFile.delete() }
                    } else {
                        if (!targetFile.exists() || targetFile.length() != targetSpec.sizeBytes) {
                            runCatching { targetFile.delete() }
                            throw IllegalStateException("Missing or truncated optimized file ${targetSpec.fileName}.")
                        }
                        emitVerifyDelta(asset.sizeBytes)
                    }
                } else {
                    val stagedFile = File(staging, asset.fileName)
                    if (!stagedFile.exists() || stagedFile.length() != asset.sizeBytes) {
                        throw IllegalStateException("Missing or truncated file ${asset.fileName}.")
                    }
                    val actualSha = computeSha256(stagedFile, ::emitVerifyDelta)
                    if (!actualSha.equals(asset.sha256, ignoreCase = true)) {
                        stagedFile.delete()
                        throw IllegalStateException("Checksum mismatch on ${asset.fileName} — please retry.")
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            val manifestJson = JSONObject()
                .put("modelId", spec.id)
                .put("revision", spec.revision)
                .put("totalBytes", spec.installedAssets.sumOf { it.sizeBytes })
                .put(
                    "assets",
                    JSONArray().apply {
                        for (a in spec.installedAssets) {
                            put(
                                JSONObject()
                                    .put("fileName", a.fileName)
                                    .put("sizeBytes", a.sizeBytes)
                                    .put("sha256", a.sha256),
                            )
                        }
                    },
                )
                .toString(2)
            val stagedManifest = File(staging, "manifest.json")
            val stagedReady = File(staging, "READY")
            stagedManifest.writeText(manifestJson, Charsets.UTF_8)
            stagedReady.writeText("${spec.revision}\n", Charsets.UTF_8)

            val targetDir = ModelCatalog.installedDir(appContext, spec.id)
            val targetParent = targetDir.parentFile?.apply { mkdirs() }
                ?: throw IllegalStateException("Invalid install directory for ${spec.id}.")
            val backupDir = File(targetParent, "${targetDir.name}.old")
            if (backupDir.exists()) {
                backupDir.deleteRecursively()
            }
            val movedOldAside = targetDir.exists() && targetDir.renameTo(backupDir)
            if (targetDir.exists() && !movedOldAside) {
                targetDir.deleteRecursively()
            }

            if (!staging.renameTo(targetDir)) {
                if (movedOldAside && !targetDir.exists()) {
                    backupDir.renameTo(targetDir)
                }
                runCatching { stagedReady.delete() }
                runCatching { stagedManifest.delete() }
                throw IllegalStateException("Couldn't finalize ${spec.label}.")
            }

            if (backupDir.exists()) {
                runCatching { backupDir.deleteRecursively() }
            }

            val readyRec = ModelDownloadRecord(
                modelId = spec.id,
                status = STATUS_READY,
                bytesDownloaded = spec.expectedBytes,
                totalBytes = spec.expectedBytes,
                etag = null,
                error = null,
                updatedAtMs = System.currentTimeMillis(),
            )
            publishIfCurrent(store, gen, readyRec)
            onProgressRecord(readyRec)
        }

        private fun isArchiveExtractedInStaging(staging: File, asset: ModelAsset): Boolean {
            if (!asset.isTarBz2Archive) return false
            return asset.archiveMembers.all { m ->
                val f = File(staging, m.fileName)
                f.exists() && f.length() == m.sizeBytes
            }
        }

        private fun isPostQuantizedInStaging(staging: File, asset: ModelAsset): Boolean {
            val target = asset.postQuantizeQ8 ?: return false
            val f = File(staging, target.fileName)
            return f.exists() && f.length() == target.sizeBytes
        }

        private fun pendingExtractionBytes(appContext: Context, spec: LocalModelSpec): Long {
            if (!spec.isMultiFile) return 0L
            val staging = ModelCatalog.stagingDir(appContext, spec.id)
            var overhead = 0L
            for (asset in spec.assets) {
                if (asset.isTarBz2Archive && !isArchiveExtractedInStaging(staging, asset)) {
                    overhead += asset.archiveMembers.sumOf { it.sizeBytes }
                } else if (asset.postQuantizeQ8 != null && !isPostQuantizedInStaging(staging, asset)) {
                    overhead += asset.postQuantizeQ8.sizeBytes
                }
            }
            return overhead
        }

        private fun stagedBytesFor(appContext: Context, spec: LocalModelSpec): Long {
            val staging = ModelCatalog.stagingDir(appContext, spec.id)
            if (!staging.exists()) return 0L
            var total = 0L
            for (asset in spec.assets) {
                if (isArchiveExtractedInStaging(staging, asset) || isPostQuantizedInStaging(staging, asset)) {
                    total += asset.sizeBytes
                    continue
                }
                val done = File(staging, asset.fileName)
                val part = File(staging, "${asset.fileName}.part")
                total += when {
                    done.exists() -> done.length()
                    part.exists() -> part.length()
                    else -> 0L
                }
            }
            return total
        }

        /**
         * Safely extracts ONLY the pinned [members] from a verified `.tar.bz2` [archiveFile] into
         * [targetDir], rejecting any path traversal (`..`, absolute paths, backslashes, NUL bytes),
         * non-regular member targets (symlinks/hardlinks), oversized entries, or SHA-256 mismatches.
         */
        internal suspend fun extractPinnedTarBz2(
            archiveFile: File,
            targetDir: File,
            members: List<ArchiveMember>,
            onBytesExtracted: (Long) -> Unit = {},
        ) {
            require(members.isNotEmpty()) { "Pinned archive member list must not be empty." }
            targetDir.mkdirs()
            val canonicalTargetDir = targetDir.canonicalFile

            val membersByPath = LinkedHashMap<String, ArchiveMember>(members.size)
            for (m in members) {
                validateSafePlainFileName(m.fileName)
                val normPath = normalizeAndValidateArchivePath(m.archivePath)
                membersByPath[normPath] = m
            }

            val extracted = HashSet<String>(members.size)
            val buf = ByteArray(128 * 1024)

            FileInputStream(archiveFile).use { fis ->
                BufferedInputStream(fis, 128 * 1024).use { bis ->
                    BZip2CompressorInputStream(bis, true).use { bzis ->
                        TarArchiveInputStream(bzis).use { tis ->
                            while (currentCoroutineContext().isActive) {
                                currentCoroutineContext().ensureActive()
                                val entry = tis.nextEntry ?: break
                                val normName = normalizeAndValidateArchivePath(entry.name)

                                val member = membersByPath[normName] ?: continue

                                if (entry.isDirectory || entry.isSymbolicLink || entry.isLink || !entry.isFile) {
                                    throw SecurityException("Pinned archive member '${entry.name}' is not a regular file.")
                                }
                                if (!extracted.add(member.fileName)) {
                                    throw SecurityException("Duplicate pinned archive member '${member.archivePath}'.")
                                }

                                val destFile = File(canonicalTargetDir, member.fileName)
                                val canonicalDest = destFile.canonicalFile
                                if (canonicalDest.parentFile != canonicalTargetDir) {
                                    throw SecurityException("Archive destination escapes target directory: ${member.fileName}")
                                }
                                val tmpFile = File(canonicalTargetDir, "${member.fileName}.extracting")
                                if (tmpFile.exists()) tmpFile.delete()

                                val digest = MessageDigest.getInstance("SHA-256")
                                var written = 0L
                                try {
                                    FileOutputStream(tmpFile).use { out ->
                                        while (currentCoroutineContext().isActive) {
                                            currentCoroutineContext().ensureActive()
                                            val n = tis.read(buf)
                                            if (n < 0) break
                                            written += n
                                            if (written > member.sizeBytes) {
                                                throw IllegalStateException(
                                                    "Extracted file ${member.fileName} exceeded expected size (${member.sizeBytes} bytes).",
                                                )
                                            }
                                            out.write(buf, 0, n)
                                            digest.update(buf, 0, n)
                                            onBytesExtracted(n.toLong())
                                        }
                                        out.flush()
                                    }
                                    currentCoroutineContext().ensureActive()
                                    if (written != member.sizeBytes) {
                                        throw IllegalStateException(
                                            "Extracted file ${member.fileName} size mismatch (expected ${member.sizeBytes}, got $written).",
                                        )
                                    }
                                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                                    if (!actualSha.equals(member.sha256, ignoreCase = true)) {
                                        throw IllegalStateException("Checksum mismatch on extracted ${member.fileName} — please retry.")
                                    }
                                    if (destFile.exists()) destFile.delete()
                                    if (!tmpFile.renameTo(destFile)) {
                                        throw IllegalStateException("Couldn't finalize extracted ${member.fileName}.")
                                    }
                                } catch (t: Throwable) {
                                    runCatching { tmpFile.delete() }
                                    runCatching { destFile.delete() }
                                    throw t
                                }
                            }
                        }
                    }
                }
            }

            val missing = members.filter { it.fileName !in extracted }
            if (missing.isNotEmpty()) {
                throw IllegalStateException("Archive missing required file(s): ${missing.joinToString { it.fileName }}.")
            }
        }

        private fun validateSafePlainFileName(name: String) {
            if (name.isBlank() ||
                name == "." ||
                name == ".." ||
                name.contains('/') ||
                name.contains('\\') ||
                name.contains('\u0000')
            ) {
                throw SecurityException("Unsafe target filename: $name")
            }
        }

        private fun normalizeAndValidateArchivePath(rawPath: String): String {
            if (rawPath.contains('\u0000') || rawPath.contains('\\') || rawPath.startsWith("/")) {
                throw SecurityException("Unsafe archive entry path: $rawPath")
            }
            var norm = rawPath
            while (norm.startsWith("./")) {
                norm = norm.removePrefix("./")
            }
            norm = norm.trimEnd('/')
            if (norm.isEmpty()) return ""
            val segments = norm.split('/')
            for (seg in segments) {
                if (seg == "..") {
                    throw SecurityException("Unsafe path traversal entry in archive: $rawPath")
                }
            }
            return segments.filter { it.isNotEmpty() && it != "." }.joinToString("/")
        }

        private fun loadStagedEtags(raw: String?): MutableMap<String, String> {
            val out = LinkedHashMap<String, String>()
            if (raw.isNullOrBlank()) return out
            runCatching {
                val o = JSONObject(raw)
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = o.optString(k)
                    if (v.isNotBlank()) out[k] = v
                }
            }
            return out
        }

        private fun encodeStagedEtags(map: Map<String, String>): String? {
            if (map.isEmpty()) return null
            val o = JSONObject()
            for ((k, v) in map) o.put(k, v)
            return o.toString()
        }

        // ---- Single-file Gemma download & verification ----

        private suspend fun downloadSingleResumable(
            appContext: Context,
            store: InferenceStore,
            http: OkHttpClient,
            spec: LocalModelSpec,
            part: File,
            gen: Long,
            onProgressRecord: (ModelDownloadRecord) -> Unit,
        ) {
            val savedEtag = store.getDownloadState(spec.id)?.etag?.takeIf { it.isNotBlank() }
            downloadFileResumable(
                http = http,
                url = spec.downloadUrl,
                expectedBytes = spec.expectedBytes,
                part = part,
                savedEtag = savedEtag,
                onProgress = { downloaded, etag ->
                    val rec = ModelDownloadRecord(
                        modelId = spec.id,
                        status = STATUS_DOWNLOADING,
                        bytesDownloaded = downloaded,
                        totalBytes = spec.expectedBytes,
                        etag = etag,
                        error = null,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    publishIfCurrent(store, gen, rec)
                    onProgressRecord(rec)
                },
            )
        }

        private suspend fun verifyAndPublishSingle(
            appContext: Context,
            store: InferenceStore,
            spec: LocalModelSpec,
            part: File,
            gen: Long,
            onProgressRecord: (ModelDownloadRecord) -> Unit,
        ) {
            currentCoroutineContext().ensureActive()
            val total = part.length()
            if (total != spec.expectedBytes) {
                throw IllegalStateException("Incomplete download (${formatSize(total)} of ${formatSize(spec.expectedBytes)})")
            }
            val verifyStart = ModelDownloadRecord(
                modelId = spec.id,
                status = STATUS_VERIFYING,
                bytesDownloaded = 0L,
                totalBytes = total,
                etag = null,
                error = null,
                updatedAtMs = System.currentTimeMillis(),
            )
            publishIfCurrent(store, gen, verifyStart)
            onProgressRecord(verifyStart)

            var verified = 0L
            var lastEmitMs = 0L
            val actualSha = computeSha256(part) { delta ->
                verified += delta
                val now = System.currentTimeMillis()
                if (now - lastEmitMs >= 250L || verified >= total) {
                    lastEmitMs = now
                    val rec = ModelDownloadRecord(
                        modelId = spec.id,
                        status = STATUS_VERIFYING,
                        bytesDownloaded = verified,
                        totalBytes = total,
                        etag = null,
                        error = null,
                        updatedAtMs = now,
                    )
                    publishIfCurrent(store, gen, rec)
                    onProgressRecord(rec)
                }
            }
            if (!actualSha.equals(spec.sha256, ignoreCase = true)) {
                part.delete()
                throw IllegalStateException("File checksum mismatch — please download again.")
            }
            val dest = ModelCatalog.installedFile(appContext, spec.id)
            dest.parentFile?.mkdirs()
            if (!part.renameTo(dest)) {
                throw IllegalStateException("Couldn't finalize downloaded model file.")
            }
            val readyRec = ModelDownloadRecord(
                modelId = spec.id,
                status = STATUS_READY,
                bytesDownloaded = spec.expectedBytes,
                totalBytes = spec.expectedBytes,
                etag = null,
                error = null,
                updatedAtMs = System.currentTimeMillis(),
            )
            publishIfCurrent(store, gen, readyRec)
            onProgressRecord(readyRec)
        }

        // ---- Shared HTTP Range download & SHA-256 primitives ----

        internal suspend fun downloadFileResumable(
            http: OkHttpClient,
            url: String,
            expectedBytes: Long,
            part: File,
            savedEtag: String?,
            onProgress: (downloadedBytes: Long, etag: String?) -> Unit,
        ): String? {
            var offset = if (part.exists()) part.length() else 0L
            if (offset > expectedBytes) {
                part.delete()
                offset = 0L
            }
            if (offset == expectedBytes) return savedEtag

            val reqBuilder = Request.Builder().url(url).get()
            if (offset > 0L) {
                reqBuilder.header("Range", "bytes=$offset-")
                if (!savedEtag.isNullOrBlank()) {
                    reqBuilder.header("If-Range", savedEtag)
                }
            }
            val call = http.newCall(reqBuilder.build())
            var resolvedEtag = savedEtag
            try {
                currentCoroutineContext().ensureActive()
                call.awaitResponse().use { res ->
                    withImmediateCancelHook(onCancel = {
                        call.cancel()
                        runCatching { res.close() }
                    }) {
                        currentCoroutineContext().ensureActive()
                        if (res.code == 416) {
                            part.delete()
                            throw IllegalStateException("Download offset reset — tap Retry to resume.")
                        }
                        if (!res.isSuccessful && res.code != 206) {
                            throw IllegalStateException("Download server returned HTTP ${res.code}")
                        }
                        val isPartial = res.code == 206
                        val append = isPartial && offset > 0L
                        if (!append) offset = 0L

                        val etag = res.header("ETag") ?: savedEtag
                        resolvedEtag = etag
                        val contentLen = res.body?.contentLength() ?: -1L
                        val total = when {
                            isPartial && contentLen > 0L -> offset + contentLen
                            !isPartial && contentLen > 0L -> contentLen
                            else -> expectedBytes
                        }

                        val bodyStream = res.body?.byteStream() ?: throw IllegalStateException("Empty download response")
                        part.parentFile?.mkdirs()
                        val buf = ByteArray(128 * 1024)
                        var downloaded = offset
                        var lastEmitMs = 0L

                        FileOutputStream(part, append).use { out ->
                            while (currentCoroutineContext().isActive) {
                                currentCoroutineContext().ensureActive()
                                val n = bodyStream.read(buf)
                                if (n < 0) break
                                currentCoroutineContext().ensureActive()
                                if (downloaded + n > expectedBytes) {
                                    throw IOException("Download exceeded expected size ($expectedBytes bytes).")
                                }
                                out.write(buf, 0, n)
                                downloaded += n
                                val now = System.currentTimeMillis()
                                if (now - lastEmitMs >= 350L || downloaded >= total) {
                                    currentCoroutineContext().ensureActive()
                                    lastEmitMs = now
                                    onProgress(downloaded, etag)
                                }
                            }
                            out.flush()
                        }
                        currentCoroutineContext().ensureActive()
                    }
                }
            } catch (ce: CancellationException) {
                call.cancel()
                throw ce
            } catch (io: IOException) {
                if (call.isCanceled() || !currentCoroutineContext().isActive) {
                    throw CancellationException("Download cancelled", io)
                }
                throw io
            }
            return resolvedEtag
        }

        private suspend fun computeSha256(file: File, onBytesRead: (Long) -> Unit): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(256 * 1024)
            FileInputStream(file).use { input ->
                while (currentCoroutineContext().isActive) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                    onBytesRead(n.toLong())
                }
            }
            currentCoroutineContext().ensureActive()
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        private fun publishIfCurrent(store: InferenceStore, gen: Long, record: ModelDownloadRecord) {
            synchronized(publishLock) {
                if (currentGeneration(record.modelId) != gen) return
                store.saveDownloadState(record)
                sharedStates.update { it + (record.modelId to record) }
            }
        }

        private fun availableStorageBytes(appContext: Context): Long = runCatching {
            val sf = StatFs(ModelCatalog.modelsRoot(appContext).absolutePath)
            sf.availableBytes
        }.getOrDefault(Long.MAX_VALUE)

        private fun friendlyDownloadError(t: Throwable): String {
            val msg = t.message.orEmpty()
            return when {
                t is java.net.UnknownHostException -> "No internet connection."
                t is java.net.SocketTimeoutException -> "Download timed out — tap Resume to continue."
                msg.isNotBlank() -> msg
                else -> "Download interrupted — tap Resume to continue."
            }
        }

        private fun formatSize(bytes: Long): String = if (bytes >= 1024L * 1024L * 1024L) {
            String.format(java.util.Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        } else {
            String.format(java.util.Locale.US, "%.0f MB", bytes / (1024.0 * 1024.0))
        }
    }
}
