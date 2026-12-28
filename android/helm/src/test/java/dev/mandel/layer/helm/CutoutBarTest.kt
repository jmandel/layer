package dev.mandel.layer.helm

import org.junit.Assert.*
import org.junit.Test

class CutoutBarTest {
    @Test fun coverScreenCenterPunchHoleSplitsIntoLeftAndRightWings() {
        // Real Pixel 11 Pro Fold cover screen geometry: 1080px wide, density 2.4375, cutout [484..596, 0..182]
        val cutouts = listOf(CutoutRect(left = 484, top = 0, right = 596, bottom = 182))
        val layout = resolveCutoutLayout(barLeftPx = 0, barWidthPx = 1080, cutouts = cutouts, density = 2.4375f)
        assertTrue(layout is CutoutLayout.Center)
        val center = layout as CutoutLayout.Center
        assertEquals(484f / 2.4375f, center.leftWidthDp, 0.1f)
        assertEquals(112f / 2.4375f, center.gapDp, 0.1f)
        assertEquals(484f / 2.4375f, center.rightWidthDp, 0.1f)
        assertEquals(182f / 2.4375f, center.heightDp, 0.1f)
    }

    @Test fun unfoldedSplitPanesOnlyPadThePaneWithCornerCutout() {
        // Unfolded screen 2076px wide, top-right camera at [1960..2040, 0..110]
        val cutouts = listOf(CutoutRect(left = 1960, top = 0, right = 2040, bottom = 110))
        val leftPane = resolveCutoutLayout(barLeftPx = 0, barWidthPx = 1038, cutouts = cutouts, density = 2.5f)
        assertEquals(CutoutLayout.None, leftPane)
        val rightPane = resolveCutoutLayout(barLeftPx = 1038, barWidthPx = 1038, cutouts = cutouts, density = 2.5f)
        assertTrue(rightPane is CutoutLayout.Trailing)
        assertEquals((2076 - 1960) / 2.5f, (rightPane as CutoutLayout.Trailing).insetDp, 0.1f)
    }

    @Test fun leadingCornerCutoutAndEmptyCutoutsResolveCleanly() {
        val leftCorner = listOf(CutoutRect(left = 20, top = 0, right = 100, bottom = 96))
        val layout = resolveCutoutLayout(barLeftPx = 0, barWidthPx = 1000, cutouts = leftCorner, density = 2f)
        assertEquals(CutoutLayout.Leading(insetDp = 50f, heightDp = 48f), layout)
        assertEquals(CutoutLayout.None, resolveCutoutLayout(0, 1000, emptyList(), 2f))
    }

    @Test fun binaryAndMagicMimeSniffingPreventRawPngTextModals() {
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00)
        assertEquals("image/png", sniffMagicMime(png))
        assertTrue(isLikelyBinary(png))

        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertEquals("image/jpeg", sniffMagicMime(jpeg))

        val pdf = "%PDF-1.7\n1 0 obj".toByteArray()
        assertEquals("application/pdf", sniffMagicMime(pdf))

        val utf8Text = "Hello world\nprice,rating\n5.65,4.8\n".toByteArray()
        assertNull(sniffMagicMime(utf8Text))
        assertFalse(isLikelyBinary(utf8Text))
    }
}
