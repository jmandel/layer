package dev.mandel.layer.design

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/** Where a theme's colors come from. */
enum class LayerPalette {
    /** Material You from the wallpaper on API 31+; below that, one static palette from slate blue #506682. */
    Wallpaper,

    /** Fixed neutral surfaces, slate-blue accent and state colors, so every pairing can be contrast-tested. */
    Instrument,
}

/** Meanings Material 3 has no role for. Each reads as text on every Instrument surface. */
@Immutable
data class LayerSignals(
    /** Quiet metadata: timestamps and counts. Use it instead of fading text with alpha. */
    val ink3: Color,
    /** Waiting on the owner, and nothing else. */
    val attention: Color,
    val attentionContainer: Color,
    /** Work under way. */
    val running: Color,
)

/** Light outside a [LayerTheme], as [MaterialTheme]'s own colors are. */
val LocalLayerSignals = staticCompositionLocalOf { SignalsLight }

@Composable
fun LayerTheme(
    dark: Boolean = isSystemInDarkTheme(),
    palette: LayerPalette = LayerPalette.Wallpaper,
    typography: Typography = Typography(),
    content: @Composable () -> Unit,
) {
    val ctx = LocalContext.current
    val scheme = remember(dark, ctx, palette) {
        when {
            palette == LayerPalette.Instrument -> if (dark) InstrumentDark else InstrumentLight
            Build.VERSION.SDK_INT >= 31 -> (if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)).withAccessibleError(dark)
            dark -> SlateDark
            else -> SlateLight
        }
    }
    CompositionLocalProvider(LocalLayerSignals provides if (dark) SignalsDark else SignalsLight) {
        MaterialTheme(colorScheme = scheme, typography = typography, content = content)
    }
}

/**
 * Overrides Material's red error roles with high-luminance-separation values verified under
 * full deuteranopia and protanopia so error copy stays crisp on both OLED dark and light surfaces.
 */
fun ColorScheme.withAccessibleError(dark: Boolean): ColorScheme = if (dark) copy(
    error = AccessibleErrorDark,
    onError = AccessibleOnErrorDark,
    errorContainer = AccessibleErrorContainerDark,
    onErrorContainer = AccessibleOnErrorContainerDark,
) else copy(
    error = AccessibleErrorLight,
    onError = AccessibleOnErrorLight,
    errorContainer = AccessibleErrorContainerLight,
    onErrorContainer = AccessibleOnErrorContainerLight,
)

private val AccessibleErrorDark = Color(0xFFFFC4B4)
private val AccessibleOnErrorDark = Color(0xFF4A0A06)
private val AccessibleErrorContainerDark = Color(0xFF4A1512)
private val AccessibleOnErrorContainerDark = Color(0xFFFFDAD6)

private val AccessibleErrorLight = Color(0xFF8C1D18)
private val AccessibleOnErrorLight = Color(0xFFFFFFFF)
private val AccessibleErrorContainerLight = Color(0xFFFFDAD6)
private val AccessibleOnErrorContainerLight = Color(0xFF410E0B)

val SignalsDark = LayerSignals(
    ink3 = Color(0xFF969BA5), attention = Color(0xFFFFB84D),
    attentionContainer = Color(0xFF33260F), running = Color(0xFF5FD4B1),
)

val SignalsLight = LayerSignals(
    ink3 = Color(0xFF5D636E), attention = Color(0xFF8A5200),
    attentionContainer = Color(0xFFFFEFD6), running = Color(0xFF0B6B54),
)

// The Instrument schemes call the constructor, which has no defaults: a role left out is a
// compile error, where darkColorScheme() would quietly fill it with Material's purple.
// Surfaces step canvas (surface), rail (containerLow), card (container), control (containerHigh).

val InstrumentDark = ColorScheme(
    primary = Color(0xFF9CC2FF), onPrimary = Color(0xFF06264D),
    primaryContainer = Color(0xFF1E3A5F), onPrimaryContainer = Color(0xFFD6E4FF),
    inversePrimary = Color(0xFF2F5FA8),
    secondary = Color(0xFFB9BDC6), onSecondary = Color(0xFF15171A),
    secondaryContainer = Color(0xFF2C2F36), onSecondaryContainer = Color(0xFFF2F3F5),
    tertiary = Color(0xFF5FD4B1), onTertiary = Color(0xFF003829),
    tertiaryContainer = Color(0xFF123B31), onTertiaryContainer = Color(0xFFC5F3E3),
    background = Color(0xFF08090B), onBackground = Color(0xFFF2F3F5),
    surface = Color(0xFF08090B), onSurface = Color(0xFFF2F3F5),
    surfaceVariant = Color(0xFF2C2F36), onSurfaceVariant = Color(0xFFB9BDC6),
    surfaceTint = Color(0xFFB9BDC6),
    inverseSurface = Color(0xFFF2F3F5), inverseOnSurface = Color(0xFF15171A),
    error = AccessibleErrorDark, onError = AccessibleOnErrorDark,
    errorContainer = AccessibleErrorContainerDark, onErrorContainer = AccessibleOnErrorContainerDark,
    outline = Color(0xFF737882), outlineVariant = Color(0xFF33363D),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF393D45), surfaceDim = Color(0xFF08090B),
    surfaceContainerLowest = Color(0xFF050607), surfaceContainerLow = Color(0xFF111215),
    surfaceContainer = Color(0xFF202227), surfaceContainerHigh = Color(0xFF2C2F36),
    surfaceContainerHighest = Color(0xFF393D45),
)

val InstrumentLight = ColorScheme(
    primary = Color(0xFF2F5FA8), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCE8FB), onPrimaryContainer = Color(0xFF0F2A52),
    inversePrimary = Color(0xFF9CC2FF),
    secondary = Color(0xFF454A53), onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE2E5EA), onSecondaryContainer = Color(0xFF15171A),
    tertiary = Color(0xFF0B6B54), onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFD3F1E7), onTertiaryContainer = Color(0xFF06382C),
    background = Color(0xFFFCFCFD), onBackground = Color(0xFF15171A),
    surface = Color(0xFFFCFCFD), onSurface = Color(0xFF15171A),
    surfaceVariant = Color(0xFFE2E5EA), onSurfaceVariant = Color(0xFF454A53),
    surfaceTint = Color(0xFF454A53),
    inverseSurface = Color(0xFF202227), inverseOnSurface = Color(0xFFF2F3F5),
    error = AccessibleErrorLight, onError = AccessibleOnErrorLight,
    errorContainer = AccessibleErrorContainerLight, onErrorContainer = AccessibleOnErrorContainerLight,
    outline = Color(0xFF767B85), outlineVariant = Color(0xFFD5D9DF),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFCFCFD), surfaceDim = Color(0xFFD8DCE2),
    surfaceContainerLowest = Color(0xFFFFFFFF), surfaceContainerLow = Color(0xFFF4F5F7),
    surfaceContainer = Color(0xFFECEEF1), surfaceContainerHigh = Color(0xFFE2E5EA),
    surfaceContainerHighest = Color(0xFFD8DCE2),
)

private val SlateLight = lightColorScheme(
    primary = Color(0xFF506682), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD3E4FF), onPrimaryContainer = Color(0xFF0A1D33),
    inversePrimary = Color(0xFFB5C9E7),
    secondary = Color(0xFF545F70), onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD8E3F8), onSecondaryContainer = Color(0xFF111C2B),
    tertiary = Color(0xFF6C5677), onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF5D9FF), onTertiaryContainer = Color(0xFF261430),
    error = AccessibleErrorLight, onError = AccessibleOnErrorLight,
    errorContainer = AccessibleErrorContainerLight, onErrorContainer = AccessibleOnErrorContainerLight,
    background = Color(0xFFF9F9FF), onBackground = Color(0xFF191C20),
    surface = Color(0xFFF9F9FF), onSurface = Color(0xFF191C20),
    surfaceVariant = Color(0xFFDFE2EB), onSurfaceVariant = Color(0xFF43474E),
    surfaceTint = Color(0xFF506682),
    inverseSurface = Color(0xFF2E3035), inverseOnSurface = Color(0xFFF0F0F7),
    outline = Color(0xFF73777F), outlineVariant = Color(0xFFC3C6CF),
    surfaceBright = Color(0xFFF9F9FF), surfaceDim = Color(0xFFD9D9E0),
    surfaceContainerLowest = Color(0xFFFFFFFF), surfaceContainerLow = Color(0xFFF3F3FA),
    surfaceContainer = Color(0xFFEDEDF4), surfaceContainerHigh = Color(0xFFE7E8EE),
    surfaceContainerHighest = Color(0xFFE2E2E9),
)

private val SlateDark = darkColorScheme(
    primary = Color(0xFFB5C9E7), onPrimary = Color(0xFF1F314A),
    primaryContainer = Color(0xFF384C66), onPrimaryContainer = Color(0xFFD3E4FF),
    inversePrimary = Color(0xFF506682),
    secondary = Color(0xFFBCC7DB), onSecondary = Color(0xFF263141),
    secondaryContainer = Color(0xFF3C4758), onSecondaryContainer = Color(0xFFD8E3F8),
    tertiary = Color(0xFFD8BDE3), onTertiary = Color(0xFF3C2947),
    tertiaryContainer = Color(0xFF533F5E), onTertiaryContainer = Color(0xFFF5D9FF),
    error = AccessibleErrorDark, onError = AccessibleOnErrorDark,
    errorContainer = AccessibleErrorContainerDark, onErrorContainer = AccessibleOnErrorContainerDark,
    background = Color(0xFF111318), onBackground = Color(0xFFE2E2E9),
    surface = Color(0xFF111318), onSurface = Color(0xFFE2E2E9),
    surfaceVariant = Color(0xFF43474E), onSurfaceVariant = Color(0xFFC3C6CF),
    surfaceTint = Color(0xFFB5C9E7),
    inverseSurface = Color(0xFFE2E2E9), inverseOnSurface = Color(0xFF2E3035),
    outline = Color(0xFF8D9199), outlineVariant = Color(0xFF43474E),
    surfaceBright = Color(0xFF37393E), surfaceDim = Color(0xFF111318),
    surfaceContainerLowest = Color(0xFF0C0E13), surfaceContainerLow = Color(0xFF191C20),
    surfaceContainer = Color(0xFF1D2024), surfaceContainerHigh = Color(0xFF282A2F),
    surfaceContainerHighest = Color(0xFF33353A),
)
