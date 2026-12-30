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

/** WCAG contrast for every pairing Helm's fixed palettes promise. */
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

    private fun atLeast(min: Double, what: String, ink: Color, paper: Color) {
        val a = ink.luminance() + 0.05
        val b = paper.luminance() + 0.05
        val ratio = maxOf(a, b) / minOf(a, b)
        assertTrue("$what is %.2f:1, under $min:1".format(ratio), ratio >= min)
    }

    @Test fun textAndSignalsReadOnEverySurface() {
        for (p in palettes) for ((on, surface) in p.surfaces) {
            val inks = mapOf(
                "ink" to p.scheme.onSurface, "ink2" to p.scheme.onSurfaceVariant, "ink3" to p.signals.ink3,
                "accent" to p.scheme.primary, "attention" to p.signals.attention, "running" to p.signals.running,
                "error" to p.scheme.error, "secondary" to p.scheme.secondary, "tertiary" to p.scheme.tertiary,
            )
            for ((name, ink) in inks) atLeast(4.5, "${p.name} $name on $on", ink, surface)
        }
    }

    @Test fun controlOutlinesShowOnEverySurface() {
        for (p in palettes) for ((on, surface) in p.surfaces)
            atLeast(3.0, "${p.name} outline on $on", p.scheme.outline, surface)
    }

    @Test fun contentReadsOnItsOwnFill() {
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
            for ((name, pair) in pairs) atLeast(4.5, "${p.name} $name", pair.first, pair.second)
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
