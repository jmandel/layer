package dev.mandel.layer.helm

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Who has a page or a screen. The browser and the live screen say it the same way. */
internal enum class Driver(val label: String) {
    Helm("Live"), NeedsYou("Needs you"), You("You're in control");

    companion object {
        /** A handoff already lets the owner in. It stays one until they say they've taken it. */
        fun of(owner: Boolean, reason: String?) = if (!reason.isNullOrBlank()) NeedsYou else if (owner) You else Helm
    }
}

internal val Driver.color: Color
    @Composable @ReadOnlyComposable get() = when (this) {
        Driver.Helm -> MaterialTheme.colorScheme.primary
        Driver.NeedsYou -> HelmTheme.signals.attention
        Driver.You -> MaterialTheme.colorScheme.outlineVariant
    }

private val FRAME = 1.5.dp

/** Always as wide, so what's inside keeps its size as it changes hands. */
@Composable
internal fun Modifier.ownershipFrame(driver: Driver, shape: Shape): Modifier =
    border(FRAME, driver.color, shape).padding(FRAME).clip(shape)

/** What it is, and who has it. [stacked] puts the first over the second where there's little width. */
@Composable
internal fun OwnershipLabel(driver: Driver, what: String, modifier: Modifier = Modifier, stacked: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    val words = modifier.clearAndSetSemantics { contentDescription = "${driver.label}, $what" }
    val dot: @Composable () -> Unit = {
        if (driver != Driver.You) Box(Modifier.size(8.dp).background(driver.color, CircleShape))
    }
    val state = if (driver == Driver.NeedsYou) driver.color else scheme.onSurfaceVariant
    if (stacked) Column(words) {
        Text(what, style = MaterialTheme.typography.labelLarge, color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            dot()
            Text(driver.label, style = MaterialTheme.typography.bodySmall, color = state, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    } else Row(words, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        dot()
        Text(if (driver == Driver.You) driver.label else "${driver.label} · $what", style = MaterialTheme.typography.labelLarge,
            color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The one way to change hands from here. */
@Composable
internal fun OwnershipButton(driver: Driver, take: String, short: Boolean = false, onClick: () -> Unit) {
    val back = driver == Driver.You
    val label = if (!back) take else if (short) "Return" else "Return to Helm"
    Button(
        onClick, Modifier.semantics { if (back) contentDescription = "Return to Helm" },
        colors = if (back) neutralColors() else ButtonDefaults.buttonColors(),
        contentPadding = PaddingValues(horizontal = 14.dp),
    ) { Text(label, maxLines = 1) }
}

/** Why Helm stopped and is waiting. */
@Composable
internal fun OwnershipReason(reason: String, modifier: Modifier = Modifier) = Row(
    modifier.fillMaxWidth().background(HelmTheme.signals.attentionContainer).heightIn(min = 40.dp).padding(horizontal = 16.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Text(reason, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 4, overflow = TextOverflow.Ellipsis)
}
