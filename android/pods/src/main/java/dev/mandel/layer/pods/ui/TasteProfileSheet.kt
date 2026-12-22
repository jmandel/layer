package dev.mandel.layer.pods.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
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
import androidx.compose.ui.unit.dp
import dev.mandel.layer.pods.model.TasteProfile
import dev.mandel.layer.pods.model.TastePayloadPreview
import dev.mandel.layer.pods.model.TastePreviewKind
import dev.mandel.layer.pods.model.TasteProfileUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A request waiting for the user's go-ahead, with its exact payload (null while it's being built). */
private data class Consent(val kind: TastePreviewKind, val preview: TastePayloadPreview?, val loading: Boolean, val needsApproval: Boolean)

/** An Undo offered inside the sheet (a snackbar would sit under the scrim, §4). */
private data class SheetUndo(val text: String, val snapshot: TasteProfile)

/**
 * The taste profile behind For You, in plain words the user owns:
 *
 * 1. **My rules** and **Learned preferences**, editable, saved locally (works offline and
 *    without Layer).
 * 2. **Update preferences** proposes new learned text as an editable draft (Accept / Discard);
 *    the current text stays visible meanwhile. **Refresh recommendations** re-scores the picks.
 * 3. Cloud use is opt-in: before the first request to a provider/model the exact payload is
 *    shown and must be approved. On-device runs (local Gemma) need no approval.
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

    val localOk = route.localAvailable && route.localGranted
    val cloudUsable = st.cloudEnabled && route.cloudAvailable && route.cloudGranted
    var preferLocal by rememberSaveable { mutableStateOf(true) }
    val useLocal = when {
        localOk && cloudUsable -> preferLocal
        else -> localOk
    }
    val canRun = localOk || cloudUsable
    val busy = st.isGeneratingProfile || st.isRefreshingScores

    var consent by remember { mutableStateOf<Consent?>(null) }
    var undo by remember { mutableStateOf<SheetUndo?>(null) }
    LaunchedEffect(undo) { if (undo != null) { delay(10_000); undo = null } }

    fun exec(kind: TastePreviewKind, local: Boolean) {
        a.tick()
        if (kind == TastePreviewKind.PROFILE_UPDATE) a.c.generateTasteUpdate(useLocalOnly = local)
        else a.c.refreshTasteRecommendations(useLocalOnly = local)
    }
    fun preview(kind: TastePreviewKind, forceShow: Boolean) {
        a.tick()
        scope.launch {
            val approved = useLocal || withContext(Dispatchers.IO) { a.c.isCurrentCloudRouteApproved() }
            if (approved && !forceShow) { exec(kind, useLocal); return@launch }
            consent = Consent(kind, null, loading = true, needsApproval = !approved)
            val p = withContext(Dispatchers.IO) {
                runCatching {
                    if (kind == TastePreviewKind.PROFILE_UPDATE) a.c.previewTasteProfileUpdate(useLocal) else a.c.previewTasteRecommendations(useLocal)
                }.getOrNull()
            }
            consent = Consent(kind, p, loading = false, needsApproval = !approved)
        }
    }
    fun openLayerAi() { runCatching { ctx.startActivity(a.c.openLayerAiSettingsIntent()) } }

    Text(
        "Taste profile", style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.padding(horizontal = 24.dp).semantics { heading() },
    )
    Text(
        "Plain words Pods uses to rank For You. You can edit them any time; they stay on this phone" +
            if (route.layerAvailable) " and sync through Layer." else ".",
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

    // ---- where to run, then the two actions ----
    if (localOk && cloudUsable) FlowRow(
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.Center,
    ) {
        Text("Run on", style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterVertically))
        FilterChip(selected = preferLocal, onClick = { preferLocal = true }, label = { Text("This phone") }, modifier = Modifier.minimumInteractiveComponentSize())
        FilterChip(selected = !preferLocal, onClick = { preferLocal = false }, label = { Text("Cloud") }, modifier = Modifier.minimumInteractiveComponentSize())
    }
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FilledTonalButton(
            enabled = canRun && !busy && st.proposal == null, modifier = Modifier.heightIn(min = 48.dp),
            onClick = { preview(TastePreviewKind.PROFILE_UPDATE, forceShow = false) },
        ) { Text("Update preferences") }
        OutlinedButton(
            enabled = canRun && !busy && !profile.isEmpty, modifier = Modifier.heightIn(min = 48.dp),
            onClick = { preview(TastePreviewKind.SCORE_RECOMMENDATIONS, forceShow = false) },
        ) { Text("Refresh recommendations") }
    }
    val statusLine = when {
        st.isGeneratingProfile -> "Reading your recent listening…"
        st.isRefreshingScores -> "Scoring your top picks…"
        !canRun && route.layerAvailable -> "Turn on cloud recommendations below, or allow on-device AI in Layer, to update automatically."
        !canRun -> "Your rules shape For You right away. Automatic updates need Layer's AI on this phone."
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
            color = if (st.lastError != null && !busy && canRun) scheme.error else scheme.onSurfaceVariant,
        )
    }
    if (canRun) TextButton(
        onClick = { preview(TastePreviewKind.SCORE_RECOMMENDATIONS, forceShow = true) },
        modifier = Modifier.padding(start = 12.dp).heightIn(min = 48.dp),
    ) { Text(if (useLocal) "See what the on-device model reads" else "See exactly what's sent") }

    // ---- consent & exact payload, before the first cloud request ----
    AnimatedVisibility(consent != null) {
        consent?.let { c -> ConsentCard(c, onCancel = { consent = null }) {
            val p = c.preview
            consent = null
            if (c.needsApproval && p != null && !p.isLocal) a.c.approveCloudRoute("${route.providerLabel.orEmpty()}:${route.modelId.orEmpty()}")
            exec(c.kind, useLocal)
        } }
    }

    // ---- cloud (only when Layer is here: nothing to nag about otherwise, §11) ----
    if (route.layerAvailable) {
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        ToggleRow(
            "Cloud recommendations",
            when {
                !route.cloudAvailable -> "No cloud AI provider is set up in Layer."
                else -> listOfNotNull(
                    (route.displayName ?: route.providerLabel)?.takeIf { it.isNotBlank() },
                    st.lastCostLabel?.takeIf { it.isNotBlank() } ?: if (route.includedInPlan) "Included in your plan" else null,
                    st.lastRefreshAt.takeIf { it > 0L }?.let { "Last refresh ${Fmt.ago(it, now)}" },
                ).joinToString(" · ").ifBlank { "Off until you turn it on" }
            },
            checked = st.cloudEnabled, enabled = route.cloudAvailable,
        ) { on -> a.tick(); a.c.setCloudRecommendationsEnabled(on) }
        Text(
            "Nothing is sent until you tap Update or Refresh, and you see the exact request before the first one. " +
                "Pods sends your taste profile and short episode summaries, never audio.",
            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 4.dp),
        )
        if (st.cloudEnabled && route.cloudAvailable && !route.cloudGranted) Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Layer needs to allow Pods to use cloud AI.", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).padding(start = 12.dp),
            )
            TextButton(onClick = { a.tick(); openLayerAi() }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Allow access") }
        }
        if (st.cloudEnabled) ToggleRow(
            "Include transcript excerpts",
            "Adds short passages from transcripts you have, so picks are judged on what's said.",
            checked = st.includeTranscriptExcerpts,
        ) { on -> a.tick(); a.c.setIncludeTranscriptExcerpts(on) }
        if (route.localAvailable) Text(
            if (localOk) "The on-device model is ready: updates can run privately on this phone."
            else "An on-device model is available in Layer once Pods is allowed to use it.",
            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
        )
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

/**
 * The exact request: who receives it, what it contains, what it costs, and the full prompt text.
 * [Consent.needsApproval]: the first request to this provider/model, so "Send" also approves it.
 */
@Composable
private fun ConsentCard(c: Consent, onCancel: () -> Unit, onSend: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        color = scheme.surfaceContainerHigh, shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 4.dp)) {
            val p = c.preview
            Text(
                when {
                    p?.isLocal == true -> "What the on-device model reads"
                    c.needsApproval -> "Before anything leaves this phone"
                    else -> "The exact request"
                },
                style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.height(4.dp))
            when {
                c.loading -> Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 48.dp)) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Preparing the request…", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                }
                p == null -> Text(
                    "There's nothing to send yet. Listen to a few episodes, or add a rule above, and try again.",
                    style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, modifier = Modifier.padding(end = 8.dp),
                )
                else -> {
                    Text(
                        buildString {
                            append(if (p.isLocal) "Runs on this phone with " else "Sent to ")
                            append(p.providerLabel.ifBlank { "your AI provider" })
                            if (p.modelId.isNotBlank()) append(" (").append(p.modelId).append(")")
                            append(". Your taste profile and short summaries of ")
                            append(if (p.episodeCount == 1) "1 episode" else "${Fmt.count(p.episodeCount)} episodes")
                            if (p.includeExcerpts) append(", with transcript excerpts")
                            append(". About ${Fmt.count(p.estimatedInputTokens)} tokens in, ${Fmt.count(p.estimatedOutputTokens)} out")
                            if (p.costDescription.isNotBlank()) append(" · ").append(p.costDescription)
                            append('.')
                        },
                        style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(end = 8.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        color = scheme.surfaceContainerLowest, shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth().padding(end = 8.dp).heightIn(max = 280.dp),
                    ) {
                        Text(
                            p.prompt, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(10.dp),
                        )
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (p == null || !c.needsApproval) "Close" else "Cancel") }
                if (p != null && !c.loading) TextButton(onClick = onSend, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (p.isLocal) "Run" else if (c.needsApproval) "Allow & send" else "Send")
                }
            }
        }
    }
}
