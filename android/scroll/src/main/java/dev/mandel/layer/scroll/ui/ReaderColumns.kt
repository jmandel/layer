package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.ModelPolicy
import dev.mandel.layer.scroll.ai.AiDescribeState
import dev.mandel.layer.scroll.model.ImageInsight
import dev.mandel.layer.scroll.model.MediaItem
import dev.mandel.layer.scroll.model.Post

@Composable
internal fun InterleavedReaderColumn(
    post: Post,
    stills: List<MediaItem>,
    startIndex: Int,
    pageTexts: List<String?>,
    images: ImageCache,
    insights: Map<String, ImageInsight>,
    ocrInFlight: Set<String>,
    ocrErrors: Map<String, String>,
    aiStates: Map<String, AiDescribeState>,
    layerAi: LayerAiUi,
    selectedAiProfileId: String?,
    fontStep: Int,
    onOpenZoom: (Int) -> Unit,
    onRetryOcr: (String) -> Unit,
    onTriggerAi: (url: String, allowDownload: Boolean, force: Boolean, explicitProfileId: String?) -> Unit,
    onOpenLayer: (url: String, requestAccess: Boolean) -> Unit,
    onCancelAi: (url: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val (fontSp, lineSp) = READER_FONT_SIZES[fontStep.coerceIn(0, READER_FONT_SIZES.lastIndex)]
    val scrollState = rememberScrollState()
    var targetY by remember(post.postKey, startIndex) { mutableIntStateOf(-1) }
    var scrolledToStart by remember(post.postKey, startIndex) { mutableStateOf(startIndex == 0) }
    LaunchedEffect(targetY, scrolledToStart) {
        if (!scrolledToStart && targetY >= 0) {
            scrollState.scrollTo(targetY)
            scrolledToStart = true
        }
    }

    Box(
        modifier = modifier,
        contentAlignment = Alignment.TopCenter,
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(horizontal = Space.lg, vertical = Space.md),
                verticalArrangement = Arrangement.spacedBy(Space.lg),
            ) {
                stills.forEachIndexed { idx, media ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (idx == startIndex && startIndex > 0) {
                                    Modifier.onGloballyPositioned { coords ->
                                        if (targetY < 0) targetY = coords.positionInParent().y.toInt()
                                    }
                                } else Modifier,
                            ),
                        verticalArrangement = Arrangement.spacedBy(Space.md),
                    ) {
                        if (idx > 0) {
                            HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.7f))
                        }

                        if (stills.size > 1) {
                            DisableSelection {
                                Text(
                                    text = "Image ${idx + 1} of ${stills.size}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (idx == startIndex) scheme.primary else scheme.onSurfaceVariant,
                                )
                            }
                        }

                        // 1. Crisp inline image — tap or 2-finger pinch opens full-screen pinch-zoom & drag canvas.
                        DisableSelection {
                            InlineZoomTriggerImage(
                                item = media,
                                images = images,
                                onOpenZoom = { onOpenZoom(idx) },
                            )
                        }

                        // 2. Author's ALT text (instant, if present)
                        if (!media.alt.isNullOrBlank()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(Space.xs),
                            ) {
                                DisableSelection {
                                    Text(
                                        text = "Author alt text",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = scheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    text = media.alt,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = scheme.onSurface,
                                )
                            }
                        }

                        OcrSection(
                            text = pageTexts[idx],
                            busy = media.url in ocrInFlight,
                            error = ocrErrors[media.url],
                            fontSp = fontSp,
                            lineSp = lineSp,
                            onRetry = { onRetryOcr(media.url) },
                        )

                        val cachedDesc = insights[media.url]?.aiDescription
                        val aiState = aiStates[media.url]
                        if (idx == startIndex || !cachedDesc.isNullOrBlank() || aiState != null) {
                            ExplanationCard(
                                cachedDescription = cachedDesc,
                                state = aiState,
                                layerAi = layerAi,
                                selectedAiProfileId = selectedAiProfileId,
                                onDownloadNano = { onTriggerAi(media.url, true, true, ModelPolicy.GEMINI_NANO_PROFILE_ID) },
                                onRetry = { onTriggerAi(media.url, true, true, selectedAiProfileId) },
                                onPickProfile = { pid -> onTriggerAi(media.url, false, true, pid) },
                                onOpenLayer = { requestAccess -> onOpenLayer(media.url, requestAccess) },
                                onCancel = { onCancelAi(media.url) },
                            )
                        } else {
                            DisableSelection {
                                TextButton(
                                    onClick = { onTriggerAi(media.url, false, false, null) },
                                    modifier = Modifier.heightIn(min = TouchMin),
                                ) {
                                    ScrollIcon(
                                        icon = ScrollIcons.Explain,
                                        contentDescription = null,
                                        tint = scheme.primary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(Space.xs))
                                    Text("Explain image ${idx + 1}")
                                }
                            }
                        }

                    }
                }

                Spacer(Modifier.height(Space.xl))
            }
        }
    }
}

@Composable
internal fun SplitReaderColumn(
    stills: List<MediaItem>,
    activeIndex: Int,
    pageTexts: List<String?>,
    insights: Map<String, ImageInsight>,
    ocrInFlight: Set<String>,
    ocrErrors: Map<String, String>,
    aiStates: Map<String, AiDescribeState>,
    layerAi: LayerAiUi,
    selectedAiProfileId: String?,
    fontStep: Int,
    onSelectPage: (Int) -> Unit,
    onRetryOcr: (String) -> Unit,
    onTriggerAi: (url: String, allowDownload: Boolean, force: Boolean, explicitProfileId: String?) -> Unit,
    onOpenLayer: (url: String, requestAccess: Boolean) -> Unit,
    onCancelAi: (url: String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val activeItem = stills[activeIndex.coerceIn(0, stills.lastIndex)]
    val (fontSp, lineSp) = READER_FONT_SIZES[fontStep.coerceIn(0, READER_FONT_SIZES.lastIndex)]

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter,
    ) {
        SelectionContainer {
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Space.xl, vertical = Space.lg),
                verticalArrangement = Arrangement.spacedBy(Space.lg),
            ) {
                if (stills.size > 1) {
                    DisableSelection {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(Space.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            stills.forEachIndexed { idx, _ ->
                                val selected = idx == activeIndex
                                Surface(
                                    shape = PillShape,
                                    color = if (selected) scheme.secondaryContainer else scheme.surfaceContainerHigh,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .heightIn(min = 36.dp)
                                        .clip(PillShape)
                                        .selectable(selected = selected, role = Role.Tab) { onSelectPage(idx) },
                                ) {
                                    Box(
                                        modifier = Modifier.padding(horizontal = Space.md, vertical = Space.xs),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = "Image ${idx + 1}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (selected) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (!activeItem.alt.isNullOrBlank()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(Space.xs),
                    ) {
                        DisableSelection {
                            Text(
                                text = "Author alt text",
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = activeItem.alt,
                            style = MaterialTheme.typography.bodyLarge,
                            color = scheme.onSurface,
                        )
                    }
                }

                OcrSection(
                    text = pageTexts[activeIndex.coerceIn(0, pageTexts.lastIndex)],
                    busy = activeItem.url in ocrInFlight,
                    error = ocrErrors[activeItem.url],
                    fontSp = fontSp,
                    lineSp = lineSp,
                    onRetry = { onRetryOcr(activeItem.url) },
                )

                key(activeItem.url) {
                    ExplanationCard(
                        cachedDescription = insights[activeItem.url]?.aiDescription,
                        state = aiStates[activeItem.url],
                        layerAi = layerAi,
                        selectedAiProfileId = selectedAiProfileId,
                        onDownloadNano = { onTriggerAi(activeItem.url, true, true, ModelPolicy.GEMINI_NANO_PROFILE_ID) },
                        onRetry = { onTriggerAi(activeItem.url, true, true, selectedAiProfileId) },
                        onPickProfile = { pid -> onTriggerAi(activeItem.url, false, true, pid) },
                        onOpenLayer = { requestAccess -> onOpenLayer(activeItem.url, requestAccess) },
                        onCancel = { onCancelAi(activeItem.url) },
                    )
                }

                Spacer(Modifier.height(Space.xl))
            }
        }
    }
}
