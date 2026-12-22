package dev.mandel.layer.helm

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dev.mandel.layer.helm.server.Box
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A line of text seen in a picture. */
data class Line(val text: String, val at: Box)

/** Reads text off a picture. */
class Sight {
    private val reader by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /** What's written in it, in reading order. */
    suspend fun read(picture: Bitmap): List<Line> {
        val read = withTimeoutOrNull(10_000) {
            suspendCancellableCoroutine<Text> { go ->
                reader.process(InputImage.fromBitmap(picture, 0)).addOnCompleteListener { t -> if (t.isSuccessful) go.resume(t.result) else go.resumeWithException(t.exception!!) }
            }
        } ?: throw IllegalStateException("reading the picture took too long")
        return inOrder(read.textBlocks.flatMap { it.lines }.flatMap(::apart).map { (text, r) -> Line(text, Box(r.left, r.top, r.right, r.bottom)) })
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

    companion object {
        /** Top to bottom, and left to right where they're side by side. */
        fun inOrder(lines: List<Line>): List<Line> {
            val rows = ArrayList<MutableList<Line>>()
            for (l in lines.sortedBy { it.at.top }) {
                val row = rows.lastOrNull()
                if (row != null && (l.at.top + l.at.bottom) / 2 < row[0].at.bottom) row += l else rows += mutableListOf(l)
            }
            return rows.flatMap { r -> r.sortedBy { it.at.left } }
        }
    }
}
