package dev.mandel.layer.pods.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.TasteProfile
import dev.mandel.layer.pods.model.TastePayloadPreview
import dev.mandel.layer.pods.model.TasteProfileUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The next request, opened from "Preview request" ([payload] is null while loading, or when there's nothing to send). */
private class RequestPreview(val payload: TastePayloadPreview?, val loading: Boolean)

/** An Undo offered inside the sheet (a snackbar would sit under the scrim, §4). */
private data class SheetUndo(val text: String, val snapshot: TasteProfile)

/**
 * The taste profile behind For You, in plain words the user owns:
 *
 * 1. **My rules** and **Learned preferences**, editable, saved locally (works offline and
 *    without Layer).
 * 2. **Update preferences** proposes new learned text as an editable draft (Accept / Discard);
 *    the current text stays visible meanwhile. **Refresh recommendations** re-scores the picks.
 *    Both run on tap.
 * 3. **Model** is any model configured in Layer, cloud or on-device.
 * 4. Reset learned (or everything) with an Undo that restores the exact previous profile.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TasteProfileSheet(a: Actions) {
    val st by a.c.tasteProfileState.collectAsState()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    LaunchedEffect(Unit) { a.c.refreshTasteRouteInfo() }
    ModalBottomSheet(
        onDismissRequest = { a.closeOverlay(Overlay.TasteProfile) },
        sheetState = sheet,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp),
        ) { TasteContent(a, st) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TasteContent(a: Actions, st: TasteProfileUi) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val now = rememberMinute()
    val scheme = MaterialTheme.colorScheme
    val profile = st.profile
    val route = st.route

    // Drafts follow the stored profile until the user edits them; their edits are never overwritten.
    var manual by rememberSaveable { mutableStateOf(profile.manualText) }
    var learned by rememberSaveable { mutableStateOf(profile.learnedText) }
    var seen by remember { mutableStateOf(profile) }
    LaunchedEffect(profile) {
        if (manual == seen.manualText) manual = profile.manualText
        if (learned == seen.learnedText) learned = profile.learnedText
        seen = profile
    }
    val dirty = manual.trim() != profile.manualText.trim() || learned.trim() != profile.learnedText.trim()
    val bytes = Fmt.utf8Bytes(manual.trim(), learned.trim())
    val over = bytes > TasteProfile.MAX_UTF8_BYTES

    val model = st.selectedModel
    val busy = st.isGeneratingProfile || st.isRefreshingScores

    var preview by remember { mutableStateOf<RequestPreview?>(null) }
    var undo by remember { mutableStateOf<SheetUndo?>(null) }
    LaunchedEffect(undo) { if (undo != null) { delay(10_000); undo = null } }

    fun togglePreview() {
        a.tick()
        if (preview != null) { preview = null; return }
        val opened = RequestPreview(null, loading = true)
        preview = opened
        scope.launch {
            val p = withContext(Dispatchers.IO) {
                // With no profile yet there's nothing to score against; the first request is the update.
                runCatching { if (profile.isEmpty) a.c.previewTasteProfileUpdate() else a.c.previewTasteRecommendations() }.getOrNull()
            }
            // Closed or reopened while loading: this one no longer counts.
            if (preview === opened) preview = RequestPreview(p, loading = false)
        }
    }

    Text(
        "Taste profile", style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.padding(horizontal = 24.dp).semantics { heading() },
    )
    Text(
        "Plain words Pods uses to rank For You. Edit them any time.",
        style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 12.dp),
    )

    // ---- the editor (local, always works) ----
    Label("My rules")
    OutlinedTextField(
        value = manual, onValueChange = { manual = it },
        placeholder = { Text("e.g. Prefer deep technical interviews. Skip sports.") },
        minLines = 2, maxLines = 8,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    )
    Label("Learned preferences")
    OutlinedTextField(
        value = learned, onValueChange = { learned = it },
        placeholder = { Text("Filled in when you update preferences from your listening.") },
        minLines = 2, maxLines = 10,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    )
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 24.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            listOf(Fmt.tasteUpdated(profile.updatedAt, now), "${Fmt.count(bytes)} / ${Fmt.count(TasteProfile.MAX_UTF8_BYTES)} bytes").joinToString(" · "),
            style = MaterialTheme.typography.bodySmall, color = if (over) scheme.error else scheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (dirty) {
            TextButton(onClick = { manual = profile.manualText; learned = profile.learnedText }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Revert") }
            FilledTonalButton(
                enabled = !over, modifier = Modifier.heightIn(min = 48.dp),
                onClick = { a.tick(); a.c.saveTasteProfile(manual.trim(), learned.trim()) },
            ) { Text("Save") }
        }
    }

    // ---- a generated proposal, editable before it replaces anything ----
    st.proposal?.let { prop ->
        var draft by remember(prop.generatedAt) { mutableStateOf(prop.proposedLearnedText) }
        Surface(
            color = scheme.secondaryContainer.copy(alpha = 0.5f), shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
                Text("Suggested learned preferences", style = MaterialTheme.typography.titleSmall)
                Text(
                    listOfNotNull(prop.providerLabel.takeIf { it.isNotBlank() }, prop.costDescription?.takeIf { it.isNotBlank() }, "Edit before accepting")
                        .joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = draft, onValueChange = { draft = it }, minLines = 3, maxLines = 10, modifier = Modifier.fillMaxWidth().padding(end = 8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { a.tick(); a.c.discardTasteProposal() }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Discard") }
                    TextButton(
                        onClick = { a.tick(); a.c.acceptTasteProposal(draft.trim().takeIf { it != prop.proposedLearnedText.trim() }) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("Accept") }
                }
            }
        }
    }

    // ---- the model, then the two actions ----
    if (route.layerAvailable) ModelRow(
        st,
        onPick = { a.tick(); preview = null; a.c.selectTasteModel(it) },
        onOpenLayer = {
            a.tick()
            runCatching { ctx.startActivity(if (route.cloudGranted) a.c.openLayerAiSettingsIntent() else a.c.openLayerAiAccessIntent()) }
        },
    )
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FilledTonalButton(
            enabled = model != null && !busy && st.proposal == null, modifier = Modifier.heightIn(min = 48.dp),
            onClick = { a.tick(); preview = null; a.c.generateTasteUpdate() },
        ) { Text("Update preferences") }
        OutlinedButton(
            enabled = model != null && !busy && !profile.isEmpty, modifier = Modifier.heightIn(min = 48.dp),
            onClick = { a.tick(); preview = null; a.c.refreshTasteRecommendations() },
        ) { Text("Refresh recommendations") }
    }
    val statusLine = when {
        st.isGeneratingProfile -> "Reading your recent listening…"
        st.isRefreshingScores -> "Scoring your top picks…"
        !route.layerAvailable && st.lastError == null -> "Your rules shape For You right away. Automatic updates need Layer's AI on this phone."
        st.lastError != null -> Fmt.calmError(st.lastError, "That didn't work. Your profile is unchanged.")
        st.lastRefreshAt > 0L -> listOfNotNull(
            "Recommendations refreshed ${Fmt.ago(st.lastRefreshAt, now).let { if (it == "now") "just now" else it }}",
            st.scoredCount.takeIf { it > 0 }?.let { "${Fmt.count(it)} picks scored" },
        ).joinToString(" · ")
        else -> null
    }
    if (statusLine != null) Row(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) { CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp); Spacer(Modifier.width(10.dp)) }
        Text(
            statusLine, style = MaterialTheme.typography.bodySmall,
            color = if (st.lastError != null && !busy) scheme.error else scheme.onSurfaceVariant,
        )
    }
    if (model != null) {
        ToggleRow(
            "Include transcript excerpts", "Adds short passages from transcripts you have.",
            checked = st.includeTranscriptExcerpts,
        ) { on -> a.tick(); preview = null; a.c.setIncludeTranscriptExcerpts(on) }
        TextButton(
            onClick = { togglePreview() },
            modifier = Modifier.padding(start = 12.dp).heightIn(min = 48.dp),
        ) { Text(if (preview == null) "Preview request" else "Hide request") }
        preview?.let { PreviewCard(it) }
    }

    // ---- reset, with an Undo that restores the exact previous profile ----
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(
            enabled = profile.learnedText.isNotBlank(), modifier = Modifier.heightIn(min = 48.dp),
            onClick = {
                a.tick()
                val snapshot = profile
                a.c.resetLearnedTaste()
                undo = SheetUndo("Learned preferences cleared", snapshot)
            },
        ) { Text("Reset learned preferences", color = if (profile.learnedText.isNotBlank()) scheme.error else scheme.onSurfaceVariant) }
        TextButton(
            enabled = !profile.isEmpty, modifier = Modifier.heightIn(min = 48.dp),
            onClick = {
                a.tick()
                scope.launch {
                    val snapshot = withContext(Dispatchers.IO) { runCatching { a.c.resetAllTaste() }.getOrNull() } ?: profile
                    undo = SheetUndo("Taste profile cleared", snapshot)
                }
            },
        ) { Text("Reset everything", color = if (!profile.isEmpty) scheme.error else scheme.onSurfaceVariant) }
    }
    AnimatedVisibility(undo != null) {
        val u = undo
        if (u != null) Surface(
            color = scheme.inverseSurface, contentColor = scheme.inverseOnSurface, shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Row(
                Modifier.padding(start = 16.dp, end = 4.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(u.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                TextButton(
                    onClick = { a.tick(); a.c.restoreTasteProfile(u.snapshot); undo = null },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("Undo", color = scheme.inversePrimary) }
            }
        }
    }
}

@Composable
private fun Label(text: String) = Text(
    text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 6.dp).semantics { heading() },
)

@Composable
private fun ToggleRow(title: String, detail: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 56.dp)
        .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
        .padding(horizontal = 24.dp, vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.6f))
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Spacer(Modifier.width(12.dp))
    Switch(checked = checked, onCheckedChange = null, enabled = enabled)
}

/** The model in use; tap to choose another. With none to choose, it leads to Layer's AI settings. */
@Composable
private fun ModelRow(st: TasteProfileUi, onPick: (String) -> Unit, onOpenLayer: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val none = st.availableModels.isEmpty()
    val model = st.selectedModel
    val layerLink = if (st.route.cloudGranted) "Manage models in Layer" else "Allow cloud models in Layer"
    var open by remember { mutableStateOf(false) }
    fun onRow() {
        if (none) onOpenLayer() else open = true
    }
    Box(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .clickable(
                    role = if (none) Role.Button else Role.DropdownList,
                    onClickLabel = if (none) "Open Layer AI settings" else "Choose a model",
                ) { onRow() }
                .padding(horizontal = 24.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Model", style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                Text(
                    model?.label ?: if (none) "None available" else "Choose a model",
                    style = MaterialTheme.typography.bodyLarge, color = scheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val detail = model?.tag ?: if (none) layerLink else null
                if (detail != null) Text(
                    detail, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            PodsIcon(if (none) PodsIcons.ChevronRight else PodsIcons.ExpandMore, null, tint = scheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (m in st.availableModels) DropdownMenuItem(
                text = {
                    Column(Modifier.padding(vertical = 4.dp)) {
                        Text(m.label)
                        Text(m.tag, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                },
                leadingIcon = { if (m.key == model?.key) PodsIcon(PodsIcons.Check, "Selected") else Spacer(Modifier.size(24.dp)) },
                // Picking the current default by hand keeps it, even if the default later changes.
                onClick = { open = false; onPick(m.key) },
            )
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(layerLink) },
                leadingIcon = { Spacer(Modifier.size(24.dp)) },
                onClick = { open = false; onOpenLayer() },
            )
        }
    }
}

/** What the next request contains, who gets it, and its full text. Only for looking. */
@Composable
private fun PreviewCard(r: RequestPreview) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        color = scheme.surfaceContainerHigh, shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            val p = r.payload
            when {
                r.loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Preparing the request…", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                }
                p == null -> Text(
                    "Nothing to send yet. Listen to a few episodes or add a rule first.",
                    style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant,
                )
                else -> {
                    Text(p.providerLabel, style = MaterialTheme.typography.titleSmall)
                    Text(
                        listOf(
                            if (p.episodeCount == 1) "1 episode" else "${Fmt.count(p.episodeCount)} episodes",
                            "about ${Fmt.count(p.estimatedInputTokens)} tokens in, ${Fmt.count(p.estimatedOutputTokens)} out",
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        color = scheme.surfaceContainerLowest, shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
                    ) {
                        Text(
                            p.prompt, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(10.dp),
                        )
                    }
                }
            }
        }
    }
}
