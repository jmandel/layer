package dev.mandel.layer.helm

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Hues that none of Helm's signals has: they'd say an agent failed, runs or waits. */
private val HUES = listOf(60f, 85f, 115f, 190f, 245f, 270f, 295f, 325f)

/** Two letters, since many names start with the same one. */
internal fun monogram(name: String): String = name.filter(Char::isLetterOrDigit).take(2).lowercase().replaceFirstChar(Char::uppercase).ifEmpty { "?" }

/** The same for a name in every chat and on every start. */
internal fun agentHue(name: String): Float = HUES[Math.floorMod(name.lowercase().fold(7) { h, c -> h * 31 + c.code }, HUES.size)]

internal data class AgentTint(val fill: Color, val ink: Color)

internal fun agentTint(name: String, dark: Boolean): AgentTint = agentHue(name).let { hue ->
    if (dark) AgentTint(Color.hsl(hue, .35f, .24f), Color.hsl(hue, .6f, .85f))
    else AgentTint(Color.hsl(hue, .5f, .87f), Color.hsl(hue, .6f, .22f))
}

/** Tells the agents of a swarm apart. Only this has the tint. The name is beside it, so it says nothing itself. */
@Composable
internal fun AgentAvatar(name: String, modifier: Modifier = Modifier) {
    val tint = agentTint(name, isSystemInDarkTheme())
    Box(modifier.size(24.dp).background(tint.fill, CircleShape).clearAndSetSemantics {}, Alignment.Center) {
        Text(monogram(name), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = tint.ink)
    }
}
