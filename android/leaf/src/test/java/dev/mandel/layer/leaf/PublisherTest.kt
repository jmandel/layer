@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf

import dev.mandel.layer.leaf.reader.PdfLayout
import dev.mandel.layer.leaf.reader.epubCss
import dev.mandel.layer.leaf.ui.Look
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.readium.r2.navigator.preferences.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PublisherTest {
    @Test fun portraitSpreadsForceTwoColumnsOnlyForHorizontalText() {
        val spread = PdfLayout(paired = true)
        val css = spread.epubCss(vertical = false).toCssProperties()
        assertEquals("2", css["column-count"])
        assertEquals("auto", css["--RS__colWidth"])
        assertEquals("22px", css["--RS__pageGutter"])
        assertNull(spread.epubCss(vertical = true).toCssProperties()["column-count"])
        assertNull(PdfLayout().epubCss(vertical = false).toCssProperties()["column-count"])
    }

    @Test fun publisherTypographySurvivesThemesSizingAndFoldChanges() {
        val themes = listOf(Theme.LIGHT, Theme.SEPIA, Theme.DARK, Theme.DARK)
        for (paired in listOf(false, true)) for (palette in themes.indices) {
            val look = Look(palette, size = 1.25f, margins = 1.5f)
            val prefs = look.preferences(paired)
            assertEquals(true, prefs.publisherStyles)
            assertNull(prefs.fontFamily)
            assertNull(prefs.lineHeight)
            assertNull(prefs.textAlign)
            assertNull(prefs.hyphens)
            assertEquals(1.25, prefs.fontSize)
            assertEquals(1.5, prefs.pageMargins)
            assertEquals(themes[palette], prefs.theme)
            assertEquals(look.paper, prefs.backgroundColor?.int)
            assertEquals(if (palette >= 2) 0xffdddcd9.toInt() else 0xff28251f.toInt(), prefs.textColor?.int)
            assertEquals(if (paired) ColumnCount.TWO else ColumnCount.ONE, prefs.columnCount)
            assertEquals(if (paired) Spread.ALWAYS else Spread.NEVER, prefs.spread)
            assertEquals(prefs, look.copy(alignment = "Auto").preferences(paired))
        }
    }

    @Test fun onlyExplicitTypographyEnablesReadiumOverrides() {
        val look = Look(0)
        val defaults = look.preferences(true)
        assertEquals(true, defaults.publisherStyles)
        val custom = defaults.copy(publisherStyles = false)
        assertEquals(custom.copy(fontFamily = FontFamily.SERIF), look.copy(font = "Serif").preferences(true))
        assertEquals(custom.copy(fontFamily = FontFamily.SANS_SERIF), look.copy(font = "Sans").preferences(true))
        assertEquals(custom.copy(textAlign = TextAlign.START), look.copy(alignment = "Start").preferences(true))
        assertEquals(custom.copy(textAlign = TextAlign.JUSTIFY), look.copy(alignment = "Justify").preferences(true))
        assertEquals(custom.copy(lineHeight = 1.5), look.copy(line = 1.5f).preferences(true))
        assertEquals(custom.copy(hyphens = true), look.copy(hyphens = true).preferences(true))
    }
}
