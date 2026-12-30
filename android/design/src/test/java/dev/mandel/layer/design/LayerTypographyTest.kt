package dev.mandel.layer.design

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Test

class LayerTypographyTest {
    private fun check(style: TextStyle, size: Int, line: Int, weight: Int, tracking: Double = 0.0) {
        assertEquals(size.sp, style.fontSize)
        assertEquals(line.sp, style.lineHeight)
        assertEquals(FontWeight(weight), style.fontWeight)
        assertEquals(tracking.sp, style.letterSpacing)
        assertEquals(LayerTypography.bodyLarge.fontFamily, style.fontFamily)
    }

    @Test fun scaleMatchesTheVisualLanguage() = with(LayerTypography) {
        check(headlineSmall, 22, 28, 600, -0.2)
        check(titleLarge, 18, 24, 600, -0.1)
        check(titleMedium, 16, 22, 600)
        check(titleSmall, 14, 20, 600)
        check(bodyLarge, 16, 25, 400)
        check(bodyMedium, 14, 20, 400)
        check(bodySmall, 12, 16, 400)
        check(labelLarge, 14, 20, 500)
        check(labelMedium, 12, 16, 500, 0.1)
        check(labelSmall, 11, 16, 500, 0.2)
        check(LayerText.rowStrong, 15, 20, 600)
        check(LayerText.row, 15, 20, 500)
        check(LayerText.rowMeta, 13, 18, 400)
        check(LayerText.trace, 14, 20, 400)
        check(LayerText.section, 13, 18, 500)
    }
}
