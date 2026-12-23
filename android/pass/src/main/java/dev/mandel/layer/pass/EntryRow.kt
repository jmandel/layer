package dev.mandel.layer.pass

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.ArtShape
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.TileShape

/** A letter on a quiet tile, so the list has a steady left edge. */
@Composable
private fun Monogram(e: Entry, selected: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier.size(48.dp).clip(ArtShape).background(if (selected) scheme.surface else scheme.surfaceContainerHigh).clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        val letter = e.name.firstOrNull { it.isLetterOrDigit() }
        if (letter != null) Text(letter.uppercase(), style = MaterialTheme.typography.titleMedium, color = if (selected) scheme.onSurface else scheme.onSurfaceVariant)
        else Icon(painterResource(LayerIcons.Key), null, Modifier.size(24.dp), tint = scheme.onSurfaceVariant)
    }
}

@Composable
internal fun EntryRow(e: Entry, query: String, selected: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val tint by animateColorAsState(if (selected) scheme.secondaryContainer else Color.Transparent, tween(100), label = "selection")
    Row(
        Modifier.fillMaxWidth().clip(TileShape)
            .background(tint)
            .clickable(onClick = onClick)
            .semantics { this.selected = selected }
            .heightIn(min = 64.dp)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Monogram(e, selected)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                highlight(e.name, query, selected), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (selected) scheme.onSecondaryContainer else scheme.onSurface,
            )
            val sub = listOf(if (query.isBlank()) "" else e.folder, e.url).filter { it.isNotEmpty() }.joinToString(" · ")
            if (sub.isNotEmpty()) Text(
                highlight(sub, query, selected), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (selected) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun highlight(text: String, query: String, selected: Boolean): AnnotatedString {
    val scheme = MaterialTheme.colorScheme
    val style = SpanStyle(color = if (selected) scheme.onSecondaryContainer else scheme.primary, fontWeight = FontWeight.SemiBold)
    return buildAnnotatedString {
        append(text)
        for (range in matchRanges(text, query)) addStyle(style, range.first, range.last + 1)
    }
}
