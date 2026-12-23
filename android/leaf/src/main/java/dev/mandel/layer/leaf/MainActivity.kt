@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf

import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.fragment.app.FragmentActivity
import dev.mandel.layer.design.LayerTheme
import dev.mandel.layer.design.TwoPaneMin
import dev.mandel.layer.leaf.reader.*
import kotlinx.coroutines.*
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.preferences.ColumnCount
import java.io.File

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // Readium navigator constructors need a live publication. Reopen rather than restore fragments.
        super.onCreate(null)
        setContent {
            LayerTheme {
                val scope = rememberCoroutineScope()
                var reader by remember { mutableStateOf<Reader?>(null) }
                var status by remember { mutableStateOf("Open EPUB or PDF") }
                val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) scope.launch {
                        status = "Opening…"
                        reader = runCatching {
                            withContext(Dispatchers.IO) {
                                val file = File(cacheDir, "preview")
                                contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use(input::copyTo) }
                                Books(applicationContext).open(file).reader()
                            }
                        }.getOrNull()
                        status = "Couldn’t open this book. Try another"
                    }
                }
                Surface(Modifier.fillMaxSize()) {
                    BoxWithConstraints {
                        val paired = maxWidth >= TwoPaneMin
                        val r = reader
                        if (r == null) {
                            Button({ picker.launch(arrayOf("application/pdf", "application/epub+zip")) }) { Text(status) }
                        } else {
                            r.PageHost(this@MainActivity, PdfLayout(paired),
                                EpubPreferences(columnCount = if (paired) ColumnCount.TWO else ColumnCount.ONE), Modifier.fillMaxSize())
                        }
                    }
                }
            }
        }
    }
}
