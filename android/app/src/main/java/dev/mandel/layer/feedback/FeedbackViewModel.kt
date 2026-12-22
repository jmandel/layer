package dev.mandel.layer.feedback

import android.app.Application
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import dev.mandel.layer.Layer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
 * One shake's capture. Loaders write here, so a second shake (a new session) can never leak into
 * a send that is already under way.
 */
private class CaptureSession(val token: String?, initial: CaptureUi) {
    val ui = MutableStateFlow(initial)

    @Volatile var bitmap: ImageBitmap? = null
}

/** Read-only viewer for one saved report's debug attachments. */
@Immutable
data class ReportViewer(
    val item: FeedbackItem,
    /** False while the local copy is being read; a `null` [payload] means "gone" only once true. */
    val loaded: Boolean = false,
    val payload: FeedbackAttachmentPayload? = null,
    val screenshot: ImageBitmap? = null,
)

/**
 * Writes that must finish even if the screen goes away (Back, auto-return, process trimming of
 * the activity). Local Layer writes take milliseconds; sync is queued by [FeedbackStore].
 */
internal object FeedbackCommits {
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

    /** Optimistically shown items whose local write hasn't landed yet. */
    var inFlightIds by mutableStateOf<Set<String>>(emptySet())
        private set

    /** Live IDs currently uploading over HTTP (derived from [FeedbackSyncWorker.inFlightIds]). */
    var uploadingIds by mutableStateOf<Set<String>>(FeedbackSyncWorker.inFlightIds.value)
        private set

    /** True while [FeedbackSyncWorker] or an immediate feedback sync is running. */
    var isSyncing by mutableStateOf(FeedbackSyncWorker.isSyncing.value)
        private set

    /** Epoch ms of the last successful server inbox refresh, or `null` if never synced. */
    var inboxLastSyncedMs by mutableStateOf<Long?>(null)
        private set

    /** One-shot plain-English message for the snackbar (delete failures, etc.). */
    var notice by mutableStateOf<String?>(null)
        private set

    /** What the shaken app captured for this draft. Reset once a report is sent from inside Layer. */
    var capture by mutableStateOf(CaptureUi())
        private set

    /** Decoded screenshot for the thumbnail and preview; set together with its Ready state. */
    var captureBitmap by mutableStateOf<ImageBitmap?>(null)
        private set

    /** Open attachment viewer for a saved report, or `null`. */
    var viewer by mutableStateOf<ReportViewer?>(null)
        private set

    /** True from a manual refresh tap until that check finishes. */
    var checking by mutableStateOf(false)
        private set

    /** True when the last manual check didn't reach the mailbox. */
    var checkFailed by mutableStateOf(false)
        private set

    /** True while the paste-key sheet is open. */
    var keySheetOpen by mutableStateOf(false)
        private set
    var keySave by mutableStateOf<MailboxKeySave>(MailboxKeySave.Idle)
        private set

    private var lastCheckStartedMs = 0L

    /** Rejected reports hidden while Retry replaces them with a fresh copy. */
    private var replacingIds by mutableStateOf<Set<String>>(emptySet())

    private var session = CaptureSession(null, CaptureUi())
    private var captureKey: String? = null

    private var refreshing = false
    private var refreshQueued = false

    val visibleItems: List<FeedbackItem>
        get() = (pendingDeleteIds + replacingIds).let { hidden -> if (hidden.isEmpty()) items else items.filter { it.id !in hidden } }

    init {
        if (shakeEnabled == null) {
            viewModelScope.launch {
                val enabled = withContext(Dispatchers.IO) { FeedbackStore.isShakeEnabled(app) }
                cachedShakeEnabled = enabled
                shakeEnabled = enabled
            }
        }
        viewModelScope.launch {
            FeedbackSyncWorker.isSyncing.collect { syncing -> isSyncing = syncing }
        }
        viewModelScope.launch {
            FeedbackSyncWorker.inFlightIds.collect { ids ->
                uploadingIds = ids
                if (loaded) refresh(triggerRemote = false)
            }
        }
        viewModelScope.launch {
            FeedbackStore.changes.collect {
                refresh(triggerRemote = false)
            }
        }
        refresh(triggerRemote = true)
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

    // ---- Attachments for the draft ----

    /**
     * Adopts the capture described by a launch intent and starts loading its parts off-main.
     * Idempotent per capture, so fold and rotation never reload. [clipUris] can be released as
     * soon as this returns; the loaders hold the only copies they need.
     */
    fun bindCapture(appPackage: String, token: String?, withheldExtra: String?, clipUris: List<Uri>) {
        val key = "$appPackage|${token.orEmpty()}|${withheldExtra.orEmpty()}"
        if (key == captureKey) return
        captureKey = key

        val withheld = FeedbackUiModel.withheldReason(withheldExtra, appPackage)
        val uris = when {
            withheld == CaptureWithheld.VAULT -> null
            // Never show chips the store would silently drop.
            !FeedbackStore.isAttachmentAllowed(appPackage) -> null
            // Already sent with an earlier note; don't attach it again after process death.
            token != null && saved.get<String>(KEY_SENT_TOKEN) == token -> null
            else -> FeedbackAttachments.validateCaptureUris(appPackage, token, clipUris)
        }
        val removed = if (token != null && saved.get<String>(KEY_REMOVED_TOKEN) == token) {
            saved.get<ArrayList<String>>(KEY_REMOVED_KINDS).orEmpty()
                .mapNotNullTo(HashSet()) { name -> AttachmentKind.entries.find { it.name == name } }
        } else {
            emptySet()
        }
        val bound = CaptureSession(
            token,
            CaptureUi(
                withheld = withheld,
                shot = uris?.shot?.let { AttachmentPartState.Pending },
                state = uris?.state?.let { AttachmentPartState.Pending },
                log = uris?.log?.let { AttachmentPartState.Pending },
                removed = removed,
            ),
        )
        show(bound)
        if (uris == null) return

        val app = getApplication<Application>()
        uris.shot?.let { uri ->
            loadPart(
                bound,
                load = {
                    FeedbackAttachments.loadScreenshot(app, uri)?.let { shot -> decode(shot)?.let { shot to it } }
                },
                publish = { result ->
                    bound.bitmap = result?.second
                    bound.ui.update { it.copy(shot = result?.first.toPartState()) }
                },
            )
        }
        uris.state?.let { uri ->
            loadPart(
                bound,
                load = { FeedbackAttachments.loadState(app, uri) },
                publish = { result -> bound.ui.update { it.copy(state = result.toPartState()) } },
            )
        }
        uris.log?.let { uri ->
            loadPart(
                bound,
                load = {
                    FeedbackAttachments.loadLogs(app, uri)?.let { text ->
                        val summary = FeedbackAttachments.summarizeLogs(text)
                        LogPart(text = text, lines = summary.lines, warnings = summary.warnErrorCount)
                    }
                },
                publish = { result -> bound.ui.update { it.copy(log = result.toPartState()) } },
            )
        }
    }

    /**
     * Runs [load] on IO and publishes on main. A provider that never answers becomes "Not
     * available" after [PART_TIMEOUT_MS] instead of a chip that says "Adding…" forever.
     */
    private fun <T> loadPart(target: CaptureSession, load: () -> T?, publish: (T?) -> Unit) {
        val work = FeedbackCommits.scope.async { runCatching(load).getOrNull() }
        FeedbackCommits.scope.launch {
            val result = withTimeoutOrNull(PART_TIMEOUT_MS) { work.await() }
            withContext(Dispatchers.Main.immediate) {
                publish(result)
                if (target === session) show(target)
            }
        }
    }

    private fun show(target: CaptureSession) {
        session = target
        captureBitmap = target.bitmap
        capture = target.ui.value
    }

    fun removePart(kind: AttachmentKind) = editCapture { it.remove(kind) }

    fun restorePart(kind: AttachmentKind) = editCapture { it.restore(kind) }

    private fun editCapture(edit: (CaptureUi) -> CaptureUi) {
        session.ui.update(edit)
        capture = session.ui.value
        // Only the choices are saved, never the bytes: saved state has to stay tiny.
        saved[KEY_REMOVED_TOKEN] = session.token
        saved[KEY_REMOVED_KINDS] = ArrayList(capture.removed.map { it.name })
    }

    // ---- Attachments on saved reports ----

    /** Opens the read-only viewer at once and fills it from this phone's copy off-main. */
    fun openViewer(item: FeedbackItem) {
        viewer = ReportViewer(item)
        val app = getApplication<Application>()
        viewModelScope.launch {
            val payload = FeedbackStore.readBlob(app, item.id).getOrNull()
            val bitmap = withContext(Dispatchers.Default) { payload?.screenshot?.let(::decode) }
            if (viewer?.item?.id == item.id) {
                viewer = ReportViewer(item, loaded = true, payload = payload, screenshot = bitmap)
            }
        }
    }

    fun closeViewer() {
        viewer = null
    }

    /** Strips debug data from [item] and keeps its text. Irreversible, so the viewer confirms first. */
    fun removeAttachments(item: FeedbackItem) {
        closeViewer()
        items = items.map { if (it.id == item.id) FeedbackUiModel.withoutAttachments(it) else it }
        val app = getApplication<Application>()
        FeedbackCommits.scope.launch {
            val result = FeedbackStore.removeAttachments(app, item.id)
            withContext(Dispatchers.Main.immediate) {
                if (result.isFailure) notice = FeedbackUiModel.REMOVE_ATTACHMENTS_ERROR_MESSAGE
                refresh(triggerRemote = false)
            }
        }
    }

    // ---- Delivery ----

    /** Manual refresh or Retry for queued reports: drain the outbox, fetch replies, report honestly. */
    fun checkNow() {
        if (checking) return
        checking = true
        checkFailed = false
        val app = getApplication<Application>()
        val startedAt = System.currentTimeMillis()
        lastCheckStartedMs = startedAt
        FeedbackSyncWorker.triggerImmediate(app)
        viewModelScope.launch {
            val synced = withContext(Dispatchers.IO) {
                // A very quick drain can start and end between reads, so don't insist on seeing it start.
                withTimeoutOrNull(SYNC_START_WAIT_MS) { FeedbackSyncWorker.isSyncing.first { it } }
                FeedbackSyncWorker.isSyncing.first { !it }
                runCatching { FeedbackStore.inboxLastSyncedMs(app) }.getOrNull()
            }
            inboxLastSyncedMs = synced
            checkFailed = synced == null || synced < startedAt
            checking = false
            refresh(triggerRemote = false)
        }
    }

    /** Runs the action offered by [FeedbackUiModel.delivery]. */
    fun performDeliveryAction(item: FeedbackItem, action: DeliveryAction) = when (action) {
        DeliveryAction.SYNC -> checkNow()
        DeliveryAction.RESEND -> resend(item, keepAttachments = true)
        DeliveryAction.RESEND_WITHOUT_ATTACHMENTS -> resend(item, keepAttachments = false)
        DeliveryAction.SETUP_KEY -> openKeySheet()
    }

    // ---- Mailbox key setup ----

    private fun openKeySheet() {
        keySheetOpen = true
    }

    /** Closing during a save doesn't cancel it; the outcome then arrives as a snackbar. */
    fun closeKeySheet() {
        keySheetOpen = false
        clearKeyError()
    }

    fun clearKeyError() {
        if (keySave is MailboxKeySave.Failed) keySave = MailboxKeySave.Idle
    }

    /** Saves a key the user has just reviewed and confirmed; waiting reports then seal and send. */
    fun saveMailboxKey(key: FeedbackMailboxKey) {
        if (keySave == MailboxKeySave.Saving) return
        keySave = MailboxKeySave.Saving
        val app = getApplication<Application>()
        FeedbackCommits.scope.launch {
            val result = FeedbackStore.publishMailboxKey(app, key.ageRecipient, key.replyPub)
            withContext(Dispatchers.Main.immediate) {
                result
                    .onSuccess {
                        keySave = MailboxKeySave.Idle
                        keySheetOpen = false
                        notice = FeedbackUiModel.MAILBOX_KEY_SAVED_NOTICE
                        refresh()
                    }
                    .onFailure { e ->
                        val message = FeedbackUiModel.mailboxKeyErrorMessage(e)
                        if (keySheetOpen) {
                            keySave = MailboxKeySave.Failed(message)
                        } else {
                            keySave = MailboxKeySave.Idle
                            notice = message
                        }
                    }
            }
        }
    }

    /**
     * The outbox never retries a permanently rejected entry, so send the same note under a new ID
     * and delete the rejected one only after the copy is safely saved.
     */
    private fun resend(item: FeedbackItem, keepAttachments: Boolean) {
        if (item.id in replacingIds) return
        val app = getApplication<Application>()
        val copy = FeedbackUiModel.resendCopy(item, FeedbackStore.newId())
        replacingIds = replacingIds + item.id
        inFlightIds = inFlightIds + copy.id
        items = FeedbackStore.sortNewestFirst(items + copy)
        FeedbackCommits.scope.launch {
            val payload = if (keepAttachments) FeedbackStore.readBlob(app, item.id).getOrNull() else null
            val result = FeedbackStore.submit(app, copy, payload)
            if (result.isSuccess) FeedbackStore.delete(app, item.id)
            withContext(Dispatchers.Main.immediate) {
                inFlightIds = inFlightIds - copy.id
                result
                    .onSuccess { stored ->
                        items = items.filterNot { it.id == item.id }.map { if (it == copy) stored else it }
                    }
                    .onFailure {
                        items = items.filterNot { it.id == copy.id }
                        notice = FeedbackUiModel.RESEND_ERROR_MESSAGE
                    }
                replacingIds = replacingIds - item.id
                refresh(triggerRemote = false)
            }
        }
    }

    fun consumeNotice() {
        notice = null
    }

    /** Re-reads the local feedback mailbox and kicks off a background server sync. */
    fun refresh() = refresh(triggerRemote = true)

    /** Re-reads local feedback storage off-main; optionally kicks off an immediate background drain. */
    fun refresh(triggerRemote: Boolean) {
        if (triggerRemote) {
            FeedbackSyncWorker.triggerImmediate(getApplication())
        }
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
                    val syncedAt = withContext(Dispatchers.IO) {
                        runCatching { FeedbackStore.inboxLastSyncedMs(app) }.getOrNull()
                    }
                    inboxLastSyncedMs = syncedAt
                    // Any later success (a retry, a background drain) settles an earlier failed check.
                    if (syncedAt != null && syncedAt >= lastCheckStartedMs) checkFailed = false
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
        val withContextDetails = includeContext
        val sent = session
        // Freeze the choices made before Send; parts still loading keep arriving in the session.
        val removedAtSend = sent.ui.value.removed

        sendState = SendState.Sending
        if (!external) {
            inFlightIds = inFlightIds + item.id
            items = listOf(item) + items
            updateDraft("")
            // This capture belongs to the note just sent, not to the next one written here.
            show(CaptureSession(null, CaptureUi()))
        }
        val afterSend = session

        // The write itself must outlive this screen (Back right after Send must not drop it).
        val write = FeedbackCommits.scope.async {
            // Wait briefly for parts still loading, then send with whatever arrived.
            if (withContextDetails) {
                withTimeoutOrNull(SEND_PART_WAIT_MS) {
                    sent.ui.first { !it.copy(removed = removedAtSend).awaitingIncluded }
                }
            }
            val payload = sent.ui.value.copy(removed = removedAtSend).payload(withContextDetails)
            FeedbackStore.submit(app, item, payload)
        }
        viewModelScope.launch {
            val result = write.await()
            inFlightIds = inFlightIds - item.id
            result
                .onSuccess { stored ->
                    // Take on the stored delivery state and attachments unless a refresh beat us to it.
                    items = items.map { if (it == item) stored else it }
                    if (!external && sent.token != null) saved[KEY_SENT_TOKEN] = sent.token
                    cachedItems = if (external) {
                        cachedItems?.let { cached ->
                            FeedbackStore.sortNewestFirst(listOf(stored) + cached.filterNot { it.id == stored.id })
                        }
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
                        // Put the attachments back too, unless a newer shake replaced them.
                        if (session === afterSend) show(sent)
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
        const val KEY_SENT_TOKEN = "feedback_sent_token"
        const val KEY_REMOVED_TOKEN = "feedback_removed_token"
        const val KEY_REMOVED_KINDS = "feedback_removed_kinds"
        const val SAVED_CONFIRMATION_MS = 4_000L

        /** Longer than the provider's own 1.5 s wait, including a cold start of the sending app. */
        const val PART_TIMEOUT_MS = 4_000L
        const val SEND_PART_WAIT_MS = 700L
        const val SYNC_START_WAIT_MS = 2_000L

        fun <T : Any> T?.toPartState(): AttachmentPartState<T> =
            if (this == null) AttachmentPartState.Unavailable else AttachmentPartState.Ready(this)

        fun decode(shot: FeedbackScreenshot): ImageBitmap? = runCatching {
            BitmapFactory.decodeByteArray(shot.bytes, 0, shot.bytes.size)?.asImageBitmap()
        }.getOrNull()

        // Process-level warm cache so re-opening feedback paints the inbox on frame 0 (§2).
        @Volatile var cachedItems: List<FeedbackItem>? = null
        @Volatile var cachedLayerReady: Boolean? = null
        @Volatile var cachedShakeEnabled: Boolean? = null
    }
}
