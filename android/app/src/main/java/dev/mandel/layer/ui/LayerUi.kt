package dev.mandel.layer.ui

import android.os.Build
import androidx.annotation.DrawableRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

val TileShape = RoundedCornerShape(16.dp)
val PillShape = RoundedCornerShape(50)
val TwoPaneMin = 664.dp

fun screenGutter(maxWidth: Dp): Dp = if (maxWidth >= 600.dp) 24.dp else 16.dp

/** Wallpaper Material You colors on API 31+; below that, one static palette from slate blue #506682. */
@Composable
fun LayerTheme(
    dark: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val ctx = LocalContext.current
    val scheme = remember(dark, ctx) {
        when {
            Build.VERSION.SDK_INT >= 31 -> (if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)).let {
                if (dark) it.copy(
                    error = Color(0xFFFFC4B4),
                    onError = Color(0xFF4A0A06),
                    errorContainer = Color(0xFF4A1512),
                    onErrorContainer = Color(0xFFFFDAD6),
                ) else it.copy(
                    error = Color(0xFF8C1D18),
                    onError = Color(0xFFFFFFFF),
                    errorContainer = Color(0xFFFFDAD6),
                    onErrorContainer = Color(0xFF410E0B),
                )
            }
            dark -> SlateDark
            else -> SlateLight
        }
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

/**
 * Unified 64 dp TopAppBar aligning 24 dp icons cleanly with the 16/24 dp content rails
 * while keeping interactive icon buttons at 48 × 48 dp.
 */
@Composable
fun LayerTopBar(
    title: String,
    gutter: Dp,
    subtitle: String? = null,
    @DrawableRes leadingIcon: Int? = null,
    leadingDescription: String? = null,
    onLeadingClick: (() -> Unit)? = null,
    leadingTint: Color = MaterialTheme.colorScheme.onSurface,
    trailing: (@Composable () -> Unit)? = null,
) {
    val startPad = if (onLeadingClick != null) (gutter - 12.dp).coerceAtLeast(4.dp) else gutter
    val endPad = if (trailing != null) (gutter - 12.dp).coerceAtLeast(4.dp) else gutter
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(start = startPad, end = endPad),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            if (onLeadingClick != null) {
                IconButton(onClick = onLeadingClick, modifier = Modifier.size(48.dp)) {
                    Icon(
                        painterResource(leadingIcon),
                        contentDescription = leadingDescription,
                        tint = leadingTint,
                        modifier = Modifier.size(24.dp),
                    )
                }
            } else {
                Icon(
                    painterResource(leadingIcon),
                    contentDescription = leadingDescription,
                    tint = leadingTint,
                    modifier = Modifier.size(24.dp),
                )
                Spacer(Modifier.width(12.dp))
            }
        }
        androidx.compose.foundation.layout.Column(
            Modifier
                .weight(1f)
                .padding(horizontal = if (onLeadingClick != null) 4.dp else 0.dp),
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            trailing()
        }
    }
}

/** Single 2 dp reserved ambient progress hairline. Always holds its height so content never jumps. */
@Composable
fun BusyLine(busy: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(2.dp)) {
        if (busy) {
            LinearProgressIndicator(
                Modifier.fillMaxWidth().height(2.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = Color.Transparent,
            )
        }
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) = Text(
    text,
    style = MaterialTheme.typography.labelLarge,
    color = MaterialTheme.colorScheme.primary,
    modifier = modifier.semantics { heading() },
)

/** Relative timestamp copy shared across Home, Access, and Trash. */
fun formatRelativeTime(nowMs: Long, atMs: Long): String {
    if (atMs <= 0L) return "never"
    val diffMs = (nowMs - atMs).coerceAtLeast(0L)
    val mins = diffMs / 60_000L
    return when {
        mins < 1L -> "just now"
        mins < 60L -> "$mins min ago"
        mins < 48L * 60L -> "${mins / 60L} h ago"
        else -> "${mins / 60L / 24L} days ago"
    }
}

private val SlateLight = lightColorScheme(
    primary = Color(0xFF506682), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD3E4FF), onPrimaryContainer = Color(0xFF0A1D33),
    inversePrimary = Color(0xFFB5C9E7),
    secondary = Color(0xFF545F70), onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD8E3F8), onSecondaryContainer = Color(0xFF111C2B),
    tertiary = Color(0xFF6C5677), onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF5D9FF), onTertiaryContainer = Color(0xFF261430),
    error = Color(0xFF8C1D18), onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410E0B),
    background = Color(0xFFF9F9FF), onBackground = Color(0xFF191C20),
    surface = Color(0xFFF9F9FF), onSurface = Color(0xFF191C20),
    surfaceVariant = Color(0xFFDFE2EB), onSurfaceVariant = Color(0xFF43474E),
    surfaceTint = Color(0xFF506682),
    inverseSurface = Color(0xFF2E3035), inverseOnSurface = Color(0xFFF0F0F7),
    outline = Color(0xFF73777F), outlineVariant = Color(0xFFC3C6CF),
    surfaceBright = Color(0xFFF9F9FF), surfaceDim = Color(0xFFD9D9E0),
    surfaceContainerLowest = Color(0xFFFFFFFF), surfaceContainerLow = Color(0xFFF3F3FA),
    surfaceContainer = Color(0xFFEDEDF4), surfaceContainerHigh = Color(0xFFE7E8EE),
    surfaceContainerHighest = Color(0xFFE2E2E9),
)

private val SlateDark = darkColorScheme(
    primary = Color(0xFFB5C9E7), onPrimary = Color(0xFF1F314A),
    primaryContainer = Color(0xFF384C66), onPrimaryContainer = Color(0xFFD3E4FF),
    inversePrimary = Color(0xFF506682),
    secondary = Color(0xFFBCC7DB), onSecondary = Color(0xFF263141),
    secondaryContainer = Color(0xFF3C4758), onSecondaryContainer = Color(0xFFD8E3F8),
    tertiary = Color(0xFFD8BDE3), onTertiary = Color(0xFF3C2947),
    tertiaryContainer = Color(0xFF533F5E), onTertiaryContainer = Color(0xFFF5D9FF),
    error = Color(0xFFFFC4B4), onError = Color(0xFF4A0A06),
    errorContainer = Color(0xFF4A1512), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF111318), onBackground = Color(0xFFE2E2E9),
    surface = Color(0xFF111318), onSurface = Color(0xFFE2E2E9),
    surfaceVariant = Color(0xFF43474E), onSurfaceVariant = Color(0xFFC3C6CF),
    surfaceTint = Color(0xFFB5C9E7),
    inverseSurface = Color(0xFFE2E2E9), inverseOnSurface = Color(0xFF2E3035),
    outline = Color(0xFF8D9199), outlineVariant = Color(0xFF43474E),
    surfaceBright = Color(0xFF37393E), surfaceDim = Color(0xFF111318),
    surfaceContainerLowest = Color(0xFF0C0E13), surfaceContainerLow = Color(0xFF191C20),
    surfaceContainer = Color(0xFF1D2024), surfaceContainerHigh = Color(0xFF282A2F),
    surfaceContainerHighest = Color(0xFF33353A),
)
