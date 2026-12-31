package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TouchMin

@Composable
internal fun QuietBanner(
    text: String,
    actionLabel: String,
    gutter: Dp,
    onAction: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerLow)
            .padding(horizontal = gutter, vertical = Space.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onAction) {
            Text(actionLabel)
        }
    }
}

/** R2 "Load missed posts" marker: calm, full-width, 48 dp, fixed height in both states so nothing shifts (§3/§5). */
@Composable
internal fun GapRow(filling: Boolean, gutter: Dp, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxWidth()

            .padding(horizontal = gutter, vertical = Space.sm),
    ) {
        Surface(
            onClick = onClick,
            enabled = !filling,
            shape = PillShape,
            color = scheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = TouchMin)
                .semantics {
                    contentDescription = if (filling) "Loading missed posts" else "Load missed posts"
                },
        ) {
            Row(
                modifier = Modifier.heightIn(min = TouchMin).padding(horizontal = Space.lg),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.sm, Alignment.CenterHorizontally),
            ) {
                // Same 18 dp slot in both states: the glyph swaps for the single inline spinner (§8).
                Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                    if (filling) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                    } else {
                        ScrollIcon(
                            icon = ScrollIcons.Refresh,
                            contentDescription = null,
                            tint = scheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Text(
                    text = if (filling) "Loading missed posts…" else "Load missed posts",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (filling) scheme.onSurfaceVariant else scheme.primary,
                )
            }
        }
    }
}

@Composable
internal fun CaughtUpDivider(gutter: Dp) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()

            .padding(horizontal = gutter, vertical = Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HorizontalDivider(Modifier.weight(1f), color = scheme.outlineVariant)
        Spacer(Modifier.width(Space.md))
        ScrollIcon(ScrollIcons.Check, null, Modifier.size(18.dp), scheme.onSurfaceVariant)
        Text(
            text = "Caught up",
            style = MaterialTheme.typography.labelLarge,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(start = Space.xs, end = Space.md),
        )
        HorizontalDivider(Modifier.weight(1f), color = scheme.outlineVariant)
    }
}
