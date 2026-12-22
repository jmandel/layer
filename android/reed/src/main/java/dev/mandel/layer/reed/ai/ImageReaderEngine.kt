package dev.mandel.layer.reed.ai

import android.content.Context
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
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
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InferenceRequest
import dev.mandel.layer.client.inference.LayerInference
import dev.mandel.layer.client.inference.Part
import dev.mandel.layer.client.inference.Privacy
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.client.inference.Target
import dev.mandel.layer.reed.ui.ImageCache
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

enum class AiBackend(val label: String) {
    PROMPT("Gemini Nano · On device"),
    IMAGE_DESCRIPTION("Gemini Nano · On device"),
    LAYER("Layer AI"),
}

sealed interface AiDescribeState {
    data class Checking(val label: String = "Analyzing image…") : AiDescribeState
    data class Downloadable(val backend: AiBackend) : AiDescribeState
    data class Downloading(
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val startedAtMs: Long = System.currentTimeMillis(),
        val lastProgressAtMs: Long = startedAtMs,
        val backend: AiBackend = AiBackend.PROMPT,
    ) : AiDescribeState
    data class Streaming(val partialText: String, val backend: AiBackend, val routeLabel: String = backend.label) : AiDescribeState
    data class Ready(val text: String, val backend: AiBackend, val routeLabel: String = backend.label) : AiDescribeState
    data class Unavailable(val reason: String) : AiDescribeState
    data class Error(val message: String, val openLayerSettings: Boolean = false) : AiDescribeState
}

/**
 * Multi-backend image understanding for Reed:
 * 1. Fast verbatim OCR transcription via unbundled Google Play Services ML Kit Text Recognition v2.
 * 2. Shared Layer inference via `LayerInference` (`:inference` process in `dev.mandel.layer`) supporting:
 *    - On-device Gemma 4 E2B / E4B (LiteRT-LM, zero storage duplication in Reed)
 *    - OpenRouter (Claude, Gemini, GPT, open vision models)
 *    - ChatGPT subscriptions & OpenAI API
 * 3. Standalone fallback: on-device Gemini Nano (ML Kit GenAI Prompt / Image Description via AICore).
 */
class ImageReaderEngine(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val images: ImageCache,
    val layerInference: LayerInference? = null,
) {
    private val ocrLock = Mutex()
    private val aiLock = Mutex()

    @Volatile
    private var recognizer: TextRecognizer? = null

    @Volatile
    private var promptModel: GenerativeModel? = null

    @Volatile
    private var describer: ImageDescriber? = null

    private fun getRecognizer(): TextRecognizer {
        return recognizer ?: synchronized(this) {
            recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
                recognizer = it
            }
        }
    }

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
     * Runs on-device ML Kit OCR on [imageUrl] at full resolution and returns reflowed prose/lists.
     * Empty string means OCR succeeded cleanly and found no readable text.
     */
    suspend fun transcribeUrl(imageUrl: String): Result<String> = withContext(Dispatchers.Default) {
        runCatching {
            val bmp = images.loadBitmap(imageUrl, maxDim = 2560)
                ?: throw IllegalStateException("Couldn't load image")
            try {
                transcribeBitmap(bmp)
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    private suspend fun transcribeBitmap(bitmap: Bitmap): String = ocrLock.withLock {
        val input = InputImage.fromBitmap(bitmap, 0)
        val visionText = getRecognizer().process(input).await()
        val blocks = visionText.textBlocks.mapNotNull { block ->
            val rect = block.boundingBox
            val lines = block.lines.mapNotNull { line ->
                val lRect = line.boundingBox
                val t = line.text.trim()
                if (t.isEmpty()) null
                else OcrLine(
                    text = t,
                    left = lRect?.left ?: 0,
                    top = lRect?.top ?: 0,
                    right = lRect?.right ?: t.length * 10,
                    bottom = lRect?.bottom ?: 20,
                )
            }
            if (lines.isEmpty()) null
            else OcrBlock(
                lines = lines,
                left = rect?.left ?: lines.minOf { it.left },
                top = rect?.top ?: lines.minOf { it.top },
                right = rect?.right ?: lines.maxOf { it.right },
                bottom = rect?.bottom ?: lines.maxOf { it.bottom },
            )
        }
        val reflowed = OcrReflow.reflow(blocks)
        reflowed.ifBlank { visionText.text.trim() }
    }

    suspend fun probeLayerCapabilities(): Capabilities? = layerInference?.capabilities()

    /**
     * Explains [imageUrl] using a shared Layer inference [Profile] (Gemma 4 on device, OpenRouter,
     * ChatGPT subscription, or OpenAI API) via zero-copy `ParcelFileDescriptor` handoff.
     *
     * [allowCloud] must be explicitly `true` (from a direct user action) for a non-local profile
     * to send [Privacy.ALLOW_CLOUD]; automatic calls always pass `false` (`Privacy.LOCAL_ONLY`).
     */
    fun describeViaLayer(
        imageUrl: String,
        profile: Profile,
        ocrText: String? = null,
        postContext: String? = null,
        allowCloud: Boolean = false,
    ): Flow<AiDescribeState> = channelFlow {
        val client = layerInference
        if (client == null) {
            send(AiDescribeState.Unavailable("Layer inference isn't available."))
            return@channelFlow
        }
        if (!profile.local && !allowCloud) {
            send(AiDescribeState.Error("Cloud explanation requires an explicit tap."))
            return@channelFlow
        }
        send(AiDescribeState.Checking("Connecting to ${profile.label}…"))
        val file = images.ensureCachedFile(imageUrl)
        if (file == null) {
            send(AiDescribeState.Error("Couldn't load image for ${profile.label}."))
            return@channelFlow
        }
        val mime = sniffImageMime(file, imageUrl)
        val pfd = runCatching { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }.getOrNull()
        if (pfd == null) {
            send(AiDescribeState.Error("Couldn't open cached image file."))
            return@channelFlow
        }
        val req = InferenceRequest(
            target = Target.Profile(profile.id),
            privacy = if (!profile.local && allowCloud) Privacy.ALLOW_CLOUD else Privacy.LOCAL_ONLY,
            parts = listOf(
                Part.Image(pfd, mime, file.length()),
                Part.Text(buildExplainPrompt(ocrText = ocrText, postContext = postContext)),
            ),
            maxOutputTokens = 320,
            temperature = 0.2f,
        )
        var routeLabel = profile.label
        val acc = StringBuilder()
        client.generate(req, closeInputFdsAfterSubmit = true).collect { ev ->
            when (ev) {
                is InferenceEvent.Queued -> send(AiDescribeState.Checking("Waiting for ${profile.label}…"))
                is InferenceEvent.Started -> {
                    routeLabel = ev.route.displayName
                    send(AiDescribeState.Checking("Running $routeLabel…"))
                }
                is InferenceEvent.Progress -> send(AiDescribeState.Checking(ev.stage.ifBlank { "Running $routeLabel…" }))
                is InferenceEvent.Delta -> {
                    if (ev.text.isNotEmpty()) {
                        acc.append(ev.text)
                        send(AiDescribeState.Streaming(acc.toString().trim(), AiBackend.LAYER, routeLabel))
                    }
                }
                is InferenceEvent.Completed -> {
                    val finalText = acc.toString().trim()
                    if (finalText.isBlank()) {
                        send(AiDescribeState.Error("$routeLabel returned an empty explanation."))
                    } else {
                        send(AiDescribeState.Ready(finalText, AiBackend.LAYER, routeLabel))
                    }
                }
                is InferenceEvent.Failed -> {
                    val needsSettings = ev.error.code == InferenceErrorCode.ACCESS_REQUIRED ||
                        ev.error.code == InferenceErrorCode.MODEL_MISSING ||
                        ev.error.code == InferenceErrorCode.SIGN_IN_REQUIRED
                    send(AiDescribeState.Error(ev.error.message, openLayerSettings = needsSettings))
                }
                InferenceEvent.Cancelled -> Unit
                // Only conversations with tools have these.
                is InferenceEvent.Thinking, is InferenceEvent.ToolDelta, is InferenceEvent.ToolCall, is InferenceEvent.Carry -> Unit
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
        send(AiDescribeState.Checking("Analyzing image with Gemini Nano…"))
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
    }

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
            val acc = StringBuilder()
            model.generateContentStream(request).collect { resp ->
                val chunk = resp.candidates.firstOrNull()?.text.orEmpty()
                if (chunk.isNotEmpty()) {
                    acc.append(chunk)
                    emit(AiDescribeState.Streaming(acc.toString().trim(), AiBackend.PROMPT))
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
            val acc = StringBuilder()
            val result = client.runInference(request) { chunk ->
                if (chunk.isNotEmpty()) {
                    acc.append(chunk)
                    tryEmit(AiDescribeState.Streaming(acc.toString().trim(), AiBackend.IMAGE_DESCRIPTION))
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

    fun close() {
        runCatching { recognizer?.close() }
        runCatching { promptModel?.close() }
        runCatching { describer?.close() }
        recognizer = null
        promptModel = null
        describer = null
    }

    private fun friendlyAiError(t: Throwable): String {
        val cause = (t as? java.util.concurrent.ExecutionException)?.cause ?: t
        if (cause is GenAiException) {
            return when (cause.errorCode) {
                GenAiException.ErrorCode.BUSY -> "Gemini Nano is busy — try again in a moment."
                GenAiException.ErrorCode.NOT_ENOUGH_DISK_SPACE -> "Not enough free storage to download Gemini Nano assets."
                GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED -> "Bring Reed to the foreground to run Gemini Nano."
                GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED -> "Gemini Nano reached its temporary on-device quota — try again shortly."
                else -> cause.message?.takeIf { it.isNotBlank() } ?: "Gemini Nano error (${cause.errorCode})."
            }
        }
        return cause.message?.takeIf { it.isNotBlank() } ?: "Couldn't run on-device Gemini Nano."
    }

    companion object {
        private const val TAG = "ReedImageReader"

        internal fun sniffImageMime(file: File, fallbackUrl: String = ""): String {
            val header = ByteArray(16)
            val read = runCatching {
                FileInputStream(file).use { it.read(header) }
            }.getOrDefault(0)
            return sniffImageMime(if (read > 0) header.copyOf(read) else ByteArray(0), fallbackUrl)
        }

        internal fun sniffImageMime(header: ByteArray, fallbackUrl: String = ""): String {
            // PNG: 89 50 4E 47 0D 0A 1A 0A
            if (header.size >= 8 &&
                header[0] == 0x89.toByte() &&
                header[1] == 0x50.toByte() &&
                header[2] == 0x4E.toByte() &&
                header[3] == 0x47.toByte() &&
                header[4] == 0x0D.toByte() &&
                header[5] == 0x0A.toByte() &&
                header[6] == 0x1A.toByte() &&
                header[7] == 0x0A.toByte()
            ) {
                return "image/png"
            }
            // JPEG: FF D8 FF
            if (header.size >= 3 &&
                header[0] == 0xFF.toByte() &&
                header[1] == 0xD8.toByte() &&
                header[2] == 0xFF.toByte()
            ) {
                return "image/jpeg"
            }
            // WEBP: RIFF....WEBP
            if (header.size >= 12 &&
                header[0] == 'R'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == 'F'.code.toByte() &&
                header[8] == 'W'.code.toByte() &&
                header[9] == 'E'.code.toByte() &&
                header[10] == 'B'.code.toByte() &&
                header[11] == 'P'.code.toByte()
            ) {
                return "image/webp"
            }
            // GIF: GIF87a / GIF89a
            if (header.size >= 6 &&
                header[0] == 'G'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == '8'.code.toByte() &&
                (header[4] == '7'.code.toByte() || header[4] == '9'.code.toByte()) &&
                header[5] == 'a'.code.toByte()
            ) {
                return "image/gif"
            }
            // Fallback to URL hint only if magic bytes were unrecognized.
            return when {
                fallbackUrl.contains(".png", ignoreCase = true) || fallbackUrl.contains("format=png", ignoreCase = true) -> "image/png"
                fallbackUrl.contains(".webp", ignoreCase = true) || fallbackUrl.contains("format=webp", ignoreCase = true) -> "image/webp"
                fallbackUrl.contains(".gif", ignoreCase = true) || fallbackUrl.contains("format=gif", ignoreCase = true) -> "image/gif"
                else -> "image/jpeg"
            }
        }

        internal fun buildExplainPrompt(ocrText: String?, postContext: String?): String = buildString {
            append("Explain concisely in 2-4 plain sentences what this image shows. ")
            append("If it is a chart or graph, describe the axes, trend, and key takeaway. ")
            append("If it is a diagram or UI screenshot, explain the structure and what is happening. ")
            append("If it is a photo or illustration, describe the scene and subject clearly. ")
            append("Do not transcribe the text verbatim.")
            val cleanPost = postContext?.trim()?.take(280)
            if (!cleanPost.isNullOrBlank()) {
                append("\n\nPost context: ")
                append(cleanPost)
            }
            val cleanOcr = ocrText?.trim()?.take(1000)
            if (!cleanOcr.isNullOrBlank()) {
                append("\n\nText already extracted from the image (for reference):\n")
                append(cleanOcr)
            }
        }
    }
}
