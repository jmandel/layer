package dev.mandel.layer.design

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** The Pixel's own sans. Device fonts are optional: where the name isn't known, Compose uses the default family. */
private val PixelSans = FontFamily(
    listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold)
        .map { Font(DeviceFontFamilyName("google-sans-flex"), it) },
)

private fun TextStyle.sized(size: Int, line: Int, weight: FontWeight, tracking: Double = 0.0) =
    copy(fontFamily = PixelSans, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight, letterSpacing = tracking.sp)

/** 600 names a thing, 500 labels a control, 400 is for reading (docs/VISUAL_LANGUAGE.md §5). */
val LayerTypography: Typography = Typography().run {
    copy(
        displayLarge = displayLarge.copy(fontFamily = PixelSans),
        displayMedium = displayMedium.copy(fontFamily = PixelSans),
        displaySmall = displaySmall.copy(fontFamily = PixelSans),
        headlineLarge = headlineLarge.copy(fontFamily = PixelSans),
        headlineMedium = headlineMedium.copy(fontFamily = PixelSans),
        headlineSmall = headlineSmall.sized(22, 28, FontWeight.SemiBold, -0.2),
        titleLarge = titleLarge.sized(18, 24, FontWeight.SemiBold, -0.1),
        titleMedium = titleMedium.sized(16, 22, FontWeight.SemiBold),
        titleSmall = titleSmall.sized(14, 20, FontWeight.SemiBold),
        bodyLarge = bodyLarge.sized(16, 25, FontWeight.Normal),
        bodyMedium = bodyMedium.sized(14, 20, FontWeight.Normal),
        bodySmall = bodySmall.sized(12, 16, FontWeight.Normal),
        labelLarge = labelLarge.sized(14, 20, FontWeight.Medium),
        labelMedium = labelMedium.sized(12, 16, FontWeight.Medium, 0.1),
        labelSmall = labelSmall.sized(11, 16, FontWeight.Medium, 0.2),
    )
}

/** Styles named for their use, between Material's sizes. They go with [LayerTypography]. */
object LayerText {
    /** A row's title when it needs the owner or is unread. */
    val rowStrong = LayerTypography.bodyLarge.sized(15, 20, FontWeight.SemiBold)
    val row = LayerTypography.bodyLarge.sized(15, 20, FontWeight.Medium)
    /** A row's second line. */
    val rowMeta = LayerTypography.bodyMedium.sized(13, 18, FontWeight.Normal)
    /** A tool step or a summary of work. */
    val trace = LayerTypography.bodyMedium.sized(14, 20, FontWeight.Normal)
    val section = LayerTypography.labelLarge.sized(13, 18, FontWeight.Medium)
}
