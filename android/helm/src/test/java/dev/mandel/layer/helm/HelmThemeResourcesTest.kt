package dev.mandel.layer.helm

import android.graphics.Typeface
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import dev.mandel.layer.design.InstrumentDark
import dev.mandel.layer.design.InstrumentLight
import dev.mandel.layer.design.LayerTypography
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class HelmThemeResourcesTest {
    @Test fun aDeviceWithoutThePixelFontStillGetsATypeface() {
        val resolver = createFontFamilyResolver(RuntimeEnvironment.getApplication())
        for (weight in listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold))
            assertTrue(resolver.resolve(LayerTypography.bodyLarge.fontFamily, weight).value is Typeface)
    }

    @Test fun theWindowOpensInTheThemesOwnSurface() {
        fun window(dir: String) = Regex("""helm_window_bg">(#\w{6})<""")
            .find(File("src/main/res/$dir/colors.xml").readText())!!.groupValues[1]
        fun hex(color: Color) = "#%06X".format(color.toArgb() and 0xFFFFFF)
        assertEquals(hex(InstrumentLight.surface), window("values"))
        assertEquals(hex(InstrumentDark.surface), window("values-night"))
    }
}
