package dev.mandel.layer.pods.ui

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.withAccessibleError
import dev.mandel.layer.pods.art.ArtworkCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
fun PodsTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }.withAccessibleError(dark)
    MaterialTheme(colorScheme = scheme, content = content)
}

/** The app's one corner: rounded-25% squares for every piece of row artwork. */
val ArtShape: Shape = RoundedCornerShape(25)

/** Home tiles are bigger, so a fixed radius keeps them crisp rather than blobby. */
val TileShape: Shape = RoundedCornerShape(16.dp)

/**
 * Show/episode art from [ArtworkCache]: a memory hit draws on the first frame;
 * otherwise a letter tile (stable colour per show) fades into the art.
 */
@Composable
fun Artwork(
    url: String?, title: String, modifier: Modifier, shape: Shape = ArtShape, fallbackUrl: String? = null,
    size: Int = ArtworkCache.SIZE,
) {
    val ctx = LocalContext.current
    val cache = remember { ArtworkCache.get(ctx) }
    val first = url?.takeIf { it.isNotBlank() } ?: fallbackUrl
    // Large art starts from the row-sized copy (already in memory) and sharpens when the big one lands.
    var bmp by remember(first, fallbackUrl, size) { mutableStateOf<Bitmap?>(cache.peek(first, size) ?: if (size != ArtworkCache.SIZE) cache.peek(first) else null) }
    val hadIt = remember(first, fallbackUrl, size) { bmp != null }
    LaunchedEffect(first, fallbackUrl, size) {
        if (size != ArtworkCache.SIZE && cache.peek(first, size) == null) {
            if (bmp == null) bmp = cache.load(first) ?: if (first != fallbackUrl) cache.load(fallbackUrl) else null
            val large = cache.load(first, size) ?: if (first != fallbackUrl) cache.load(fallbackUrl, size) else null
            if (large != null) bmp = large
            return@LaunchedEffect
        }
        if (bmp == null) bmp = cache.load(first) ?: if (first != fallbackUrl) cache.load(fallbackUrl) else null
    }
    val alphaState = animateFloatAsState(if (bmp != null) 1f else 0f, tween(if (hadIt) 0 else 180), label = "art")
    Box(modifier.clip(shape)) {
        LetterTile(title, Modifier.fillMaxSize())
        bmp?.let { b ->
            val img = remember(b) { b.asImageBitmap() }
            Image(img, null, Modifier.fillMaxSize().graphicsLayer { alpha = alphaState.value }, contentScale = ContentScale.Crop)
        }
    }
}

@Composable
private fun LetterTile(title: String, modifier: Modifier) {
    val palette = listOf(
        MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer,
        MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer,
        MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer,
    )
    val clean = title.removePrefix("The ").trim()
    val (bg, fg) = palette[Math.floorMod(clean.lowercase().hashCode(), palette.size)]
    Box(modifier.background(bg).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        Text(
            clean.firstOrNull()?.uppercase() ?: "?", color = fg, fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.titleMedium, maxLines = 1,
        )
    }
}

/**
 * The 2 dp ambient hairline: under the header (refresh), on top of the player
 * deck (playback) or of the download strip (the batch). Always takes its
 * height, so nothing below it moves when activity starts or stops.
 * [fraction] null = indeterminate.
 */
@Composable
fun Hairline(active: Boolean, fraction: Float?, modifier: Modifier = Modifier, track: Color = Color.Transparent) {
    val fill = MaterialTheme.colorScheme.primary
    // Read animation values strictly inside Canvas draw scope (zero recompositions per frame).
    val shownState = animateFloatAsState((fraction ?: 0f).coerceIn(0f, 1f), tween(250), label = "hairline")
    val sweepState = if (active && fraction == null) {
        val t = rememberInfiniteTransition(label = "sweep")
        t.animateFloat(0f, 1f, infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart), label = "x")
    } else null
    Canvas(modifier.fillMaxWidth().height(2.dp)) {
        if (track != Color.Transparent) drawRect(track)
        if (!active) return@Canvas
        if (fraction != null) {
            drawRect(fill, size = Size(size.width * shownState.value, size.height))
        } else {
            val w = size.width * 0.3f
            val x = (size.width + w) * (sweepState?.value ?: 0f) - w
            drawRect(fill, topLeft = androidx.compose.ui.geometry.Offset(x, 0f), size = Size(w, size.height))
        }
    }
}

/**
 * The header: a rounded pill that is the search field. Trailing ⟳ refreshes
 * (spinning while a refresh runs); ✕ clears once something is typed.
 */
@Composable
fun PillSearch(
    query: String, count: Int, refreshing: Boolean, modifier: Modifier,
    onFocus: (Boolean) -> Unit, onRefresh: () -> Unit, onChange: (String) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    TextField(
        value = query,
        onValueChange = onChange,
        modifier = modifier.onFocusChanged { onFocus(it.isFocused) },
        placeholder = { Text(if (count > 0) "Search ${Fmt.count(count)} shows" else "Search", maxLines = 1) },
        leadingIcon = { PodsIcon(PodsIcons.Search, null) },
        trailingIcon = {
            if (query.isNotEmpty()) IconButton(onClick = { onChange("") }) { PodsIcon(PodsIcons.Clear, "Clear search") }
            else IconButton(onClick = onRefresh) {
                RefreshIcon(refreshing, if (refreshing) "Refreshing" else "Refresh shows")
            }
        },
        singleLine = true,
        shape = RoundedCornerShape(28.dp),
        colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrect = false, imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
    )
}

/**
 * Every list row has this shape (Codes): a square 48 dp art, a title over one
 * subtitle line, and a trailing slot, with a single-pass min height (no
 * IntrinsicSize double-measure). [tinted] rows are the "now" / selected cluster.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TwoLineRow(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    /** Styled stand-in for [subtitle] (For You colours the predictor's reason). */
    subtitleStyled: AnnotatedString? = null,
    tinted: Boolean = false,
    /** Open in the other half of the unfolded screen: the selected-control colour, so it never reads as multi-select. */
    active: Boolean = false,
    dim: Boolean = false,
    /** A small star before the subtitle; only a mark, never a target. */
    starred: Boolean = false,
    description: String? = null,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    leading: @Composable (Modifier) -> Unit,
    /** Full-width text under the row (episode description snippet); keeps the art/title column intact. */
    below: (@Composable () -> Unit)? = null,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Column(
        modifier.fillMaxWidth()
            .background(
                when {
                    tinted -> MaterialTheme.colorScheme.surfaceContainerHigh
                    active -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                    else -> Color.Transparent
                },
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick, onClickLabel = onClickLabel)
            .then(if (active) Modifier.semantics { selected = true } else Modifier)
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier),
    ) {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = 60.dp)
                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = if (below != null) 2.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Played rows recede as a whole (art and text); the trailing check stays at full strength.
            Box(Modifier.alpha(if (dim) DIM_ALPHA else 1f)) { leading(Modifier.size(48.dp)) }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f).alpha(if (dim) DIM_ALPHA else 1f)) {
                Text(
                    title, style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (tinted || active) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val line = subtitleStyled ?: AnnotatedString(subtitle)
                if (starred || line.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                    if (starred) {
                        PodsIcon(PodsIcons.StarFilled, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        line, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            trailing()
        }
        if (below != null) Box(Modifier.fillMaxWidth().alpha(if (dim) DIM_ALPHA else 1f).padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) { below() }
    }
}

/** How far a [TwoLineRow] recedes when `dim` (played): art, title, subtitle and snippet alike. */
private const val DIM_ALPHA = 0.55f

/**
 * The home status line: transient active progress or whole-app offline only.
 * Slides open and shut (keeping its last words while it closes) so the list below never jumps.
 */
@Composable
fun HomeStatusLine(status: HomeStatus?) {
    var last by remember { mutableStateOf(status) }
    if (status != null) last = status
    AnimatedVisibility(visible = status != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        val st = last ?: return@AnimatedVisibility
        Row(
            Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(horizontal = 16.dp)
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                st.text, style = MaterialTheme.typography.labelMedium,
                color = if (st.busy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * Centred status for an empty pane: an optional spinner, a title, a quiet
 * subtitle, and optional one-tap actions ([primary] fills the main button;
 * [secondaryAction] sits quietly underneath with a 48 dp target).
 */
@Composable
fun PaneState(
    title: String, subtitle: String, modifier: Modifier = Modifier, spinner: Boolean = false,
    action: String? = null, primary: Boolean = false, onAction: () -> Unit = {},
    secondaryAction: String? = null, onSecondary: () -> Unit = {},
) = Column(
    modifier.padding(horizontal = 32.dp, vertical = 24.dp).semantics(mergeDescendants = true) {},
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
) {
    if (spinner) {
        CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp)
        Spacer(Modifier.height(16.dp))
    }
    Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
    if (subtitle.isNotBlank()) {
        Spacer(Modifier.height(6.dp))
        Text(
            subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (action != null) {
        Spacer(Modifier.height(16.dp))
        if (primary) FilledTonalButton(onClick = onAction, modifier = Modifier.heightIn(min = 48.dp)) { Text(action) }
        else TextButton(onClick = onAction, modifier = Modifier.heightIn(min = 48.dp)) { Text(action) }
    }
    if (secondaryAction != null) {
        Spacer(Modifier.height(4.dp))
        TextButton(
            onClick = onSecondary,
            modifier = Modifier.heightIn(min = 48.dp),
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
        ) { Text(secondaryAction) }
    }
}

/** ⟳ that spins while [spinning] in graphicsLayer (zero recompositions/frame). */
@Composable
fun RefreshIcon(spinning: Boolean, description: String = if (spinning) "Refreshing" else "Refresh") {
    val angleState = if (spinning) {
        val t = rememberInfiniteTransition(label = "spin")
        t.animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "a")
    } else null
    PodsIcon(
        PodsIcons.Refresh, description, Modifier.graphicsLayer { rotationZ = angleState?.value ?: 0f },
        tint = LocalContentColor.current,
    )
}

@Composable
fun Notice(title: String, body: String, modifier: Modifier = Modifier) = Column(
    modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 24.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
) {
    Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
    if (body.isNotBlank()) {
        Spacer(Modifier.height(6.dp))
        Text(
            body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * A pull state that never rests at the threshold: releasing past the trigger always retracts
 * immediately in the background, regardless of whether [onRefresh] starts an active refresh.
 */
@OptIn(ExperimentalMaterial3Api::class)
internal class RetractingPullState(
    private val inner: PullToRefreshState,
    private val scope: CoroutineScope,
) : PullToRefreshState by inner {
    // Must not suspend: Material3's PullToRefreshModifierNode invokes onRefresh only after this returns.
    override suspend fun animateToThreshold() {
        scope.launch { inner.animateToHidden() }
    }
}

/**
 * Pull-to-refresh container honoring One Indicator Per Fact: the pull circle is tactile
 * drag-and-release feedback only; the single 2 dp hairline owns active refresh progress.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PodsPullToRefresh(
    refreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val inner = rememberPullToRefreshState()
    val scope = rememberCoroutineScope()
    val state = remember(inner, scope) { RetractingPullState(inner, scope) }
    // A refresh started while a finger is mid-drag smoothly retracts the drag indicator.
    LaunchedEffect(refreshing) { if (refreshing) inner.animateToHidden() }
    Box(
        modifier.pullToRefresh(
            isRefreshing = false, // never pass the real refresh flag: avoids pinning & end-of-refresh ghost circle
            state = state,
            enabled = !refreshing,
            onRefresh = { if (!refreshing) onRefresh() },
        ),
    ) {
        content()
        PullToRefreshDefaults.Indicator(
            state = state,
            isRefreshing = false,
            // Under a scroll-away header the circle comes out from beneath it, never behind it (§13).
            modifier = Modifier.align(Alignment.TopCenter).padding(top = LocalScrollAwayTop.current),
        )
    }
}
