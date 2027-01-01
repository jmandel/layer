package dev.mandel.layer.design

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * Unified 56–64 dp TopAppBar aligning 24 dp icons cleanly with the 16/24 dp content rails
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
    titleMaxLines: Int = 1,
    height: Dp = 64.dp,
    /** An 8 dp dot on the leading icon. Say what it means in [leadingDescription]. */
    leadingBadge: Color? = null,
    afterLeading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val startPad = if (onLeadingClick != null) (gutter - 12.dp).coerceAtLeast(4.dp) else gutter
    val endPad = if (trailing != null) (gutter - 12.dp).coerceAtLeast(4.dp) else gutter
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = height)
            .padding(start = startPad, end = endPad),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            if (onLeadingClick != null) {
                IconButton(onClick = onLeadingClick, modifier = Modifier.size(48.dp)) {
                    Box {
                        Icon(
                            painterResource(leadingIcon),
                            contentDescription = leadingDescription,
                            tint = leadingTint,
                            modifier = Modifier.size(24.dp),
                        )
                        if (leadingBadge != null) Box(
                            Modifier.align(Alignment.TopEnd).offset(3.dp, (-3).dp).size(8.dp).background(leadingBadge, CircleShape),
                        )
                    }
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
        afterLeading?.invoke()
        Column(
            Modifier
                .weight(1f)
                .padding(horizontal = if (onLeadingClick != null) 4.dp else 0.dp),
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge,
                maxLines = titleMaxLines,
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
fun SectionTitle(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    style: TextStyle = MaterialTheme.typography.labelLarge,
) = Text(
    text,
    style = style,
    color = color,
    modifier = modifier.semantics { heading() },
)

/** An icon button with the suite's 48 dp target and 24 dp glyph. */
@Composable
fun LayerIconButton(
    @DrawableRes icon: Int,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    enabled: Boolean = true,
) {
    IconButton(onClick = onClick, modifier = modifier.size(TouchMin), enabled = enabled) {
        Icon(painterResource(icon), contentDescription = description, tint = if (enabled) tint else MaterialTheme.colorScheme.outlineVariant, modifier = Modifier.size(24.dp))
    }
}

/**
 * The search field at the top of a list. While there's a query the trailing
 * slot clears it. Otherwise it holds [trailing] (usually Add). Lists filter live
 * by default. Supply [onSearch] to submit from the keyboard or magnifier.
 */
@Composable
fun PillSearch(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    onSearch: ((String) -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val keyboard = LocalSoftwareKeyboardController.current
    fun submit() {
        keyboard?.hide()
        if (query.isNotBlank()) onSearch?.invoke(query.trim())
    }
    TextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.fillMaxWidth().heightIn(min = 56.dp),
        placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = {
            if (onSearch != null && query.isNotBlank()) LayerIconButton(LayerIcons.Search, "Search", { submit() },
                tint = scheme.primary)
            else Icon(painterResource(LayerIcons.Search), contentDescription = null, modifier = Modifier.size(24.dp))
        },
        trailingIcon = if (query.isNotEmpty()) {
            { LayerIconButton(LayerIcons.Close, "Clear search", onClick = { onQueryChange("") }) }
        } else trailing,
        singleLine = true,
        shape = SearchShape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = scheme.surfaceContainerHigh,
            unfocusedContainerColor = scheme.surfaceContainerHigh,
            disabledContainerColor = scheme.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
            disabledIndicatorColor = Color.Transparent,
            focusedLeadingIconColor = scheme.onSurfaceVariant,
            unfocusedLeadingIconColor = scheme.onSurfaceVariant,
        ),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Search,
        ),
        keyboardActions = KeyboardActions(onSearch = { submit() }),
    )
}

/** The time, updated on each second boundary. For code text; [TimedHairline] keeps its own clock. */
@Composable
fun rememberSecondClock(): Long {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1000 - value % 1000)
        }
    }
    return now
}

private const val REFILL_S = 0.45f
private const val WARN_FADE_S = 0.3f

/** How full the bar is at [nowMs]: drains over [periodMs], refilling with an ease-out cubic at each new period. */
internal fun timedFraction(nowMs: Long, periodMs: Long): Float {
    val phase = (nowMs % periodMs) / 1000f
    val remaining = 1f - phase / (periodMs / 1000f)
    if (phase >= REFILL_S) return remaining
    val left = 1f - phase / REFILL_S
    return remaining * (1f - left * left * left)
}

/** 0 = the normal color, 1 = the warning color, which fades in when [warnWithinS] seconds are left. */
internal fun timedWarning(nowMs: Long, periodMs: Long, warnWithinS: Int): Float {
    if (warnWithinS <= 0) return 0f
    val leftS = (periodMs - nowMs % periodMs) / 1000f
    return ((warnWithinS - leftS) / WARN_FADE_S).coerceIn(0f, 1f)
}

/**
 * Time left in a one-time code's period. The frame clock is read only while
 * drawing, so it never recomposes. It turns to the error color once
 * [warnWithinSeconds] are left, when a code typed now may expire; 0 keeps it
 * primary throughout.
 */
@Composable
fun TimedHairline(
    modifier: Modifier = Modifier,
    periodSeconds: Int = 30,
    warnWithinSeconds: Int = 5,
) {
    val periodMs = periodSeconds.coerceAtLeast(1) * 1000L
    val clock = remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(clock) {
        while (true) withFrameMillis { clock.longValue = System.currentTimeMillis() }
    }
    // Derived, so the description changes once a second rather than every frame.
    val secondsLeft = remember(periodMs) {
        derivedStateOf { ((periodMs - clock.longValue % periodMs + 999) / 1000).toInt() }
    }
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val fill = MaterialTheme.colorScheme.primary
    val warn = MaterialTheme.colorScheme.error
    Canvas(
        modifier
            .fillMaxWidth()
            .height(3.dp)
            .semantics { contentDescription = "${secondsLeft.value} seconds until the code changes" },
    ) {
        val now = clock.longValue
        drawRect(track)
        drawRect(
            lerp(fill, warn, timedWarning(now, periodMs, warnWithinSeconds)),
            size = Size(size.width * timedFraction(now, periodMs), size.height),
        )
    }
}
