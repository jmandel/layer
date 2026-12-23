package dev.mandel.layer.scroll.ai

import android.content.Context
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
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
import dev.mandel.layer.scroll.ui.ImageCache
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
 * Multi-backend image understanding for Scroll:
 * 1. Fast verbatim OCR transcription via unbundled Google Play Services ML Kit Text Recognition v2.
 * 2. Shared Layer inference via `LayerInference` (`:inference` process in `dev.mandel.layer`) supporting:
 *    - On-device Gemma 4 E2B / E4B (LiteRT-LM, zero storage duplication in Scroll)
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
    @Volatile
    private var recognizer: TextRecognizer? = null

    private fun getRecognizer(): TextRecognizer {
        return recognizer ?: synchronized(this) {
            recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
                recognizer = it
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

    private val nano = NanoVision(images)
    fun describeUrl(imageUrl: String, ocrText: String?, postContext: String?, allowDownload: Boolean) =
        nano.describeUrl(imageUrl, ocrText, postContext, allowDownload)

    companion object {
        private const val TAG = "ScrollImageReader"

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
