package dev.mandel.layer.remote

import androidx.compose.runtime.Composable
import dev.mandel.layer.ui.LayerTheme

/** Delegates to the unified [LayerTheme] so all Layer screens share one palette. */
@Composable
fun RemoteDoorTheme(dark: Boolean, content: @Composable () -> Unit) {
    LayerTheme(dark = dark, content = content)
}
