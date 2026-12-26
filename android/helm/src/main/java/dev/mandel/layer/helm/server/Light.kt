package dev.mandel.layer.helm.server

import android.graphics.Bitmap
import kotlin.math.abs

/** How light a picture is at points all over it: enough to tell whether it changed. */
class Light private constructor(private val levels: IntArray) {
    /** Whether every sampled pixel is pure black (e.g. a FLAG_SECURE window on a virtual display). */
    val isBlack: Boolean get() = levels.all { it == 0 }

    /** Whether anything looks different, but for something as small as a blinking cursor. */
    fun differs(from: Light) = (0 until BANDS).any { changed(from, it) }

    /**
     * Whether what's here moved along. That changes it nearly everywhere there
     * is something to see; an animation changes only its own part.
     */
    fun moved(from: Light): Boolean {
        val changed = (0 until BANDS).count { changed(from, it) }
        return changed > 0 && changed * 4 > (0 until BANDS).count { filled(it) || from.filled(it) }
    }

    // Fewer points than FEW can be a scroll bar, which shows up even when nothing scrolls.
    private fun changed(from: Light, band: Int) = points(band).count { abs(levels[it] - from.levels[it]) > CLOSE } >= FEW
    private fun filled(band: Int) = points(band).let { p -> p.count { abs(levels[it] - levels[p.first]) > CLOSE } >= FEW }
    private fun points(band: Int) = band * DEEP * ACROSS until (band + 1) * DEEP * ACROSS

    companion object {
        private const val BANDS = 48
        private const val DEEP = 4
        private const val ACROSS = 128
        private const val CLOSE = 24
        private const val FEW = 6

        /** [rgb] gives the colour at a point of the picture. */
        @JvmStatic fun of(area: Box, rgb: (Int, Int) -> Int) = Light(IntArray(BANDS * DEEP * ACROSS) { i ->
            val c = rgb(area.left + (i % ACROSS * 2 + 1) * area.width / (ACROSS * 2), area.top + (i / ACROSS * 2 + 1) * area.height / (BANDS * DEEP * 2))
            ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10
        })

        fun of(b: Bitmap): Light {
            val all = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
            return of(Box(0, 0, b.width, b.height)) { x, y -> all[y * b.width + x] }
        }
    }
}
