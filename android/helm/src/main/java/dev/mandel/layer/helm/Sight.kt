package dev.mandel.layer.helm

import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dev.mandel.layer.helm.server.IHelmServer
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Reads text off a hidden screen's picture, for apps that draw it without telling Android what it says. */
class Sight {
    private val reader by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /** Tells the server what's written on the screen, if an app leaves some of it unsaid. */
    suspend fun fill(server: IHelmServer, screen: Int): Boolean {
        if (!server.unsaid(screen)) {
            server.seen(screen, emptyArray(), IntArray(0))
            return false
        }
        val picture = server.picture(screen, 10_000) ?: return false
        val lines = withTimeoutOrNull(5_000) {
            suspendCancellableCoroutine { go ->
                reader.process(InputImage.fromBitmap(picture, 0)).addOnCompleteListener { t -> go.resume(if (t.isSuccessful) t.result.textBlocks.flatMap { it.lines } else emptyList()) }
            }
        }.orEmpty().filter { it.boundingBox != null }
        server.seen(screen, lines.map { it.text }.toTypedArray(), lines.flatMap { l -> l.boundingBox!!.let { listOf(it.left, it.top, it.right, it.bottom) } }.toIntArray())
        return lines.isNotEmpty()
    }
}
