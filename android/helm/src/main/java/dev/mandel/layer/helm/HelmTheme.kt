package dev.mandel.layer.helm

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import dev.mandel.layer.design.LayerPalette
import dev.mandel.layer.design.LayerSignals
import dev.mandel.layer.design.LayerText
import dev.mandel.layer.design.LayerTheme
import dev.mandel.layer.design.LayerTypography
import dev.mandel.layer.design.LocalLayerSignals

/** Helm's fixed neutral palette. Wallpaper colors could land on amber, which here means "waiting on you". */
@Composable
fun HelmTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) =
    LayerTheme(dark = dark, palette = LayerPalette.Instrument, typography = LayerTypography, content = content)

internal object HelmTheme {
    val signals: LayerSignals
        @Composable @ReadOnlyComposable get() = LocalLayerSignals.current
}

internal typealias HelmText = LayerText
