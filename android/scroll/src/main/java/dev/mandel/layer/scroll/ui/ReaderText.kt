package dev.mandel.layer.scroll.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.ai.OcrReflow
import dev.mandel.layer.scroll.model.ImageInsight
import dev.mandel.layer.scroll.model.MediaItem

@Composable
internal fun OcrSection(
    text: String?,
    busy: Boolean,
    error: String?,
    fontSp: Int,
    lineSp: Int,
    onRetry: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    when {
        !text.isNullOrBlank() -> {
            val paragraphs = remember(text) {
                text.split(Regex("""\n{2,}""")).map { it.trim() }.filter { it.isNotEmpty() }
            }
            Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
                DisableSelection {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ScrollIcon(ScrollIcons.Read, null, Modifier.size(20.dp), scheme.primary)
                        Spacer(Modifier.width(Space.sm))
                        Text("Text in image", style = MaterialTheme.typography.labelLarge, color = scheme.primary)
                    }
                }
                for (para in paragraphs) {
                    Text(
                        text = para,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = fontSp.sp,
                            lineHeight = lineSp.sp,
                        ),
                        color = scheme.onSurface,
                    )
                }
            }
        }
        busy -> {
            DisableSelection {
                Text(
                    text = "Reading text…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
        error != null -> {
            DisableSelection {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                ) {
                    Text(
                        text = friendlyOcrError(error),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onRetry, modifier = Modifier.heightIn(min = TouchMin)) {
                        Text("Retry")
                    }
                }
            }
        }
        text != null -> {
            DisableSelection {
                Text(
                    text = "No readable text detected in this image.",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
    }
}

internal fun buildCopyableText(
    stills: List<MediaItem>,
    insights: Map<String, ImageInsight>,
): String {
    val parts = ArrayList<String>()
    var prevOcr: String? = null
    stills.forEachIndexed { idx, media ->
        val ins = insights[media.url]
        val ocr = ins?.ocrText?.trim().orEmpty()
        val deduped = if (ocr.isNotEmpty()) {
            prevOcr?.let { OcrReflow.dedupePageOverlap(it, ocr) } ?: ocr
        } else ocr
        if (ocr.isNotEmpty()) prevOcr = ocr

        if (deduped.isNotEmpty()) {
            if (stills.size > 1) parts += "— Image ${idx + 1} —\n$deduped"
            else parts += deduped
        } else {
            val ai = ins?.aiDescription
            if (!ai.isNullOrBlank()) parts += ai
        }
    }
    return parts.joinToString("\n\n").trim()
}

internal fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("Scroll image text", text))
}
