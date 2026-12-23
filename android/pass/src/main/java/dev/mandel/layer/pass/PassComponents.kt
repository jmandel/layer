package dev.mandel.layer.pass

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.TouchMin

@Composable
internal fun DialogButton(label: String, enabled: Boolean = true, onClick: () -> Unit) =
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = TouchMin)) { Text(label) }

@Composable
internal fun DangerButton(label: String, @DrawableRes icon: Int? = null, onClick: () -> Unit) = TextButton(
    onClick = onClick, modifier = Modifier.heightIn(min = TouchMin),
    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
) { IconLabel(icon, label) }

@Composable
internal fun TonalButton(label: String, @DrawableRes icon: Int? = null, onClick: () -> Unit) =
    FilledTonalButton(onClick = onClick, shape = PillShape, modifier = Modifier.heightIn(min = TouchMin)) { IconLabel(icon, label) }

@Composable
internal fun IconLabel(@DrawableRes icon: Int?, label: String) {
    if (icon != null) {
        Icon(painterResource(icon), null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
    }
    Text(label)
}

/** A centered message for an empty pane, with the one thing that helps. */
@Composable
internal fun Notice(
    @DrawableRes icon: Int, title: String, body: String, modifier: Modifier = Modifier,
    action: Pair<String, () -> Unit>? = null,
) = Column(
    modifier.fillMaxWidth().padding(24.dp),
    verticalArrangement = Arrangement.Center,
    horizontalAlignment = Alignment.CenterHorizontally,
) {
    Box(
        Modifier.size(72.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
        contentAlignment = Alignment.Center,
    ) { Icon(painterResource(icon), null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSecondaryContainer) }
    Spacer(Modifier.height(24.dp))
    Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
    Spacer(Modifier.height(8.dp))
    Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    action?.let { (label, onClick) ->
        Spacer(Modifier.height(24.dp))
        TonalButton(label, onClick = onClick)
    }
}

@Composable
internal fun TestLabel(modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Text("TEST VAULT · sample data only",
        modifier.clip(PillShape).background(scheme.tertiaryContainer).padding(horizontal = 12.dp, vertical = 4.dp),
        color = scheme.onTertiaryContainer, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
}
