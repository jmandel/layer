package dev.mandel.layer.feedback

/**
 * Pure, Android-free helpers behind [FeedbackActivity]: context labels, context stripping,
 * launch-origin detection, and plain-English error copy (§6). Unit-tested in `FeedbackUiModelTest`.
 */
object FeedbackUiModel {
    const val STATUS_LABEL_OPEN = "Open"
    const val STATUS_LABEL_FIXED = "Fixed"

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
     * True when another app (Pods, Codes, Reed…) opened feedback, so Send should return to it.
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
    )

    fun statusLabel(item: FeedbackItem): String =
        if (item.isResolved) STATUS_LABEL_FIXED else STATUS_LABEL_OPEN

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

    /** Plain-English copy when saved feedback can't be read. */
    const val LOAD_ERROR_MESSAGE = "Couldn't read your saved feedback."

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
