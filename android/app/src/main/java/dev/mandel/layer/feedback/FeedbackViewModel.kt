package dev.mandel.layer.feedback

import android.app.Application
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.mandel.layer.Layer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the Send button and its status line show right now. */
@Immutable
sealed interface SendState {
    data object Idle : SendState
    data object Sending : SendState

    /** Saved while opened from Layer itself; the note is already at the top of Recent feedback. */
    data object Saved : SendState

    /** Saved while opened from another app; the activity returns to [returnTo] shortly. */
    data class Sent(val returnTo: String) : SendState
    data class Failed(val message: String) : SendState
}

/**
 * Writes that must finish even if the screen goes away (Back, auto-return, process trimming of
 * the activity). Local Layer writes take milliseconds; sync is queued by [FeedbackStore].
 */
private object FeedbackCommits {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
}

/**
 * Screen state for [FeedbackActivity]. Lives across fold/unfold and rotation so the draft,
 * hydrated inbox, and a pending Undo all survive a configuration change. Every store call runs
 * off-main; click handlers only flip in-memory snapshot state (§1).
 */
class FeedbackViewModel(
    app: Application,
    private val saved: SavedStateHandle,
) : AndroidViewModel(app) {

    var draft by mutableStateOf(saved.get<String>(KEY_DRAFT).orEmpty())
        private set
    var includeContext by mutableStateOf(saved.get<Boolean>(KEY_INCLUDE_CONTEXT) ?: true)
        private set

    /** `null` until read off-main; the switch is drawn only once known, so it never flips. */
    var shakeEnabled by mutableStateOf(cachedShakeEnabled)
        private set

    var items by mutableStateOf(cachedItems.orEmpty())
        private set

    /** False until the first store read finishes. Empty state is never asserted before this (§2). */
    var loaded by mutableStateOf(cachedItems != null)
        private set
    var loadFailed by mutableStateOf(false)
        private set

    /** `null` until checked; false means this phone hasn't finished Layer setup. */
    var layerReady by mutableStateOf(cachedLayerReady)
        private set

    var sendState by mutableStateOf<SendState>(SendState.Idle)
        private set

    /** Items hidden optimistically while their Undo snackbar is up. */
    var pendingDeleteIds by mutableStateOf<Set<String>>(emptySet())
        private set

    /** The most recent deletion that can still be undone (drives the snackbar). */
    var undoTarget by mutableStateOf<FeedbackItem?>(null)
        private set

    /** Optimistically shown items whose write hasn't landed yet. */
    var inFlightIds by mutableStateOf<Set<String>>(emptySet())
        private set

    /** One-shot plain-English message for the snackbar (delete failures, etc.). */
    var notice by mutableStateOf<String?>(null)
        private set

    private var refreshing = false
    private var refreshQueued = false

    val visibleItems: List<FeedbackItem>
        get() = pendingDeleteIds.let { hidden -> if (hidden.isEmpty()) items else items.filter { it.id !in hidden } }

    init {
        if (shakeEnabled == null) {
            viewModelScope.launch {
                val enabled = withContext(Dispatchers.IO) { FeedbackStore.isShakeEnabled(app) }
                cachedShakeEnabled = enabled
                shakeEnabled = enabled
            }
        }
        refresh()
    }

    fun updateDraft(text: String) {
        draft = text
        saved[KEY_DRAFT] = text
        if (sendState is SendState.Saved || sendState is SendState.Failed) sendState = SendState.Idle
    }

    fun toggleIncludeContext(include: Boolean) {
        includeContext = include
        saved[KEY_INCLUDE_CONTEXT] = include
    }

    fun setShake(enabled: Boolean) {
        shakeEnabled = enabled
        cachedShakeEnabled = enabled
        val app = getApplication<Application>()
        FeedbackCommits.scope.launch { FeedbackStore.setShakeEnabled(app, enabled) }
    }

    fun consumeNotice() {
        notice = null
    }

    /** Re-reads `layer.feedback` off-main. Keeps what's on screen until the fresh list arrives. */
    fun refresh() {
        if (refreshing) {
            refreshQueued = true
            return
        }
        refreshing = true
        val app = getApplication<Application>()
        viewModelScope.launch {
            try {
                do {
                    refreshQueued = false
                    val ready = withContext(Dispatchers.IO) {
                        runCatching {
                            Layer.init(app)
                            Layer.hasDevice && Layer.joined
                        }.getOrDefault(false)
                    }
                    layerReady = ready
                    cachedLayerReady = ready
                    FeedbackStore.list(app)
                        .onSuccess { fetched ->
                            items = FeedbackUiModel.mergeWithInFlight(fetched, items, inFlightIds)
                            loadFailed = false
                            cachedItems = items.filter { it.id !in inFlightIds }
                        }
                        .onFailure { loadFailed = true }
                    loaded = true
                } while (refreshQueued)
            } finally {
                refreshing = false
            }
        }
    }

    /**
     * Sends the current draft. Inside Layer the note is prepended and the field cleared on the
     * same frame (optimistic, §1); from another app the button shows "Sending…" and the activity
     * returns to that app once the local write lands, so a failure never loses the note.
     */
    fun send(ctx: FeedbackLaunchContext, ownPackage: String) {
        val text = draft.trim()
        if (text.isEmpty() || sendState == SendState.Sending || sendState is SendState.Sent) return
        val app = getApplication<Application>()
        val now = System.currentTimeMillis()
        val item = FeedbackUiModel.buildItem(FeedbackStore.newId(now), text, ctx, includeContext, now)
        val external = FeedbackUiModel.isExternalLaunch(ctx, ownPackage)

        sendState = SendState.Sending
        if (!external) {
            inFlightIds = inFlightIds + item.id
            items = listOf(item) + items
            updateDraft("")
        }

        // The write itself must outlive this screen (Back right after Send must not drop it).
        val write = FeedbackCommits.scope.async { FeedbackStore.submit(app, item) }
        viewModelScope.launch {
            val result = write.await()
            inFlightIds = inFlightIds - item.id
            result
                .onSuccess {
                    cachedItems = if (external) {
                        cachedItems?.let { FeedbackStore.sortNewestFirst(listOf(item) + it) }
                    } else {
                        items.filter { it.id !in inFlightIds }
                    }
                    sendState = if (external) SendState.Sent(FeedbackUiModel.returnLabel(ctx)) else SendState.Saved
                    if (!external) {
                        delay(SAVED_CONFIRMATION_MS)
                        if (sendState == SendState.Saved) sendState = SendState.Idle
                    }
                }
                .onFailure { e ->
                    if (!external) {
                        items = items.filterNot { it.id == item.id }
                        if (draft.isBlank()) updateDraft(text)
                    }
                    sendState = SendState.Failed(FeedbackUiModel.sendErrorMessage(e))
                }
        }
    }

    /**
     * Hides [item] immediately and offers Undo. Any earlier pending delete is committed first, so
     * exactly one deletion is undoable at a time and none is ever silently dropped.
     */
    fun requestDelete(item: FeedbackItem) {
        if (item.id in inFlightIds || item.id in pendingDeleteIds) return
        undoTarget?.let { prev -> commitDelete(prev.id) }
        pendingDeleteIds = pendingDeleteIds + item.id
        undoTarget = item
    }

    /** Restores the exact item (nothing was written yet, so nothing is lost). */
    fun undoDelete(id: String) {
        pendingDeleteIds = pendingDeleteIds - id
        if (undoTarget?.id == id) undoTarget = null
    }

    /** Writes a pending deletion through to Layer (snackbar timed out or was dismissed). */
    fun commitDelete(id: String) {
        if (id !in pendingDeleteIds) return
        if (undoTarget?.id == id) undoTarget = null
        val app = getApplication<Application>()
        FeedbackCommits.scope.launch {
            val result = FeedbackStore.delete(app, id)
            withContext(Dispatchers.Main.immediate) {
                result
                    .onSuccess {
                        items = items.filterNot { it.id == id }
                        cachedItems = items.filter { it.id !in inFlightIds }
                    }
                    .onFailure { e -> notice = FeedbackUiModel.deleteErrorMessage(e) }
                pendingDeleteIds = pendingDeleteIds - id
            }
        }
    }

    override fun onCleared() {
        // Leaving the screen with an Undo still showing means the user meant it: commit now.
        val app = getApplication<Application>()
        val ids = pendingDeleteIds
        if (ids.isNotEmpty()) {
            cachedItems = items.filter { it.id !in ids && it.id !in inFlightIds }
            FeedbackCommits.scope.launch { ids.forEach { FeedbackStore.delete(app, it) } }
        }
        super.onCleared()
    }

    private companion object {
        const val KEY_DRAFT = "feedback_draft"
        const val KEY_INCLUDE_CONTEXT = "feedback_include_context"
        const val SAVED_CONFIRMATION_MS = 4_000L

        // Process-level warm cache so re-opening feedback paints the inbox on frame 0 (§2).
        @Volatile var cachedItems: List<FeedbackItem>? = null
        @Volatile var cachedLayerReady: Boolean? = null
        @Volatile var cachedShakeEnabled: Boolean? = null
    }
}
