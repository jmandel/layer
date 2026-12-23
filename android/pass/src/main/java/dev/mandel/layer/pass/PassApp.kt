package dev.mandel.layer.pass

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import dev.mandel.layer.design.LayerTheme
import dev.mandel.layer.vault.AllowDialog

@Composable
fun PassApp(act: PassHost, dark: Boolean = isSystemInDarkTheme()) {
    LayerTheme(dark) {
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(act.message) { act.message?.let { snackbar.showSnackbar(it); act.message = null } }
        LaunchedEffect(act.undo) {
            val gone = act.undo ?: return@LaunchedEffect
            val r = snackbar.showSnackbar("Deleted ${gone.path}", actionLabel = "Undo", duration = SnackbarDuration.Long)
            if (r == SnackbarResult.ActionPerformed) act.restore(gone)
            act.undo = null
        }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Scaffold(
                snackbarHost = {
                    SnackbarHost(snackbar, Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)))
                },
                contentWindowInsets = WindowInsets(0),
            ) { pad ->
                // Top and sides here, once; each pane adds the bottom (navigation bar, keyboard) itself.
                Box(
                    Modifier.padding(pad).fillMaxSize()
                        .statusBarsPadding().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
                ) { Panes(act) }
            }
            act.access.state.asking?.let { AllowDialog(act.access, it) }
        }
    }
}
