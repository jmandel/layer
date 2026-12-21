package dev.mandel.layer.reed.ai

import android.content.Context
import android.graphics.Bitmap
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
import dev.mandel.layer.reed.ui.ImageCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

enum class AiBackend(val label: String) {
    PROMPT("Explanation · Gemini Nano"),
    IMAGE_DESCRIPTION("Description · Gemini Nano"),
}

sealed interface AiDescribeState {
    data object Checking : AiDescribeState
    data class Downloadable(val backend: AiBackend) : AiDescribeState
    data class Downloading(val bytesDownloaded: Long, val totalBytes: Long) : AiDescribeState
    data class Streaming(val partialText: String, val backend: AiBackend) : AiDescribeState
    data class Ready(val text: String, val backend: AiBackend) : AiDescribeState
    data class Unavailable(val reason: String) : AiDescribeState
    data class Error(val message: String) : AiDescribeState
}

/**
 * Dual-engine on-device image understanding for Reed:
 * 1. Fast verbatim OCR transcription via unbundled Google Play Services ML Kit Text Recognition v2.
 * 2. Visual explanation via on-device Gemini Nano (AICore):
 *    - Primary: ML Kit GenAI Prompt API (image + OCR text + post context -> concise visual explanation).
 *    - Fallback: ML Kit GenAI Image Description API (concise on-device visual description).
 *
 * Strictly on-device — images never leave the phone to any external AI service.
 */
class ImageReaderEngine(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val images: ImageCache,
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

    /**
     * Explains what [imageUrl] shows using on-device Gemini Nano (Prompt API with image + OCR + post
     * context first, automatically falling back to Image Description API if Prompt API is unavailable).
     *
     * When [allowDownload] is false and the model is downloadable, emits [AiDescribeState.Downloadable]
     * so the user can initiate the one-time on-device AICore download explicitly.
     */
    fun describeUrl(
        imageUrl: String,
        ocrText: String? = null,
        postContext: String? = null,
        allowDownload: Boolean = false,
    ): Flow<AiDescribeState> = channelFlow {
        send(AiDescribeState.Checking)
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
                var totalBytes = 0L
                try {
                    emit(AiDescribeState.Downloading(0L, 0L))
                    model.download().collect { ds ->
                        when (ds) {
                            is DownloadStatus.DownloadStarted -> {
                                totalBytes = ds.bytesToDownload
                                emit(AiDescribeState.Downloading(0L, totalBytes))
                            }
                            is DownloadStatus.DownloadProgress -> {
                                emit(AiDescribeState.Downloading(ds.totalBytesDownloaded, totalBytes))
                            }
                            is DownloadStatus.DownloadFailed -> throw ds.e
                            DownloadStatus.DownloadCompleted -> Unit
                        }
                    }
                } catch (t: Throwable) {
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
            Log.w(TAG, "ImageDescriber checkFeatureStatus failed", t)
            emit(AiDescribeState.Unavailable(friendlyAiError(t)))
            return
        }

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
                var totalBytes = 0L
                try {
                    emit(AiDescribeState.Downloading(0L, 0L))
                    client.downloadFeature(
                        object : DownloadCallback {
                            override fun onDownloadStarted(bytesToDownload: Long) {
                                totalBytes = bytesToDownload
                            }

                            override fun onDownloadProgress(totalBytesDownloaded: Long) = Unit

                            override fun onDownloadFailed(e: GenAiException) {
                                Log.w(TAG, "ImageDescriber download failed: code=${e.errorCode}", e)
                            }

                            override fun onDownloadCompleted() = Unit
                        },
                    ).await()
                } catch (t: Throwable) {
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
                }
            }.await()
            val finalText = result.description.trim().ifBlank { acc.toString().trim() }
            if (finalText.isBlank()) {
                emit(AiDescribeState.Error("Gemini Nano returned an empty description."))
            } else {
                emit(AiDescribeState.Ready(finalText, AiBackend.IMAGE_DESCRIPTION))
            }
        } catch (t: Throwable) {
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
