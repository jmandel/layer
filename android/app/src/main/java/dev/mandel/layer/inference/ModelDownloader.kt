package dev.mandel.layer.inference

import android.content.Context
import android.os.StatFs
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Resumable, byte-accurate HTTP Range downloader for pinned Gemma 4 `.litertlm` artifacts.
 *
 * Honors UX Manifesto §4 & §8:
 * - Space preflight before writing.
 * - Real byte-level progress (`bytesDownloaded / totalBytes`), never a fake indeterminate loop.
 * - True HTTP `Range` resume with `If-Range` ETag validation and SHA-256 verification before atomic rename.
 * - Immediate Pause (preserves `.part`), Cancel (deletes `.part`), and Delete (reclaims full storage).
 */
class ModelDownloader(
    context: Context,
    private val store: InferenceStore,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val jobs = ConcurrentHashMap<String, Job>()
    private val _states = MutableStateFlow<Map<String, ModelDownloadRecord>>(emptyMap())
    val states: StateFlow<Map<String, ModelDownloadRecord>> = _states.asStateFlow()

    init {
        refreshFromDisk()
    }

    fun refreshFromDisk() {
        val persisted = store.listDownloadStates()
        val out = LinkedHashMap<String, ModelDownloadRecord>()
        for (spec in ModelCatalog.LOCAL_MODELS) {
            val installed = ModelCatalog.installedFile(appContext, spec.id)
            val part = ModelCatalog.partFile(appContext, spec.id)
            val prev = persisted[spec.id]
            val active = jobs[spec.id]?.isActive == true
            val rec = when {
                installed.exists() && installed.length() == spec.expectedBytes -> ModelDownloadRecord(
                    modelId = spec.id,
                    status = STATUS_READY,
                    bytesDownloaded = spec.expectedBytes,
                    totalBytes = spec.expectedBytes,
                    etag = prev?.etag,
                    error = null,
                    updatedAtMs = installed.lastModified(),
                )
                active && prev != null -> prev
                part.exists() && part.length() > 0L -> ModelDownloadRecord(
                    modelId = spec.id,
                    status = STATUS_PAUSED,
                    bytesDownloaded = part.length(),
                    totalBytes = prev?.totalBytes?.takeIf { it > 0L } ?: spec.expectedBytes,
                    etag = prev?.etag,
                    error = prev?.error,
                    updatedAtMs = part.lastModified(),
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
            out[spec.id] = rec
        }
        _states.value = out
    }

    fun startOrResume(modelId: String) {
        val spec = ModelCatalog.byId(modelId) ?: return
        if (ModelCatalog.isInstalled(appContext, modelId)) {
            refreshFromDisk()
            return
        }
        if (jobs[modelId]?.isActive == true) return

        val jobRef = AtomicReference<Job?>(null)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val part = ModelCatalog.partFile(appContext, modelId)
            val existingBytes = if (part.exists()) part.length() else 0L
            val neededBytes = (spec.expectedBytes - existingBytes).coerceAtLeast(0L) + 128L * 1024L * 1024L

            val availBytes = availableStorageBytes()
            if (availBytes < neededBytes) {
                publish(
                    ModelDownloadRecord(
                        modelId = modelId,
                        status = STATUS_ERROR,
                        bytesDownloaded = existingBytes,
                        totalBytes = spec.expectedBytes,
                        etag = null,
                        error = "Not enough free storage (need ${formatGb(neededBytes)}, have ${formatGb(availBytes)}).",
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                return@launch
            }

            publish(
                ModelDownloadRecord(
                    modelId = modelId,
                    status = STATUS_DOWNLOADING,
                    bytesDownloaded = existingBytes,
                    totalBytes = spec.expectedBytes,
                    etag = store.getDownloadState(modelId)?.etag,
                    error = null,
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )

            try {
                downloadResumable(spec, part)
                verifyAndPublish(spec, part)
            } catch (ce: CancellationException) {
                // Pause vs Cancel is handled by the caller's state update.
                throw ce
            } catch (t: Throwable) {
                if (!currentCoroutineContext().isActive) {
                    throw CancellationException("Download cancelled", t)
                }
                Log.w(TAG, "Download failed for $modelId", t)
                val savedBytes = if (part.exists()) part.length() else 0L
                publish(
                    ModelDownloadRecord(
                        modelId = modelId,
                        status = STATUS_ERROR,
                        bytesDownloaded = savedBytes,
                        totalBytes = spec.expectedBytes,
                        etag = store.getDownloadState(modelId)?.etag,
                        error = friendlyDownloadError(t),
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
            } finally {
                jobRef.get()?.let { jobs.remove(modelId, it) }
            }
        }
        jobRef.set(job)
        val existing = jobs.putIfAbsent(modelId, job)
        if (existing != null && existing.isActive) {
            job.cancel()
            return
        }
        if (existing != null && !existing.isActive) {
            jobs.replace(modelId, existing, job)
        }
        job.start()
    }

    fun pause(modelId: String) {
        jobs.remove(modelId)?.cancel()
        val spec = ModelCatalog.byId(modelId) ?: return
        val part = ModelCatalog.partFile(appContext, modelId)
        val bytes = if (part.exists()) part.length() else 0L
        publish(
            ModelDownloadRecord(
                modelId = modelId,
                status = if (bytes > 0L) STATUS_PAUSED else STATUS_NONE,
                bytesDownloaded = bytes,
                totalBytes = spec.expectedBytes,
                etag = store.getDownloadState(modelId)?.etag,
                error = null,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    fun cancel(modelId: String) {
        jobs.remove(modelId)?.cancel()
        val spec = ModelCatalog.byId(modelId) ?: return
        runCatching { ModelCatalog.partFile(appContext, modelId).delete() }
        store.deleteDownloadState(modelId)
        _states.update { cur ->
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

    fun deleteInstalled(modelId: String) {
        jobs.remove(modelId)?.cancel()
        val spec = ModelCatalog.byId(modelId) ?: return
        runCatching { ModelCatalog.partFile(appContext, modelId).delete() }
        val installed = ModelCatalog.installedFile(appContext, modelId)
        runCatching { installed.delete() }
        runCatching { installed.parentFile?.delete() }
        store.deleteDownloadState(modelId)
        _states.update { cur ->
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

    private suspend fun downloadResumable(spec: LocalModelSpec, part: File) {
        var offset = if (part.exists()) part.length() else 0L
        if (offset > spec.expectedBytes) {
            part.delete()
            offset = 0L
        }
        if (offset == spec.expectedBytes) return

        val savedEtag = store.getDownloadState(spec.id)?.etag?.takeIf { it.isNotBlank() }
        val reqBuilder = Request.Builder().url(spec.downloadUrl).get()
        if (offset > 0L) {
            reqBuilder.header("Range", "bytes=$offset-")
            if (savedEtag != null) {
                reqBuilder.header("If-Range", savedEtag)
            }
        }
        val call = http.newCall(reqBuilder.build())
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            currentCoroutineContext().ensureActive()
            call.execute().use { res ->
                currentCoroutineContext().ensureActive()
                if (res.code == 416) {
                    // Range not satisfiable -> restart cleanly.
                    part.delete()
                    offset = 0L
                    throw IllegalStateException("Download offset reset — tap Retry to resume.")
                }
                if (!res.isSuccessful && res.code != 206) {
                    throw IllegalStateException("Download server returned HTTP ${res.code}")
                }
                val isPartial = res.code == 206
                val append = isPartial && offset > 0L
                if (!append) offset = 0L

                val etag = res.header("ETag") ?: savedEtag
                val contentLen = res.body?.contentLength() ?: -1L
                val total = when {
                    isPartial && contentLen > 0L -> offset + contentLen
                    !isPartial && contentLen > 0L -> contentLen
                    else -> spec.expectedBytes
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
                        out.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 350L || downloaded >= total) {
                            currentCoroutineContext().ensureActive()
                            lastEmitMs = now
                            publish(
                                ModelDownloadRecord(
                                    modelId = spec.id,
                                    status = STATUS_DOWNLOADING,
                                    bytesDownloaded = downloaded,
                                    totalBytes = total,
                                    etag = etag,
                                    error = null,
                                    updatedAtMs = now,
                                ),
                            )
                        }
                    }
                    out.flush()
                }
                currentCoroutineContext().ensureActive()
            }
        } catch (io: IOException) {
            if (call.isCanceled() || !currentCoroutineContext().isActive) {
                throw CancellationException("Download cancelled", io)
            }
            throw io
        } finally {
            cancelHandle?.dispose()
        }
    }

    private suspend fun verifyAndPublish(spec: LocalModelSpec, part: File) {
        currentCoroutineContext().ensureActive()
        val total = part.length()
        if (total != spec.expectedBytes) {
            throw IllegalStateException("Incomplete download (${formatGb(total)} of ${formatGb(spec.expectedBytes)})")
        }
        publish(
            ModelDownloadRecord(
                modelId = spec.id,
                status = STATUS_VERIFYING,
                bytesDownloaded = 0L,
                totalBytes = total,
                etag = null,
                error = null,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        var verified = 0L
        var lastEmitMs = 0L
        FileInputStream(part).use { input ->
            while (currentCoroutineContext().isActive) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
                verified += n
                val now = System.currentTimeMillis()
                if (now - lastEmitMs >= 250L || verified >= total) {
                    currentCoroutineContext().ensureActive()
                    lastEmitMs = now
                    publish(
                        ModelDownloadRecord(
                            modelId = spec.id,
                            status = STATUS_VERIFYING,
                            bytesDownloaded = verified,
                            totalBytes = total,
                            etag = null,
                            error = null,
                            updatedAtMs = now,
                        ),
                    )
                }
            }
        }
        currentCoroutineContext().ensureActive()
        val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actualSha.equals(spec.sha256, ignoreCase = true)) {
            part.delete()
            throw IllegalStateException("File checksum mismatch — please download again.")
        }
        val dest = ModelCatalog.installedFile(appContext, spec.id)
        dest.parentFile?.mkdirs()
        // POSIX/Android rename atomically replaces dest without a window where dest is missing.
        if (!part.renameTo(dest)) {
            throw IllegalStateException("Couldn't finalize downloaded model file.")
        }
        publish(
            ModelDownloadRecord(
                modelId = spec.id,
                status = STATUS_READY,
                bytesDownloaded = spec.expectedBytes,
                totalBytes = spec.expectedBytes,
                etag = null,
                error = null,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    private fun publish(record: ModelDownloadRecord) {
        store.saveDownloadState(record)
        _states.update { it + (record.modelId to record) }
    }

    private fun availableStorageBytes(): Long = runCatching {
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

    private fun formatGb(bytes: Long): String = String.format(java.util.Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))

    companion object {
        private const val TAG = "LayerModelDownload"
        const val STATUS_NONE = "none"
        const val STATUS_DOWNLOADING = "downloading"
        const val STATUS_PAUSED = "paused"
        const val STATUS_VERIFYING = "verifying"
        const val STATUS_READY = "ready"
        const val STATUS_ERROR = "error"
    }
}
