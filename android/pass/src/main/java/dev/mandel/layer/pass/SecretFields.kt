package dev.mandel.layer.pass

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.LayerIcons
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.TimedHairline
import dev.mandel.layer.design.rememberSecondClock

/** One labelled value in an entry, with its actions on the right. */
@Composable
internal fun Field(gutter: Dp, label: String, actions: @Composable RowScope.() -> Unit = {}, value: @Composable () -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = gutter, end = gutter - 12.dp, top = 8.dp, bottom = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(4.dp))
        value()
    }
    Spacer(Modifier.width(8.dp))
    actions()
}

@Composable
internal fun Secret(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium)

/** The current one-time code over the time it has left, as in Codes; the next code shows in the last 5 s. */
@Composable
internal fun OtpField(gutter: Dp, act: PassHost, p: Totp.Params) {
    val scale = LocalDensity.current.fontScale
    val damp = minOf(scale, 1.3f) / scale
    val now = rememberSecondClock()
    val step = now / 1000 / p.period
    val code = remember(p, step) { Totp.code(p, now) }
    val next = remember(p, step) { Totp.code(p, now + p.period * 1000L) }
    val left = Totp.remaining(p, now)
    Field(gutter, "One-time code", actions = {
        LayerIconButton(LayerIcons.Copy, "Copy code", onClick = { act.copy("code", code) })
    }) {
        Column(Modifier.semantics(mergeDescendants = true) {}) {
            Text(
                formatCode(code), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium,
                fontSize = (22f * damp).sp, lineHeight = (25f * damp).sp, letterSpacing = (-0.5).sp, maxLines = 1, softWrap = false,
                modifier = Modifier.semantics { contentDescription = "Code ${code.toList().joinToString(" ")}" },
            )
            TimedHairline(Modifier.padding(vertical = 4.dp).widthIn(max = 200.dp).clip(PillShape), periodSeconds = p.period)
            // Reserved line, so the block never changes height when the next code appears.
            Text(
                "next " + formatCode(next), fontFamily = FontFamily.Monospace, fontSize = (12f * damp).sp, lineHeight = (14f * damp).sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, softWrap = false,
                modifier = Modifier.alpha(if (left <= 5) 1f else 0f).clearAndSetSemantics {},
            )
        }
    }
}

/** "123 456" / "1234 5678": split in the middle (thin space), as in Codes. */
internal fun formatCode(c: String): String = if (c.length < 6) c else c.substring(0, c.length / 2) + "\u2009" + c.substring(c.length / 2)
