package dev.mandel.layer.design

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/** Wallpaper Material You colors on API 31+; below that, one static palette from slate blue #506682. */
@Composable
fun LayerTheme(
    dark: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val ctx = LocalContext.current
    val scheme = remember(dark, ctx) {
        when {
            Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
            dark -> SlateDark
            else -> SlateLight
        }
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

private val SlateLight = lightColorScheme(
    primary = Color(0xFF506682), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD3E4FF), onPrimaryContainer = Color(0xFF0A1D33),
    inversePrimary = Color(0xFFB5C9E7),
    secondary = Color(0xFF545F70), onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD8E3F8), onSecondaryContainer = Color(0xFF111C2B),
    tertiary = Color(0xFF6C5677), onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF5D9FF), onTertiaryContainer = Color(0xFF261430),
    error = Color(0xFFBA1A1A), onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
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
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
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
