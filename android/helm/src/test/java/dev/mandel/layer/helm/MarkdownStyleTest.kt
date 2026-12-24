package dev.mandel.layer.helm

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownStyleTest {
    private fun readable(ink: Color, paper: Color) {
        val a = ink.luminance()
        val b = paper.luminance()
        val ratio = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
        assertTrue("$ink on $paper has contrast $ratio", ratio >= 4.5f)
    }

    @Test fun linksAndCodeMeetContrastOnLayerAndDynamicSurfaces() {
        val layer = listOf(Color(0xFFF9F9FF), Color(0xFFD8E3F8), Color(0xFF111318), Color(0xFF3C4758))
        val warm = listOf(Color(0xFFFFF8F4), Color(0xFFF4DFCE), Color(0xFF18120F), Color(0xFF514233))
        val tones = (0..255).map { Color(it, it, it) }
        for (paper in layer + warm + tones) for (bubble in listOf(false, true)) {
            val colors = markdownColors(paper, bubble)
            readable(colors.link, paper)
            readable(colors.link, colors.chip)
            readable(colors.code, colors.chip)
        }
    }

    @Test fun linkLabelsAndBareUrlsAreUnderlinedWithoutChangingSelection() {
        val colors = markdownColors(Color.White, bubble = false)
        val source = "Read [the guide](https://example.org/guide), then https://example.org/start."
        val text = inline(source, colors.code, colors.link)
        assertEquals("Read the guide, then https://example.org/start.", text.text)
        val links = text.getLinkAnnotations(0, text.length)
        assertEquals(listOf("the guide", "https://example.org/start"), links.map { text.text.substring(it.start, it.end) })
        assertEquals(listOf("https://example.org/guide", "https://example.org/start"), links.map { (it.item as LinkAnnotation.Url).url })
        for (range in links) {
            assertEquals(colors.link, range.item.styles?.style?.color)
            assertEquals(TextDecoration.Underline, range.item.styles?.style?.textDecoration)
        }
    }

    @Test fun linkedCodeKeepsMonospaceAndUsesLinkInkEvenInsideEmphasis() {
        val colors = markdownColors(Color(0xFF3C4758), bubble = true)
        val source = "Try `pack` and [**`--dry-run`**](https://example.org/cli)."
        val text = inline(source, colors.code, colors.link)
        assertEquals("Try pack and --dry-run.", text.text)
        assertEquals(text.text, plain(source))
        val code = text.spanStyles.filter { it.item.fontFamily == FontFamily.Monospace }
        assertEquals(listOf(colors.code, colors.link), code.map { it.item.color })
        val link = text.getLinkAnnotations(0, text.length).single()
        assertEquals(code.last().start, link.start)
        assertEquals(code.last().end, link.end)
        assertEquals(TextDecoration.Underline, link.item.styles?.style?.textDecoration)
    }

    @Test fun aUrlLabelHasOnlyTheExplicitDestinationAndLiteralCodeStaysInert() {
        val text = inline("[https://label.org](https://example.org) and `https://code.org`", Color.Black, Color.Blue)
        val link = text.getLinkAnnotations(0, text.length).single()
        assertEquals("https://example.org", (link.item as LinkAnnotation.Url).url)
        assertEquals("https://label.org", text.text.substring(link.start, link.end))
    }
}
