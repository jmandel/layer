package dev.mandel.layer.helm

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.TileShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The one result an answer is about, by what it is: a page to look at, then a document, then a picture, then data.
 * It goes by what's known without reading the files, so the cards don't change places once they've been read.
 */
internal fun primaryDeliverable(files: List<Attached>): Attached? = files.minByOrNull {
    when {
        it.isHtml -> 0
        fileType(it) in DOCUMENTS -> 1
        isRasterImageMime(it.mime) -> 2
        else -> 3
    }
}

private val DOCUMENTS = setOf("PDF", "DOCX", "DOC", "PPTX", "PPT", "XLSX", "XLS", "MD")

/** What kind of file it is in a few letters, or null when nothing tells. Its own extension says more than a general type. */
internal fun fileType(file: Attached, mime: String = file.mime): String? {
    val own = file.name.substringAfterLast('.', "").takeIf { mime.startsWith("text/plain") && it.length in 1..5 && it.all(Char::isLetterOrDigit) }
    return own?.uppercase() ?: fileBadge(file, mime).takeUnless { it == "FILE" }
}

/** What an answer made: its main result by itself, and the others together under it. */
@Composable
internal fun DeliverableCards(files: List<Attached>, open: (Attached, Viewing?) -> Unit) {
    val chats = LocalContext.current.agent.chats
    val mimes = remember(files) { mutableStateMapOf<String, String>() }
    val previews = remember(files) { mutableStateMapOf<String, ImageBitmap>() }
    val spots = remember(files) { mutableMapOf<String, Rect>() }
    fun mimeOf(file: Attached): String = mimes[file.id] ?: file.mime
    fun view(file: Attached) {
        val images = files.filter { isRasterImageMime(mimeOf(it)) }
        val index = images.indexOfFirst { it.id == file.id }
        open(file, if (index < 0) null else Viewing(images.map { f ->
            Shot(f.displayTitle, chats.attachment(f.id), preview = previews[f.id], at = { spots[f.id] ?: Rect.Zero })
        }, index))
    }
    for (file in files) key(file.id) {
        LaunchedEffect(file.id, file.mime) {
            val disk = chats.attachment(file.id)
            val resolved = withContext(Dispatchers.IO) { resolvedMime(file, disk) }
            mimes[file.id] = resolved
            if (isRasterImageMime(resolved) && file.id !in previews) {
                withContext(Dispatchers.IO) { DisplayPictures.read(disk, 960) }?.let { previews[file.id] = it }
            }
        }
    }
    val primary = remember(files) { primaryDeliverable(files) } ?: return
    val others = files.filter { it.id != primary.id }
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Surface({ view(primary) }, Modifier.fillMaxWidth(), shape = TileShape, color = scheme.surfaceContainer) {
            Column(Modifier.fillMaxWidth()) {
                val preview = previews[primary.id]
                if (preview != null) Image(
                    preview, primary.displayTitle,
                    Modifier.fillMaxWidth().heightIn(max = 260.dp).background(scheme.surfaceContainerLowest)
                        .onGloballyPositioned { spots[primary.id] = it.spot() },
                    contentScale = ContentScale.Fit,
                )
                FileLine(primary, mimeOf(primary), MaterialTheme.typography.titleMedium, 2, if (preview != null) null else ({ TypeTile(fileType(primary, mimeOf(primary))) }))
            }
        }
        if (others.isNotEmpty()) Surface(Modifier.fillMaxWidth(), shape = TileShape, color = scheme.surfaceContainer) {
            Column {
                others.forEachIndexed { i, file ->
                    key(file.id) {
                        if (i > 0) HorizontalDivider(Modifier.padding(start = 64.dp), color = scheme.outlineVariant)
                        Box(Modifier.clickable { view(file) }) {
                            FileLine(file, mimeOf(file), MaterialTheme.typography.titleSmall, 1) {
                                val picture = previews[file.id]
                                if (picture == null) TypeTile(fileType(file, mimeOf(file)))
                                else Image(picture, null, Modifier.size(40.dp).onGloballyPositioned { spots[file.id] = it.spot() }.clip(TypeShape), contentScale = ContentScale.Crop)
                            }
                        }
                    }
                }
            }
        }
    }
}

private val TypeShape = RoundedCornerShape(10.dp)

/** The words beside it say the same. */
@Composable
private fun TypeTile(type: String?) {
    val scheme = MaterialTheme.colorScheme
    Box(Modifier.size(40.dp).background(scheme.surfaceContainerHigh, TypeShape).clearAndSetSemantics {}, Alignment.Center) {
        if (type == null) Icon(painterResource(R.drawable.ic_helm_file), null, Modifier.size(20.dp), tint = scheme.onSurfaceVariant)
        else Text(type, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun FileLine(file: Attached, mime: String, style: TextStyle, lines: Int, lead: (@Composable () -> Unit)?) {
    val context = LocalContext.current
    val chats = context.agent.chats
    val name = ensureExtension(file.name, mime)
    val meta = listOfNotNull(fileType(file, mime), Attached.sizeText(file.size),
        name.takeIf { file.title.isNotBlank() && !it.equals(file.displayTitle, ignoreCase = true) }).joinToString(" · ")
    var menu by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        lead?.invoke()
        Column(Modifier.weight(1f)) {
            Text(file.displayTitle, style = style, maxLines = lines, overflow = TextOverflow.Ellipsis)
            Text(meta, style = MaterialTheme.typography.bodySmall.tabular, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box {
            LayerIconButton(LayerIcons.More, "Actions for ${file.displayTitle}", onClick = { menu = true })
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text("Open with…") }, { menu = false; openExternalFile(context, chats, file) })
                DropdownMenuItem({ Text("Share") }, { menu = false; shareFile(context, chats, file) })
                DropdownMenuItem({ Text("Save to Downloads") }, { menu = false; saveToDownloads(context, chats, file, mime) })
            }
        }
    }
}
