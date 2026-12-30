package dev.mandel.layer.helm

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import dev.mandel.layer.design.LayerIconButton
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.LocalLayerSignals
import dev.mandel.layer.design.SectionTitle
import dev.mandel.layer.design.TileShape

/** Shared container for cards across routines, questions, and compaction. */
@Composable
internal fun HelmCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(modifier.fillMaxWidth(), shape = TileShape, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

/** A section label that stays quieter than the titles under it. */
@Composable
internal fun HelmSectionTitle(text: String, modifier: Modifier = Modifier) =
    SectionTitle(text, modifier, MaterialTheme.colorScheme.onSurfaceVariant, HelmText.section)

/** The owner's own words, in a chat or a side chat: the last corner points at who said it. */
internal val BubbleShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp)

/** Unified section header with left title and optional right-aligned tabular summary/count. */
@Composable
internal fun SectionHeader(
    title: String,
    summary: String? = null,
    topPad: Dp = 16.dp,
    bottomPad: Dp = 4.dp,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().padding(top = topPad, bottom = bottomPad),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        HelmSectionTitle(title, Modifier.weight(1f).alignByBaseline())
        if (!summary.isNullOrBlank()) {
            Text(
                summary,
                Modifier.alignByBaseline(),
                style = MaterialTheme.typography.labelSmall.tabular,
                color = LocalLayerSignals.current.ink3,
                maxLines = 1,
            )
        }
    }
}

/** Canonical disclosure row: stable noun title, optional muted summary, rotating chevron, min 48dp touch target. */
@Composable
internal fun DisclosureRow(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
            .clickable(
                role = Role.Button,
                onClickLabel = if (expanded) "Hide $title" else "Show $title",
                onClick = onToggle,
            )
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            title,
            Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge.tabular,
            color = scheme.onSurfaceVariant,
        )
        if (!summary.isNullOrBlank()) {
            Text(
                summary,
                style = MaterialTheme.typography.labelSmall.tabular,
                color = LocalLayerSignals.current.ink3,
                maxLines = 1,
            )
        }
        Icon(
            painterResource(LayerIcons.Back),
            contentDescription = null,
            modifier = Modifier.size(18.dp).rotate(if (expanded) 90f else -90f),
            tint = scheme.onSurfaceVariant,
        )
    }
}

internal typealias MenuAction = Pair<String, () -> Unit>

@Composable
internal fun DetailBar(
    title: String, gutter: Dp, subtitle: String?, back: () -> Unit,
    actions: List<MenuAction> = emptyList(),
    destructive: List<MenuAction> = emptyList(),
    primary: (@Composable () -> Unit)? = null,
) {
    CutoutTopBar(title, gutter, subtitle, leadingIcon = LayerIcons.Back,
        leadingDescription = "Back", onLeadingClick = back, trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                primary?.invoke()
                ActionMenu(actions, destructive)
            }
        })
    HorizontalDivider()
}

@Composable
internal fun ActionMenu(actions: List<MenuAction>, destructive: List<MenuAction> = emptyList()) {
    if (actions.isEmpty() && destructive.isEmpty()) return
    val menu = remember { mutableStateOf(false) }
    Box {
        LayerIconButton(LayerIcons.More, "More options", { menu.value = true })
        DropdownMenu(menu.value, { menu.value = false }) {
            actions.forEach { (label, action) ->
                DropdownMenuItem({ Text(label) }, { menu.value = false; action() })
            }
            if (destructive.isNotEmpty()) HorizontalDivider()
            destructive.forEach { (label, action) ->
                DropdownMenuItem({ Text(label, color = MaterialTheme.colorScheme.error) },
                    { menu.value = false; action() })
            }
        }
    }
}
