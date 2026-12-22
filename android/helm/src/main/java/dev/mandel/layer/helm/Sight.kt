package dev.mandel.layer.helm

import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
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
        }.orEmpty().flatMap { apart(it) }
        server.seen(screen, lines.map { it.first }.toTypedArray(), lines.flatMap { (_, at) -> listOf(at.left, at.top, at.right, at.bottom) }.toIntArray())
        return lines.isNotEmpty()
    }

    /** A line, split where a wide gap says its parts are different things, such as two buttons side by side. */
    private fun apart(l: Text.Line): List<Pair<String, Rect>> {
        val out = ArrayList<Pair<String, Rect>>()
        for (w in l.elements) {
            val at = w.boundingBox ?: continue
            val last = out.lastOrNull()
            if (last != null && at.left - last.second.right < at.height() * 1.2f) out[out.size - 1] = "${last.first} ${w.text}" to Rect(last.second).apply { union(at) }
            else out += w.text to Rect(at)
        }
        return out
    }
}
