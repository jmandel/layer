package dev.mandel.layer.scroll.ai

import android.util.Log
import com.google.mlkit.genai.common.DownloadCallback
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.imagedescription.ImageDescriber
import com.google.mlkit.genai.imagedescription.ImageDescriberOptions
import com.google.mlkit.genai.imagedescription.ImageDescription
import com.google.mlkit.genai.imagedescription.ImageDescriptionRequest
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import dev.mandel.layer.scroll.ai.ImageReaderEngine.Companion.buildExplainPrompt
import dev.mandel.layer.scroll.ui.ImageCache
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

internal class NanoVision(private val images: ImageCache) {
    private val TAG = "NanoVision"
    private val aiLock = Mutex()

    @Volatile
    private var promptModel: GenerativeModel? = null

    @Volatile
    private var describer: ImageDescriber? = null

    private fun getPromptModel(): GenerativeModel {
        return promptModel ?: synchronized(this) {
            promptModel ?: Generation.getClient().also { promptModel = it }
        }
    }

    private fun getDescriber(): ImageDescriber {
        return describer ?: synchronized(this) {
            describer ?: ImageDescription.getClient(
                ImageDescriberOptions.builder().build(),
            ).also {
                describer = it
            }
        }
    }

    /**
     * Explains what [imageUrl] shows using standalone on-device Gemini Nano (Prompt API with image + OCR + post
     * context first, automatically falling back to Image Description API if Prompt API is unavailable).
     */
    fun describeUrl(
        imageUrl: String,
        ocrText: String? = null,
        postContext: String? = null,
        allowDownload: Boolean = false,
    ): Flow<AiDescribeState> = channelFlow {
        send(AiDescribeState.Checking("Preparing image…"))
        images.ensureCachedFile(imageUrl)
        aiLock.withLock {
            // 1. Try GenAI Prompt API (multimodal Gemini Nano: image + OCR + post context).
            val promptHandled = tryPromptApi(
                imageUrl = imageUrl,
                ocrText = ocrText,
                postContext = postContext,
                allowDownload = allowDownload,
                emit = { send(it) },
            )
            if (promptHandled) return@withLock

            // 2. Fallback to GenAI Image Description API.
            tryImageDescriptionApi(
                imageUrl = imageUrl,
                allowDownload = allowDownload,
                emit = { send(it) },
                tryEmit = { trySend(it) },
            )
        }
    }.buffer(Channel.UNLIMITED) // ML Kit callbacks cannot suspend. Preserve the last chunk before completion.

    /** Returns true if Prompt API produced a terminal state (Ready/Downloadable/Error); false to fall back. */
    private suspend fun tryPromptApi(
        imageUrl: String,
        ocrText: String?,
        postContext: String?,
        allowDownload: Boolean,
        emit: suspend (AiDescribeState) -> Unit,
    ): Boolean {
        val model = try {
            getPromptModel()
        } catch (t: Throwable) {
            Log.w(TAG, "Prompt API init failed, will try ImageDescription fallback", t)
            return false
        }

        val status = try {
            model.checkStatus()
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.w(TAG, "Prompt API checkStatus failed, will try ImageDescription fallback", t)
            return false
        }
        Log.i(TAG, "Prompt API checkStatus=$status allowDownload=$allowDownload")

        when (status) {
            FeatureStatus.UNAVAILABLE -> {
                Log.i(TAG, "Prompt API UNAVAILABLE on this device; trying ImageDescription fallback")
                return false
            }
            FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING -> {
                if (!allowDownload && status == FeatureStatus.DOWNLOADABLE) {
                    emit(AiDescribeState.Downloadable(AiBackend.PROMPT))
                    return true
                }
                val startedAt = System.currentTimeMillis()
                var totalBytes = 0L
                var downloaded = 0L
                try {
                    emit(AiDescribeState.Downloading(0L, 0L, startedAt, startedAt, AiBackend.PROMPT))
                    model.download().collect { ds ->
                        val now = System.currentTimeMillis()
                        when (ds) {
                            is DownloadStatus.DownloadStarted -> {
                                totalBytes = ds.bytesToDownload
                                Log.i(TAG, "Prompt API DownloadStarted totalBytes=$totalBytes")
                                emit(AiDescribeState.Downloading(downloaded, totalBytes, startedAt, now, AiBackend.PROMPT))
                            }
                            is DownloadStatus.DownloadProgress -> {
                                downloaded = ds.totalBytesDownloaded
                                emit(AiDescribeState.Downloading(downloaded, totalBytes, startedAt, now, AiBackend.PROMPT))
                            }
                            is DownloadStatus.DownloadFailed -> throw ds.e
                            DownloadStatus.DownloadCompleted -> {
                                Log.i(TAG, "Prompt API DownloadCompleted")
                                if (totalBytes > 0L) {
                                    emit(AiDescribeState.Downloading(totalBytes, totalBytes, startedAt, now, AiBackend.PROMPT))
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    Log.w(TAG, "Prompt API download failed", t)
                    emit(AiDescribeState.Error(friendlyAiError(t)))
                    return true
                }
            }
            FeatureStatus.AVAILABLE -> Unit
            else -> return false
        }

        val bmp = images.loadBitmap(imageUrl, maxDim = 1024)
        if (bmp == null) {
            emit(AiDescribeState.Error("Couldn't load image for Gemini Nano."))
            return true
        }

        return try {
            val promptText = buildExplainPrompt(ocrText = ocrText, postContext = postContext)
            val request = generateContentRequest(ImagePart(bmp), TextPart(promptText)) {
                temperature = 0.2f
                maxOutputTokens = 256
            }
            emit(AiDescribeState.Checking("Running Gemini Nano…"))
            val acc = StringBuilder()
            model.generateContentStream(request).collect { resp ->
                val chunk = resp.candidates.firstOrNull()?.text.orEmpty()
                if (chunk.isNotEmpty()) {
                    acc.append(chunk)
                    emit(AiDescribeState.Streaming(acc.toString(), AiBackend.PROMPT))
                }
            }
            val finalText = acc.toString().trim()
            if (finalText.isBlank()) {
                Log.w(TAG, "Prompt API returned empty text; falling back to ImageDescription")
                false
            } else {
                emit(AiDescribeState.Ready(finalText, AiBackend.PROMPT))
                true
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.w(TAG, "Prompt API multimodal inference failed; trying ImageDescription fallback", t)
            false
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private suspend fun tryImageDescriptionApi(
        imageUrl: String,
        allowDownload: Boolean,
        emit: suspend (AiDescribeState) -> Unit,
        tryEmit: (AiDescribeState) -> Unit,
    ) {
        val client = try {
            getDescriber()
        } catch (t: Throwable) {
            Log.w(TAG, "ImageDescriber init failed", t)
            emit(AiDescribeState.Unavailable("On-device Gemini Nano isn't available on this device."))
            return
        }

        val status = try {
            client.checkFeatureStatus().await()
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.w(TAG, "ImageDescriber checkFeatureStatus failed", t)
            emit(AiDescribeState.Unavailable(friendlyAiError(t)))
            return
        }
        Log.i(TAG, "ImageDescriber checkFeatureStatus=$status allowDownload=$allowDownload")

        when (status) {
            FeatureStatus.UNAVAILABLE -> {
                emit(AiDescribeState.Unavailable("On-device Gemini Nano image understanding isn't supported on this device."))
                return
            }
            FeatureStatus.DOWNLOADABLE, FeatureStatus.DOWNLOADING -> {
                if (!allowDownload && status == FeatureStatus.DOWNLOADABLE) {
                    emit(AiDescribeState.Downloadable(AiBackend.IMAGE_DESCRIPTION))
                    return
                }
                val startedAt = System.currentTimeMillis()
                val totalBytes = java.util.concurrent.atomic.AtomicLong(0L)
                val downloaded = java.util.concurrent.atomic.AtomicLong(0L)
                try {
                    emit(AiDescribeState.Downloading(0L, 0L, startedAt, startedAt, AiBackend.IMAGE_DESCRIPTION))
                    client.downloadFeature(
                        object : DownloadCallback {
                            override fun onDownloadStarted(bytesToDownload: Long) {
                                totalBytes.set(bytesToDownload)
                                Log.i(TAG, "ImageDescriber DownloadStarted totalBytes=$bytesToDownload")
                                tryEmit(
                                    AiDescribeState.Downloading(
                                        bytesDownloaded = downloaded.get(),
                                        totalBytes = bytesToDownload,
                                        startedAtMs = startedAt,
                                        lastProgressAtMs = System.currentTimeMillis(),
                                        backend = AiBackend.IMAGE_DESCRIPTION,
                                    ),
                                )
                            }

                            override fun onDownloadProgress(totalBytesDownloaded: Long) {
                                downloaded.set(totalBytesDownloaded)
                                tryEmit(
                                    AiDescribeState.Downloading(
                                        bytesDownloaded = totalBytesDownloaded,
                                        totalBytes = totalBytes.get(),
                                        startedAtMs = startedAt,
                                        lastProgressAtMs = System.currentTimeMillis(),
                                        backend = AiBackend.IMAGE_DESCRIPTION,
                                    ),
                                )
                            }

                            override fun onDownloadFailed(e: GenAiException) {
                                Log.w(TAG, "ImageDescriber download failed: code=${e.errorCode}", e)
                            }

                            override fun onDownloadCompleted() {
                                Log.i(TAG, "ImageDescriber DownloadCompleted")
                                val total = totalBytes.get()
                                if (total > 0L) {
                                    tryEmit(
                                        AiDescribeState.Downloading(
                                            bytesDownloaded = total,
                                            totalBytes = total,
                                            startedAtMs = startedAt,
                                            lastProgressAtMs = System.currentTimeMillis(),
                                            backend = AiBackend.IMAGE_DESCRIPTION,
                                        ),
                                    )
                                }
                            }
                        },
                    ).await()
                } catch (t: Throwable) {
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    Log.w(TAG, "ImageDescriber downloadFeature failed", t)
                    emit(AiDescribeState.Error(friendlyAiError(t)))
                    return
                }
            }
            FeatureStatus.AVAILABLE -> Unit
            else -> {
                emit(AiDescribeState.Unavailable("Gemini Nano status unavailable ($status)."))
                return
            }
        }

        val bmp = images.loadBitmap(imageUrl, maxDim = 1024)
        if (bmp == null) {
            emit(AiDescribeState.Error("Couldn't load image for Gemini Nano."))
            return
        }

        try {
            val request = ImageDescriptionRequest.builder(bmp).build()
            emit(AiDescribeState.Checking("Running Gemini Nano…"))
            val acc = StringBuilder()
            val result = client.runInference(request) { chunk ->
                if (chunk.isNotEmpty()) {
                    acc.append(chunk)
                    tryEmit(AiDescribeState.Streaming(acc.toString(), AiBackend.IMAGE_DESCRIPTION))
                }
            }.await()
            val finalText = result.description.trim().ifBlank { acc.toString().trim() }
            if (finalText.isBlank()) {
                emit(AiDescribeState.Error("Gemini Nano returned an empty description."))
            } else {
                emit(AiDescribeState.Ready(finalText, AiBackend.IMAGE_DESCRIPTION))
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Log.w(TAG, "ImageDescriber runInference failed", t)
            emit(AiDescribeState.Error(friendlyAiError(t)))
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    private fun friendlyAiError(t: Throwable): String {
        val cause = (t as? java.util.concurrent.ExecutionException)?.cause ?: t
        if (cause is GenAiException) {
            return when (cause.errorCode) {
                GenAiException.ErrorCode.BUSY -> "Gemini Nano is busy — try again in a moment."
                GenAiException.ErrorCode.NOT_ENOUGH_DISK_SPACE -> "Not enough free storage to download Gemini Nano assets."
                GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED -> "Bring Scroll to the foreground to run Gemini Nano."
                GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED -> "Gemini Nano reached its temporary on-device quota — try again shortly."
                else -> cause.message?.takeIf { it.isNotBlank() } ?: "Gemini Nano error (${cause.errorCode})."
            }
        }
        return cause.message?.takeIf { it.isNotBlank() } ?: "Couldn't run on-device Gemini Nano."
    }

}
