package dev.mandel.layer.scroll.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.mandel.layer.design.BusyLine
import dev.mandel.layer.design.LayerIconButton
import dev.mandel.layer.design.Space
import dev.mandel.layer.design.TileShape
import dev.mandel.layer.design.TouchMin
import dev.mandel.layer.scroll.ModelPolicy
import dev.mandel.layer.scroll.ai.AiBackend
import dev.mandel.layer.scroll.ai.AiDescribeState

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExplanationCard(
    cachedDescription: String?,
    state: AiDescribeState?,
    layerAi: LayerAiUi,
    selectedAiProfileId: String?,
    onGenerate: (profileId: String?, allowDownload: Boolean) -> Unit,
    onOpenLayer: (requestAccess: Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    val layerOffered = layerAi.mode != LayerAiMode.STANDALONE
    // Standalone and Gemini Nano unsupported: stay completely quiet (§11).
    if (cachedDescription.isNullOrBlank() && state is AiDescribeState.Unavailable && !layerOffered) return

    val scheme = MaterialTheme.colorScheme
    var pickerOpen by remember { mutableStateOf(false) }
    val nanoId = ModelPolicy.GEMINI_NANO_PROFILE_ID
    val view = explanationView(state, cachedDescription, layerAi, selectedAiProfileId)
    val (currentId, provenance, displayText, status, canSwitch) = view
    val requestAccess = layerAi.mode == LayerAiMode.NEEDS_APPROVAL
    val aiActive = state?.active == true
    var stoppedByUser by remember { mutableStateOf(false) }
    LaunchedEffect(aiActive) { if (aiActive) stoppedByUser = false }
    val stop: () -> Unit = {
        stoppedByUser = true
        pickerOpen = false
        onCancel()
    }
    fun generate(id: String?) {
        stoppedByUser = false
        pickerOpen = false
        onGenerate(id, id == nanoId && state is AiDescribeState.Downloadable)
    }
    val restart: () -> Unit = { generate(currentId) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(TileShape)
            .background(scheme.surfaceContainerHigh)
            .padding(start = Space.md, end = Space.xs, top = Space.xs, bottom = Space.md),
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        DisableSelection {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = TouchMin),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ScrollIcon(
                    icon = ScrollIcons.Explain,
                    contentDescription = null,
                    tint = scheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(Space.sm))
                Text(
                    text = buildAnnotatedString {
                        val name = provenance.substringBefore(" · ")
                        val rest = provenance.substringAfter(" · ", missingDelimiterValue = "")
                        withStyle(SpanStyle(color = scheme.onSurface, fontWeight = FontWeight.Medium)) { append(name) }
                        if (rest.isNotEmpty()) {
                            withStyle(SpanStyle(color = scheme.onSurfaceVariant)) { append("\n$rest") }
                        }
                    },
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { contentDescription = "Explained by $provenance" },
                )
                if (view.canRegenerate) {
                    LayerIconButton(
                        icon = ScrollIcons.Refresh,
                        description = "Regenerate explanation",
                        tint = scheme.onSurfaceVariant,
                        onClick = restart,
                    )
                }
                if (canSwitch) {
                    TextButton(
                        onClick = { pickerOpen = !pickerOpen },
                        modifier = Modifier.heightIn(min = TouchMin),
                    ) {
                        Text(if (pickerOpen) "Done" else "Switch")
                    }
                }
                if (aiActive) {
                    TextButton(
                        onClick = stop,
                        modifier = Modifier
                            .heightIn(min = TouchMin)
                            .semantics { contentDescription = "Stop explaining this image" },
                    ) {
                        Text("Stop")
                    }
                }
            }

            AnimatedVisibility(
                visible = pickerOpen && canSwitch,
                enter = expandVertically(tween(180)) + fadeIn(tween(120)),
                exit = shrinkVertically(tween(180)) + fadeOut(tween(120)),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                    modifier = Modifier.padding(end = Space.sm),
                ) {
                    for (prof in layerAi.profiles) {
                        ModelPickChip(
                            label = prof.label,
                            selected = currentId == prof.id,
                            onClick = { generate(prof.id) },
                        )
                    }
                    ModelPickChip(
                        label = AiBackend.PROMPT.label,
                        selected = currentId == nanoId,
                        onClick = { generate(nanoId) },
                    )
                    if (layerOffered) {
                        ModelPickChip(
                            label = when (layerAi.mode) {
                                LayerAiMode.NEEDS_APPROVAL -> "Use Layer AI…"
                                LayerAiMode.NEEDS_MODEL -> if (layerAi.modelDownloading) "Gemma 4 downloading in Layer…" else "Get models in Layer…"
                                else -> "More in Layer…"
                            },
                            selected = false,
                            accent = true,
                            onClick = {
                                pickerOpen = false
                                onOpenLayer(requestAccess)
                            },
                        )
                    }
                }
            }
        }

        Column(
            modifier = Modifier.padding(end = Space.sm),
            verticalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            if (status != null) DisableSelection {
                Text(status, style = MaterialTheme.typography.labelMedium, color = scheme.primary)
                BusyLine(busy = true)
            }
            when {
                state is AiDescribeState.Checking || state is AiDescribeState.Streaming -> Unit

                state is AiDescribeState.Downloadable -> DisableSelection {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        Text(
                            text = "Explain charts, diagrams and photos privately with Gemini Nano. " +
                                "Android downloads it once and keeps it on this phone.",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                            FilledTonalButton(onClick = { generate(nanoId) }, modifier = Modifier.heightIn(min = TouchMin)) {
                                Text("Download Gemini Nano")
                            }
                            if (layerAi.mode == LayerAiMode.NEEDS_APPROVAL || layerAi.mode == LayerAiMode.NEEDS_MODEL) {
                                TextButton(onClick = { onOpenLayer(requestAccess) }, modifier = Modifier.heightIn(min = TouchMin)) {
                                    Text(if (requestAccess) "Use Layer AI" else layerActionLabel(layerAi))
                                }
                            }
                        }
                    }
                }

                state is AiDescribeState.Downloading -> DisableSelection {
                    NanoDownloadProgress(state = state)
                    if (state.totalBytes <= 0L) BusyLine(busy = true)
                }

                state is AiDescribeState.Error -> DisableSelection {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        Text(
                            text = friendlyAiError(state.message),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.error,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                            if (state.openLayerSettings && layerOffered) {
                                FilledTonalButton(onClick = { onOpenLayer(requestAccess) }, modifier = Modifier.heightIn(min = TouchMin)) {
                                    Text(layerActionLabel(layerAi))
                                }
                            }
                            if (displayText == null) TextButton(onClick = restart, modifier = Modifier.heightIn(min = TouchMin)) { Text("Try again") }
                            if (currentId != nanoId) {
                                TextButton(onClick = { generate(nanoId) }, modifier = Modifier.heightIn(min = TouchMin)) {
                                    Text("Use Gemini Nano")
                                }
                            }
                        }
                    }
                }

                state is AiDescribeState.Unavailable -> DisableSelection {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        Text(
                            text = when (layerAi.mode) {
                                LayerAiMode.NEEDS_APPROVAL ->
                                    "Gemini Nano isn't available on this phone. Allow Scroll to use Layer AI to explain images."
                                LayerAiMode.NEEDS_MODEL ->
                                    if (layerAi.modelDownloading) "Gemma 4 is still downloading in Layer. Scroll will use it when it's ready."
                                    else "Gemini Nano isn't available on this phone. Download a model in Layer to explain images."
                                else -> "Gemini Nano isn't available on this phone. Switch to another model."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                        if (layerAi.mode == LayerAiMode.NEEDS_APPROVAL || layerAi.mode == LayerAiMode.NEEDS_MODEL) {
                            FilledTonalButton(onClick = { onOpenLayer(requestAccess) }, modifier = Modifier.heightIn(min = TouchMin)) {
                                Text(layerActionLabel(layerAi))
                            }
                        }
                    }
                }

                state == null && stoppedByUser && displayText == null -> DisableSelection {
                    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                        Text(
                            text = "Stopped.",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                        TextButton(onClick = restart, modifier = Modifier.heightIn(min = TouchMin)) {
                            Text("Explain again")
                        }
                    }
                }

                state == null && displayText == null -> DisableSelection {
                    Text(
                        text = "Analyzing image…",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            }
            if (displayText != null) {
                if (state != null && state !is AiDescribeState.Ready && state !is AiDescribeState.Streaming) {
                    Text("Saved explanation", style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                }
                Text(
                    text = displayText,
                    style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 22.sp),
                    color = scheme.onSurface,
                )
            }
        }
    }
}
