package dev.mandel.layer.helm

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import dev.mandel.layer.design.InstrumentDark
import dev.mandel.layer.design.InstrumentLight
import dev.mandel.layer.design.LayerSignals
import dev.mandel.layer.design.SignalsDark
import dev.mandel.layer.design.SignalsLight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/** WCAG contrast (normal, deuteranopia, and protanopia) for every pairing Helm's fixed palettes promise. */
class HelmThemeContrastTest {
    private class Palette(val name: String, val scheme: ColorScheme, val signals: LayerSignals) {
        val surfaces = mapOf(
            "canvas" to scheme.surface, "rail" to scheme.surfaceContainerLow,
            "card" to scheme.surfaceContainer, "control" to scheme.surfaceContainerHigh,
        )
    }

    private val palettes = listOf(
        Palette("dark", InstrumentDark, SignalsDark),
        Palette("light", InstrumentLight, SignalsLight),
    )

    // Machado et al. (2009) full-severity dichromacy simulation matrices in linear RGB.
    private val deuteranopia = arrayOf(
        doubleArrayOf(0.367322, 0.860646, -0.227968),
        doubleArrayOf(0.280085, 0.672501, 0.047413),
        doubleArrayOf(-0.011820, 0.042940, 0.968881),
    )
    private val protanopia = arrayOf(
        doubleArrayOf(0.152286, 1.052583, -0.204868),
        doubleArrayOf(0.114503, 0.786281, 0.099216),
        doubleArrayOf(-0.003882, -0.048116, 1.051998),
    )

    private fun srgbToLinear(c: Float): Double =
        if (c <= 0.04045f) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

    private fun simulatedLuminance(color: Color, matrix: Array<DoubleArray>?): Double {
        if (matrix == null) return color.luminance().toDouble()
        val r = srgbToLinear(color.red)
        val g = srgbToLinear(color.green)
        val b = srgbToLinear(color.blue)
        val sr = (matrix[0][0] * r + matrix[0][1] * g + matrix[0][2] * b).coerceIn(0.0, 1.0)
        val sg = (matrix[1][0] * r + matrix[1][1] * g + matrix[1][2] * b).coerceIn(0.0, 1.0)
        val sb = (matrix[2][0] * r + matrix[2][1] * g + matrix[2][2] * b).coerceIn(0.0, 1.0)
        return 0.2126 * sr + 0.7152 * sg + 0.0722 * sb
    }

    private fun atLeast(min: Double, what: String, ink: Color, paper: Color, matrix: Array<DoubleArray>? = null) {
        val a = simulatedLuminance(ink, matrix) + 0.05
        val b = simulatedLuminance(paper, matrix) + 0.05
        val ratio = maxOf(a, b) / minOf(a, b)
        assertTrue("$what is %.2f:1, under $min:1".format(ratio), ratio >= min)
    }

    @Test fun textAndSignalsReadOnEverySurface() {
        val modes = listOf("normal" to null, "deuteranopia" to deuteranopia, "protanopia" to protanopia)
        for (p in palettes) for ((on, surface) in p.surfaces) {
            val inks = mapOf(
                "ink" to p.scheme.onSurface, "ink2" to p.scheme.onSurfaceVariant, "ink3" to p.signals.ink3,
                "accent" to p.scheme.primary, "attention" to p.signals.attention, "running" to p.signals.running,
                "error" to p.scheme.error, "secondary" to p.scheme.secondary, "tertiary" to p.scheme.tertiary,
            )
            for ((name, ink) in inks) for ((mode, matrix) in modes) {
                atLeast(4.5, "${p.name} $name on $on ($mode)", ink, surface, matrix)
            }
            if (p.name == "dark") {
                for ((mode, matrix) in modes) {
                    atLeast(7.0, "dark error on $on ($mode)", p.scheme.error, surface, matrix)
                }
            }
        }
    }

    @Test fun controlOutlinesShowOnEverySurface() {
        for (p in palettes) for ((on, surface) in p.surfaces)
            atLeast(3.0, "${p.name} outline on $on", p.scheme.outline, surface)
    }

    @Test fun contentReadsOnItsOwnFill() {
        val modes = listOf("normal" to null, "deuteranopia" to deuteranopia, "protanopia" to protanopia)
        for (p in palettes) with(p.scheme) {
            val pairs = mapOf(
                "onPrimary" to (onPrimary to primary),
                "onPrimaryContainer" to (onPrimaryContainer to primaryContainer),
                "onSecondary" to (onSecondary to secondary),
                "onSecondaryContainer" to (onSecondaryContainer to secondaryContainer),
                "onTertiary" to (onTertiary to tertiary),
                "onTertiaryContainer" to (onTertiaryContainer to tertiaryContainer),
                "onError" to (onError to error),
                "onErrorContainer" to (onErrorContainer to errorContainer),
                "error on its container" to (error to errorContainer),
                "attention on its container" to (p.signals.attention to p.signals.attentionContainer),
                "ink on attentionContainer" to (onSurface to p.signals.attentionContainer),
                "inverseOnSurface" to (inverseOnSurface to inverseSurface),
                "inversePrimary" to (inversePrimary to inverseSurface),
            )
            for ((name, pair) in pairs) for ((mode, matrix) in modes) {
                atLeast(4.5, "${p.name} $name ($mode)", pair.first, pair.second, matrix)
            }
        }
    }

    @Test fun markdownChipsStepOffTheirOwnPaper() {
        for (p in palettes) {
            val canvas = markdownColors(p.scheme.surface, bubble = false)
            val bubble = markdownColors(p.scheme.surfaceContainer, bubble = true)
            assertEquals(p.scheme.surfaceContainer, canvas.chip)
            assertEquals(if (p.name == "dark") p.scheme.surfaceContainerHigh else p.scheme.surface, bubble.chip)
            // Already readable, so the accent is used as it is.
            assertEquals(p.scheme.primary, canvas.link)
            assertEquals(p.scheme.primary, bubble.link)
            for (colors in listOf(canvas, bubble)) {
                atLeast(4.5, "${p.name} code", colors.code, colors.chip)
                atLeast(4.5, "${p.name} link in code", colors.link, colors.chip)
                atLeast(4.5, "${p.name} code label", p.signals.ink3, colors.chip)
            }
        }
    }
}
