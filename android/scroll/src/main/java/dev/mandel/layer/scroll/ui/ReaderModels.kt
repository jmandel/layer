package dev.mandel.layer.scroll.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.clickable
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.design.PillShape
import dev.mandel.layer.design.Space
import dev.mandel.layer.scroll.ModelPolicy
import dev.mandel.layer.scroll.ai.AiBackend
import dev.mandel.layer.scroll.ai.AiDescribeState
import java.util.Locale
import kotlinx.coroutines.delay

internal const val ACTION_LAYER_REQUEST_AI_ACCESS = "dev.mandel.layer.action.REQUEST_AI_ACCESS"
internal const val EXTRA_LAYER_REQUESTING_PACKAGE = "dev.mandel.layer.extra.REQUESTING_PACKAGE"

internal enum class LayerAiMode {
    /** Layer absent, not yet checked, or its inference service didn't answer: standalone Gemini Nano only. */
    STANDALONE,

    /** Layer is here but hasn't allowed Scroll to use AI yet. */
    NEEDS_APPROVAL,

    /** Scroll is allowed, but Layer has no usable model (nothing downloaded / no account connected). */
    NEEDS_MODEL,

    /** At least one Layer profile can serve Scroll right now. */
    READY,
}

@Immutable
internal data class LayerAiUi(
    val mode: LayerAiMode,
    val profiles: List<Profile>,
    val modelDownloading: Boolean,
) {
    companion object {
        fun from(caps: Capabilities?): LayerAiUi {
            if (caps == null) return LayerAiUi(LayerAiMode.STANDALONE, emptyList(), false)
            val usable = caps.profiles.filter { ModelPolicy.usable(caps, it) }
            val downloading = caps.models.any { it.provider == Provider.GEMMA && it.availability == Availability.DOWNLOADING }
            val mode = when {
                !caps.localGranted && !caps.cloudGranted -> LayerAiMode.NEEDS_APPROVAL
                usable.isEmpty() -> LayerAiMode.NEEDS_MODEL
                else -> LayerAiMode.READY
            }
            return LayerAiUi(mode, usable, downloading)
        }
    }
}

internal data class ExplanationView(
    val currentId: String?,
    val provenance: String,
    val displayText: String?,
    val status: String?,
    val canSwitch: Boolean,
    val canRegenerate: Boolean,
)

internal fun explanationView(
    state: AiDescribeState?,
    cached: String?,
    layer: LayerAiUi,
    selectedId: String?,
): ExplanationView {
    val nano = ModelPolicy.GEMINI_NANO_PROFILE_ID
    val current = state?.model?.id ?: when (state) {
        is AiDescribeState.Downloadable, is AiDescribeState.Downloading, is AiDescribeState.Unavailable -> nano
        else -> selectedId
    }
    val provenance = state?.model?.label ?: when (state) {
        is AiDescribeState.Ready -> state.routeLabel
        is AiDescribeState.Streaming -> state.routeLabel
        is AiDescribeState.Downloadable, is AiDescribeState.Downloading -> AiBackend.PROMPT.label
        else -> when {
            state == null && !cached.isNullOrBlank() -> "Saved explanation"
            current == nano -> AiBackend.PROMPT.label
            else -> layer.profiles.find { it.id == current }?.label ?: "Explanation"
        }
    }
    val text = when (state) {
        is AiDescribeState.Streaming -> state.partialText
        is AiDescribeState.Ready -> state.text
        is AiDescribeState.Checking, is AiDescribeState.Downloading -> null
        else -> cached
    }?.takeIf { it.isNotBlank() }
    val status = when (state) {
        is AiDescribeState.Checking -> state.label
        is AiDescribeState.Streaming -> "Streaming…"
        else -> null
    }
    return ExplanationView(
        current, provenance, text, status,
        canSwitch = layer.mode != LayerAiMode.STANDALONE || layer.profiles.isNotEmpty(),
        canRegenerate = text != null && state?.active != true,
    )
}

/** OCR failures surface ML Kit / decoder exception text; map them to calm copy (§6). */
internal fun friendlyOcrError(raw: String): String {
    val m = raw.lowercase(Locale.ROOT)
    return when {
        "load image" in m || "decode" in m -> "Couldn't load this image to read its text."
        "unavailable" in m || "download" in m || "module" in m -> "Text recognition isn't ready on this phone yet. Try again in a moment."
        else -> "Couldn't read the text in this image."
    }
}

/** Never show raw exception / HTTP / JSON strings (§6); keep the service's plain-English messages. */
internal fun friendlyAiError(raw: String): String {
    val m = raw.lowercase(Locale.ROOT)
    val technical = raw.isBlank() || listOf(
        "exception", "http", "{", "java.", "kotlin.", "status code", "errno", "stack", "null",
    ).any { it in m }
    return when {
        "429" in m || "rate limit" in m || "quota" in m || "usage limit" in m ->
            "The provider's usage limit was reached. Try again later or switch models."
        "unable to resolve" in m || "failed to connect" in m || "timeout" in m || "timed out" in m || "network" in m ->
            "Couldn't reach the model. Check your connection and try again."
        technical -> "Couldn't explain this image. Try again or switch models."
        else -> raw.replace(" → AI & Models", "").trim()
    }
}

internal fun layerActionLabel(layerAi: LayerAiUi): String = when (layerAi.mode) {
    LayerAiMode.NEEDS_APPROVAL -> "Allow in Layer"
    LayerAiMode.NEEDS_MODEL -> if (layerAi.modelDownloading) "Check Layer" else "Set up in Layer"
    else -> "Open Layer"
}

@Composable
internal fun NanoDownloadProgress(state: AiDescribeState.Downloading) {
    val scheme = MaterialTheme.colorScheme
    var nowMs by remember(state.startedAtMs) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.startedAtMs) {
        while (true) {
            delay(1000L)
            nowMs = System.currentTimeMillis()
        }
    }
    val elapsedSec = ((nowMs - state.startedAtMs) / 1000L).coerceAtLeast(0L)
    val stalledSec = ((nowMs - state.lastProgressAtMs) / 1000L).coerceAtLeast(0L)
    val tnum = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")

    Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
        when {
            state.totalBytes > 0L -> {
                val pct = (state.bytesDownloaded.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                val stall = if (stalledSec >= 15L && state.bytesDownloaded < state.totalBytes) " · waiting (${stalledSec}s)" else ""
                Text(
                    text = "Downloading Gemini Nano · ${formatBytes(state.bytesDownloaded)} / " +
                        "${formatBytes(state.totalBytes)} · ${(pct * 100f).toInt()}%$stall",
                    style = tnum,
                    color = scheme.onSurfaceVariant,
                )
                LinearProgressIndicator(
                    progress = { pct },
                    trackColor = scheme.surfaceContainerHighest,
                    drawStopIndicator = {},
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(PillShape),
                )
            }
            state.bytesDownloaded > 0L -> {
                val stall = if (stalledSec >= 15L) " · waiting (${stalledSec}s)" else ""
                Text(
                    text = "Downloading Gemini Nano · ${formatBytes(state.bytesDownloaded)} downloaded$stall",
                    style = tnum,
                    color = scheme.onSurfaceVariant,
                )
            }
            else -> {
                Text(
                    text = if (elapsedSec >= 8L) {
                        "Queued in Android AICore (${elapsedSec}s). It may wait for Wi-Fi, charging or free storage."
                    } else {
                        "Asking Android AICore to start the download (${elapsedSec}s)…"
                    },
                    style = tnum,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
        // Cancel lives in the card header as the single Stop control for every in-flight state (§4, A6).
    }
}

/** 36 dp pill inside a 48 dp touch target (§5). */
@Composable
internal fun ModelPickChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    accent: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = 36.dp)
            .clip(PillShape)
            .background(if (selected) scheme.secondaryContainer else scheme.surfaceContainerLowest)
            // Re-selecting the current model is an action too (regenerate or start download).
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { if (selected) stateDescription = "Current model" }
            .padding(horizontal = Space.md),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = when {
                selected -> scheme.onSecondaryContainer
                accent -> scheme.primary
                else -> scheme.onSurface
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun formatBytes(bytes: Long): String {
    if (bytes < 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= 10 * mb -> String.format(Locale.US, "%.0f MB", bytes / mb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}
