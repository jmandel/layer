package dev.mandel.layer.feedback

import androidx.compose.runtime.Immutable
import dev.mandel.layer.client.feedback.CapturePolicy
import dev.mandel.layer.ui.formatRelativeTime

/** Why the sending app captured less than usual (or nothing). */
enum class CaptureWithheld { NONE, VAULT, SECURE }

/** Redacted log text plus its counts, summarized once off-main. */
@Immutable
data class LogPart(val text: String, val lines: Int, val warnings: Int)

/**
 * Everything the composer knows about one capture. A `null` part was never offered (no chip);
 * [removed] parts stay loaded so they can be put back until the report is sent.
 */
@Immutable
data class CaptureUi(
    val withheld: CaptureWithheld = CaptureWithheld.NONE,
    val shot: AttachmentPartState<FeedbackScreenshot>? = null,
    val state: AttachmentPartState<Map<String, String>>? = null,
    val log: AttachmentPartState<LogPart>? = null,
    val removed: Set<AttachmentKind> = emptySet(),
) {
    val hasParts: Boolean get() = shot != null || state != null || log != null

    fun part(kind: AttachmentKind): AttachmentPartState<*>? = when (kind) {
        AttachmentKind.SHOT -> shot
        AttachmentKind.STATE -> state
        AttachmentKind.LOG -> log
    }

    fun remove(kind: AttachmentKind): CaptureUi = copy(removed = removed + kind)

    fun restore(kind: AttachmentKind): CaptureUi = copy(removed = removed - kind)

    /** True while a part the user still wants is loading. Send waits briefly for this. */
    val awaitingIncluded: Boolean
        get() = AttachmentKind.entries.any { it !in removed && part(it) == AttachmentPartState.Pending }

    /** Only the parts that are both included and ready, or `null` when there is nothing to attach. */
    fun payload(includeContext: Boolean): FeedbackAttachmentPayload? {
        if (!includeContext || withheld == CaptureWithheld.VAULT) return null
        return FeedbackAttachmentPayload(
            screenshot = shot.readyUnlessRemoved(AttachmentKind.SHOT),
            state = state.readyUnlessRemoved(AttachmentKind.STATE).orEmpty(),
            log = log.readyUnlessRemoved(AttachmentKind.LOG)?.text,
        ).takeUnless { it.isEmpty }
    }

    private fun <T> AttachmentPartState<T>?.readyUnlessRemoved(kind: AttachmentKind): T? =
        if (kind in removed) null else (this as? AttachmentPartState.Ready<T>)?.value
}

enum class ChipStatus { PENDING, INCLUDED, REMOVED, UNAVAILABLE }

/** One chip in the attachment strip, e.g. title `Logs`, detail `48 lines · 2 warnings`. */
@Immutable
data class AttachmentChip(
    val kind: AttachmentKind,
    val title: String,
    val detail: String,
    val status: ChipStatus,
) {
    val label: String get() = if (detail.isEmpty()) title else "$title · $detail"
}

enum class BadgeTone { NEUTRAL, PROGRESS, DONE, ERROR }

/** Progress of saving a mailbox key, shared by the paste sheet and [FeedbackKeySetupActivity]. */
@Immutable
sealed interface MailboxKeySave {
    data object Idle : MailboxKeySave
    data object Saving : MailboxKeySave
    data object Saved : MailboxKeySave
    data class Failed(val message: String) : MailboxKeySave
}

/**
 * What a report's action button does. [SYNC] drains the outbox, [SETUP_KEY] opens the paste-key
 * sheet, and the others send a fresh copy.
 */
enum class DeliveryAction(val label: String) {
    SYNC("Retry"),
    RESEND("Retry"),
    RESEND_WITHOUT_ATTACHMENTS("Send without attachments"),
    SETUP_KEY("Set up key"),
}

/** Badge, optional explanation, and optional action for one report's delivery state. */
@Immutable
data class DeliveryUi(
    val label: String,
    val tone: BadgeTone,
    val detail: String? = null,
    val action: DeliveryAction? = null,
)

/** Attachment line under a sent report. */
@Immutable
data class ReportAttachmentsUi(
    /** Tappable summary such as `Screenshot · State · Logs`, or `null` when nothing can be opened. */
    val label: String? = null,
    /** Quiet, non-interactive note. */
    val note: String? = null,
)

/**
 * Pure, Android-free helpers behind [FeedbackActivity]: context labels, attachment chips,
 * delivery copy, launch-origin detection, and plain-English error copy (§6). Unit-tested in
 * `FeedbackUiModelTest`.
 */
object FeedbackUiModel {
    const val STATUS_LABEL_OPEN = "Open"
    const val STATUS_LABEL_FIXED = "Fixed"
    const val ATTACHMENTS_CLEARED = "Debug attachments cleared"
    const val CONTEXT_OFF_NOTE = "Debug info is left out while app details are off."

    // ---- Composer attachments ----

    /** Vault packages count as withheld even if the launch extra is missing (wall 4). */
    fun withheldReason(extra: String?, appPackage: String): CaptureWithheld = when {
        extra == CapturePolicy.WITHHELD_VAULT || CapturePolicy.isVault(appPackage.trim()) -> CaptureWithheld.VAULT
        extra == CapturePolicy.WITHHELD_SECURE -> CaptureWithheld.SECURE
        else -> CaptureWithheld.NONE
    }

    /** Quiet privacy line for the composer, or `null` when nothing was withheld. */
    fun withheldNote(capture: CaptureUi, appName: String): String? = when (capture.withheld) {
        CaptureWithheld.NONE -> null
        CaptureWithheld.VAULT -> "Debug info withheld for ${appName.trim().ifEmpty { "this app" }}"
        CaptureWithheld.SECURE ->
            if (capture.log != null) "Protected screen, so no screenshot was taken."
            else "Protected screen, so no screenshot or logs were taken."
    }

    /** Chips in display order. Always empty for vault apps. */
    fun chips(capture: CaptureUi): List<AttachmentChip> {
        if (capture.withheld == CaptureWithheld.VAULT) return emptyList()
        return AttachmentKind.entries.mapNotNull { kind ->
            val part = capture.part(kind) ?: return@mapNotNull null
            AttachmentChip(
                kind = kind,
                title = attachmentTitle(kind),
                detail = when (part) {
                    AttachmentPartState.Pending -> "Adding…"
                    AttachmentPartState.Unavailable -> "Not available"
                    is AttachmentPartState.Ready<*> -> when (kind) {
                        AttachmentKind.SHOT -> ""
                        AttachmentKind.STATE -> plural((part.value as Map<*, *>).size, "field")
                        AttachmentKind.LOG -> logDetail(part.value as LogPart)
                    }
                },
                status = when {
                    part == AttachmentPartState.Unavailable -> ChipStatus.UNAVAILABLE
                    kind in capture.removed -> ChipStatus.REMOVED
                    part == AttachmentPartState.Pending -> ChipStatus.PENDING
                    else -> ChipStatus.INCLUDED
                },
            )
        }
    }

    fun attachmentTitle(kind: AttachmentKind): String = when (kind) {
        AttachmentKind.SHOT -> "Screenshot"
        AttachmentKind.STATE -> "State"
        AttachmentKind.LOG -> "Logs"
    }

    private fun logDetail(log: LogPart): String = buildString {
        append(plural(log.lines, "line"))
        if (log.warnings > 0) append(" · ").append(plural(log.warnings, "warning"))
    }

    private fun plural(n: Int, noun: String): String = if (n == 1) "1 $noun" else "$n ${noun}s"

    // ---- Delivery and history ----

    /**
     * Badge for [item]. `Sending…` needs live evidence: the ID is uploading now ([uploadingIds]),
     * or it was at the last read and the drain is still running ([syncing]). A stale read therefore
     * falls back to queued instead of spinning forever.
     */
    fun delivery(
        item: FeedbackItem,
        uploadingIds: Set<String> = emptySet(),
        syncing: Boolean = false,
    ): DeliveryUi {
        val state = when {
            item.deliveryState == FeedbackDeliveryState.SENT || item.deliveryState == FeedbackDeliveryState.FAILED ->
                item.deliveryState
            item.id in uploadingIds -> FeedbackDeliveryState.SENDING
            item.deliveryState == FeedbackDeliveryState.SENDING && !syncing -> FeedbackDeliveryState.QUEUED_OFFLINE
            else -> item.deliveryState
        }
        return when (state) {
            FeedbackDeliveryState.SENDING -> DeliveryUi("Sending…", BadgeTone.PROGRESS)
            FeedbackDeliveryState.QUEUED_OFFLINE -> DeliveryUi(
                label = "Queued offline",
                tone = BadgeTone.NEUTRAL,
                detail = "Sends by itself when your mailbox is reachable.",
                action = DeliveryAction.SYNC,
            )
            FeedbackDeliveryState.WAITING_KEY -> DeliveryUi(
                label = "Waiting for mailbox setup",
                tone = BadgeTone.NEUTRAL,
                detail = "Set up the key here, or run “layer feedback init --publish” on your desktop. This then sends by itself.",
                action = DeliveryAction.SETUP_KEY,
            )
            FeedbackDeliveryState.FAILED -> DeliveryUi(
                label = "Couldn't send",
                tone = BadgeTone.ERROR,
                detail = failureDetail(item.syncError),
                action = resendAction(item),
            )
            FeedbackDeliveryState.SENT ->
                if (item.isResolved) DeliveryUi(STATUS_LABEL_FIXED, BadgeTone.DONE)
                else DeliveryUi(STATUS_LABEL_OPEN, BadgeTone.NEUTRAL)
        }
    }

    /** [FeedbackItem.syncError] without the prefix the badge already states or the HTTP code (§6). */
    fun failureDetail(syncError: String?): String {
        val text = syncError.orEmpty()
            .removePrefix("Could not deliver:")
            .replace(HTTP_CODE_SUFFIX, "")
            .trim()
        if (text.isEmpty() || RAW_ERROR.containsMatchIn(text)) return "The mailbox didn't accept this report."
        return text.replaceFirstChar { it.uppercase() }.trimEnd('.') + "."
    }

    /** Size and policy rejections would only repeat with the same attachments, so offer to drop them. */
    private fun resendAction(item: FeedbackItem): DeliveryAction {
        val aboutAttachments = item.syncError.orEmpty().let { "(413)" in it || "(422)" in it }
        return if (aboutAttachments && (item.att != null || item.blobPresent)) {
            DeliveryAction.RESEND_WITHOUT_ATTACHMENTS
        } else {
            DeliveryAction.RESEND
        }
    }

    /**
     * A fresh copy of a permanently rejected report. The outbox never retries a rejected ID, so
     * Retry sends the same note under [newId] and the old entry is deleted once this one is saved.
     */
    fun resendCopy(item: FeedbackItem, newId: String): FeedbackItem = item.copy(
        id = newId,
        att = null,
        blobPresent = false,
        serverHasAttachments = false,
        attachmentsEvicted = false,
        serverAttBytes = 0L,
        deliveryState = FeedbackDeliveryState.QUEUED_OFFLINE,
        syncError = null,
        receivedAtMs = null,
        updatedAtMs = null,
    )

    /** What to show for a report's attachments. Never offers to open something that is gone. */
    fun reportAttachments(item: FeedbackItem): ReportAttachmentsUi? {
        val att = item.att?.takeUnless { it.isEmpty }
        return when {
            att != null && item.blobPresent -> ReportAttachmentsUi(
                label = attachmentSummaryLabel(att),
                note = if (item.attachmentsEvicted) {
                    "$ATTACHMENTS_CLEARED from the mailbox. This phone still has a copy."
                } else {
                    null
                },
            )
            item.attachmentsEvicted -> ReportAttachmentsUi(note = ATTACHMENTS_CLEARED)
            item.serverHasAttachments -> ReportAttachmentsUi(label = "Attachments in mailbox")
            else -> null
        }
    }

    /** `Screenshot · State · Logs`, listing only the parts that were sent. */
    fun attachmentSummaryLabel(att: FeedbackAttachmentSummary): String = buildList {
        if (att.hasScreenshot) add(attachmentTitle(AttachmentKind.SHOT))
        if (att.hasState) add(attachmentTitle(AttachmentKind.STATE))
        if (att.hasLog) add(attachmentTitle(AttachmentKind.LOG))
    }.joinToString(" · ")

    /** [item] as it looks once its attachments are stripped; the report text is untouched. */
    fun withoutAttachments(item: FeedbackItem): FeedbackItem =
        item.copy(att = null, blobPresent = false, serverHasAttachments = false, serverAttBytes = 0L)

    /** Header line saying how fresh the replies are. A failed check never hides the last good one. */
    fun freshnessLabel(nowMs: Long, syncedMs: Long?, checking: Boolean, checkFailed: Boolean): String {
        val known = syncedMs?.takeIf { it > 0L }
        return when {
            checking -> "Checking for replies…"
            checkFailed && known != null -> "Couldn't check. Last checked ${formatRelativeTime(nowMs, known)}"
            checkFailed -> "Couldn't reach your mailbox"
            known != null -> "Checked ${formatRelativeTime(nowMs, known)}"
            else -> "Not checked yet"
        }
    }

    /** Heading of the agent's reply card. Replies reach the list only after their signature checks out. */
    fun replyHeading(item: FeedbackItem, nowMs: Long): String {
        val at = (item.repliedAtMs ?: item.resolvedAtMs)?.takeIf { it > 0L }
        return if (at == null) "Verified agent reply" else "Verified agent reply · ${formatRelativeTime(nowMs, at)}"
    }

    /** Report text, or an honest stand-in for a report this phone has no copy of. */
    fun reportText(item: FeedbackItem): String = item.text.ifBlank { "The text of this report isn't on this phone." }

    private val HTTP_CODE_SUFFIX = Regex("\\s*\\((?:HTTP )?\\d{3}\\)")
    private val RAW_ERROR = Regex("exception|https?:|http \\d|could not deliver|corrupt|json", RegexOption.IGNORE_CASE)

    // ---- Context and saving ----

    /**
     * One-line detected context, e.g. `Pods · EpisodePage · Folded · Dark`.
     * Blank app names and screens are omitted.
     */
    fun contextLabel(ctx: FeedbackLaunchContext): String = buildList {
        ctx.appName.trim().takeIf { it.isNotEmpty() }?.let(::add)
        ctx.screen.trim().takeIf { it.isNotEmpty() }?.let(::add)
        add(if (ctx.folded) "Folded" else "Unfolded")
        add(if (ctx.dark) "Dark" else "Light")
    }.joinToString(" · ")

    /**
     * True when another app (Pods, Codes, Scroll…) opened feedback, so Send should return to it.
     * Layer Home, the Quick Settings tile, and Layer's own screens stay open after Send.
     */
    fun isExternalLaunch(ctx: FeedbackLaunchContext, ownPackage: String): Boolean =
        ctx.appPackage.isNotBlank() && ctx.appPackage != ownPackage

    /**
     * Builds the record to save. With [includeContext] off, every piece of app and display
     * metadata is cleared so nothing about where the user was leaves this screen.
     */
    fun buildItem(
        id: String,
        text: String,
        ctx: FeedbackLaunchContext,
        includeContext: Boolean,
        nowMs: Long,
    ): FeedbackItem = FeedbackItem(
        id = id,
        appName = if (includeContext) ctx.appName.trim() else "",
        appPackage = if (includeContext) ctx.appPackage.trim() else "",
        appVersion = if (includeContext) ctx.appVersion.trim() else "",
        screen = if (includeContext) ctx.screen.trim() else "",
        folded = includeContext && ctx.folded,
        dark = includeContext && ctx.dark,
        text = text.trim(),
        status = FeedbackItem.STATUS_OPEN,
        createdAtMs = nowMs,
        // The model's default is SENT; a note that hasn't left the phone must never read as "Open".
        deliveryState = FeedbackDeliveryState.QUEUED_OFFLINE,
    )

    fun statusLabel(item: FeedbackItem): String = delivery(item).label

    /** Name used in "Returning to …" copy; never empty. */
    fun returnLabel(ctx: FeedbackLaunchContext): String = ctx.appName.trim().ifEmpty { "the app" }

    /** Plain-English copy for a failed save. Never surfaces raw exception text (§6). */
    fun sendErrorMessage(error: Throwable?): String = when {
        isNotSetUp(error) -> "Layer isn't set up on this phone yet, so feedback can't be saved. Finish setup in Layer, then try again."
        else -> "Couldn't save your feedback. Your note is still here, so you can try again."
    }

    /** Plain-English copy for a failed delete (the item is restored to the list). */
    fun deleteErrorMessage(error: Throwable?): String = when {
        isNotSetUp(error) -> "Layer isn't set up on this phone yet, so that feedback couldn't be deleted."
        else -> "Couldn't delete that feedback. It's back in the list."
    }

    const val RESEND_ERROR_MESSAGE = "Couldn't retry that report. It's still in the list."
    const val REMOVE_ATTACHMENTS_ERROR_MESSAGE = "Couldn't remove those attachments. Try again."

    /** Plain-English copy when saved feedback can't be read. */
    const val LOAD_ERROR_MESSAGE = "Couldn't read your saved feedback."

    const val MAILBOX_KEY_EXPLANATION =
        "Your phone will save this public key to Layer so reports are sealed end-to-end without touching your YubiKey."
    const val MAILBOX_KEY_PASTE_HINT =
        "That doesn't look like a mailbox key yet. Paste everything “layer feedback init” printed."
    const val MAILBOX_KEY_SAVED_NOTICE = "Mailbox key saved. Sending waiting reports…"

    /** Plain-English copy for a mailbox key that couldn't be saved. Never surfaces raw exception text (§6). */
    fun mailboxKeyErrorMessage(error: Throwable?): String = when {
        isNotSetUp(error) -> "Layer isn't set up on this phone yet, so this key can't be saved. Finish setup in Layer, then try again."
        error is IllegalArgumentException -> "This key didn't pass Layer's check, so it wasn't saved. Copy it again from your desktop."
        else -> "Couldn't save the mailbox key. Try again."
    }

    private fun isNotSetUp(error: Throwable?): Boolean {
        val msg = error?.message ?: return false
        return msg.contains("isn't set up", ignoreCase = true) || msg.contains("not joined", ignoreCase = true)
    }

    /**
     * Merges a fresh store read with optimistic in-memory items still being written
     * ([inFlightIds]), so a refresh that races a Send never makes the new note vanish.
     */
    fun mergeWithInFlight(
        fetched: List<FeedbackItem>,
        current: List<FeedbackItem>,
        inFlightIds: Set<String>,
    ): List<FeedbackItem> {
        if (inFlightIds.isEmpty()) return fetched
        val fetchedIds = fetched.mapTo(HashSet()) { it.id }
        val pending = current.filter { it.id in inFlightIds && it.id !in fetchedIds }
        return if (pending.isEmpty()) fetched else FeedbackStore.sortNewestFirst(pending + fetched)
    }
}
