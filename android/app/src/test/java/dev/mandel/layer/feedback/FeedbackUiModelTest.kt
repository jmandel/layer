package dev.mandel.layer.feedback

import dev.mandel.layer.client.feedback.CapturePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackUiModelTest {
    private val podsCtx = FeedbackLaunchContext(
        appName = "Pods",
        appPackage = "dev.mandel.layer.pods",
        appVersion = "0.3",
        screen = "EpisodePage",
        folded = true,
        dark = true,
    )

    private fun item(id: String, createdAtMs: Long, status: String = FeedbackItem.STATUS_OPEN) = FeedbackItem(
        id = id,
        appName = "Pods",
        appPackage = "dev.mandel.layer.pods",
        appVersion = "0.3",
        screen = "",
        folded = false,
        dark = false,
        text = "note $id",
        status = status,
        createdAtMs = createdAtMs,
    )

    @Test
    fun contextLabelJoinsAppScreenPostureAndTheme() {
        assertEquals("Pods · EpisodePage · Folded · Dark", FeedbackUiModel.contextLabel(podsCtx))
    }

    @Test
    fun contextLabelOmitsBlankScreen() {
        val ctx = podsCtx.copy(screen = "  ", folded = false, dark = false)
        assertEquals("Pods · Unfolded · Light", FeedbackUiModel.contextLabel(ctx))
    }

    @Test
    fun externalLaunchOnlyForOtherPackages() {
        assertTrue(FeedbackUiModel.isExternalLaunch(podsCtx, "dev.mandel.layer"))
        assertFalse(FeedbackUiModel.isExternalLaunch(podsCtx.copy(appPackage = "dev.mandel.layer"), "dev.mandel.layer"))
        assertFalse(FeedbackUiModel.isExternalLaunch(podsCtx.copy(appPackage = ""), "dev.mandel.layer"))
    }

    @Test
    fun buildItemKeepsContextWhenIncluded() {
        val built = FeedbackUiModel.buildItem("id1", "  Scrub bar is tight.  ", podsCtx, includeContext = true, nowMs = 42L)
        assertEquals("Pods", built.appName)
        assertEquals("dev.mandel.layer.pods", built.appPackage)
        assertEquals("0.3", built.appVersion)
        assertEquals("EpisodePage", built.screen)
        assertTrue(built.folded)
        assertTrue(built.dark)
        assertEquals("Scrub bar is tight.", built.text)
        assertEquals(FeedbackItem.STATUS_OPEN, built.status)
        assertEquals(42L, built.createdAtMs)
    }

    @Test
    fun buildItemClearsAllContextWhenExcluded() {
        val built = FeedbackUiModel.buildItem("id1", "Private note", podsCtx, includeContext = false, nowMs = 42L)
        assertEquals("", built.appName)
        assertEquals("", built.appPackage)
        assertEquals("", built.appVersion)
        assertEquals("", built.screen)
        assertFalse(built.folded)
        assertFalse(built.dark)
        assertEquals("Private note", built.text)
    }

    @Test
    fun statusLabels() {
        assertEquals("Open", FeedbackUiModel.statusLabel(item("a", 1L)))
        assertEquals("Fixed", FeedbackUiModel.statusLabel(item("a", 1L, status = "RESOLVED")))
    }

    @Test
    fun errorMessagesNeverLeakRawExceptionText() {
        val ugly = listOf(
            IllegalStateException("java.io.IOException: CLEARTEXT communication to 100.64.0.1 not permitted"),
            RuntimeException("go: node.set: sqlite3: database is locked (SQLITE_BUSY)"),
            NullPointerException(),
            null,
        )
        for (e in ugly) {
            val send = FeedbackUiModel.sendErrorMessage(e)
            val del = FeedbackUiModel.deleteErrorMessage(e)
            val key = FeedbackUiModel.mailboxKeyErrorMessage(e)
            for (msg in listOf(send, del, key)) {
                assertFalse(msg, msg.contains("CLEARTEXT"))
                assertFalse(msg, msg.contains("sqlite", ignoreCase = true))
                assertFalse(msg, msg.contains("Exception"))
            }
        }
        assertEquals(
            "Couldn't save your feedback. Your note is still here, so you can try again.",
            FeedbackUiModel.sendErrorMessage(ugly[1]),
        )
    }

    @Test
    fun notSetUpErrorGetsSetupCopy() {
        val e = IllegalStateException("Layer isn't set up on this phone yet.")
        assertTrue(FeedbackUiModel.sendErrorMessage(e).startsWith("Layer isn't set up on this phone yet"))
        assertTrue(FeedbackUiModel.deleteErrorMessage(e).startsWith("Layer isn't set up on this phone yet"))
        assertTrue(FeedbackUiModel.mailboxKeyErrorMessage(e).startsWith("Layer isn't set up on this phone yet"))
    }

    @Test
    fun rejectedMailboxKeyAsksForAFreshCopyWithoutRawDetails() {
        val e = IllegalArgumentException("Encryption key failed validation: malformed recipient: bech32")
        assertEquals(
            "This key didn't pass Layer's check, so it wasn't saved. Copy it again from your desktop.",
            FeedbackUiModel.mailboxKeyErrorMessage(e),
        )
    }

    @Test
    fun mergeKeepsOptimisticInFlightItemsNewestFirst() {
        val fetched = listOf(item("b", 20L), item("a", 10L))
        val optimistic = item("c", 30L)
        val merged = FeedbackUiModel.mergeWithInFlight(fetched, listOf(optimistic) + fetched, setOf("c"))
        assertEquals(listOf("c", "b", "a"), merged.map { it.id })
    }

    @Test
    fun mergePrefersStoredCopyOnceWritten() {
        val stored = item("c", 30L).copy(reply = "Fixed in 0.4")
        val merged = FeedbackUiModel.mergeWithInFlight(listOf(stored), listOf(item("c", 30L)), setOf("c"))
        assertEquals(listOf(stored), merged)
    }

    @Test
    fun mergeWithoutInFlightReturnsFetched() {
        val fetched = listOf(item("b", 20L))
        assertEquals(fetched, FeedbackUiModel.mergeWithInFlight(fetched, listOf(item("x", 99L)), emptySet()))
    }

    @Test
    fun returnLabelFallsBack() {
        assertEquals("Pods", FeedbackUiModel.returnLabel(podsCtx))
        assertEquals("the app", FeedbackUiModel.returnLabel(podsCtx.copy(appName = " ")))
    }

    // ---- Composer attachments ----

    private val shot = FeedbackScreenshot(bytes = byteArrayOf(1, 2, 3), width = 591, height = 1280)
    private val stateMap = (1..12).associate { "key_$it" to "v$it" }
    private val log = LogPart(text = "W Pods: slow\nW Pods: slower", lines = 48, warnings = 2)
    private val ready = CaptureUi(
        shot = AttachmentPartState.Ready(shot),
        state = AttachmentPartState.Ready(stateMap),
        log = AttachmentPartState.Ready(log),
    )

    @Test
    fun readyChipsDescribeEachPart() {
        val chips = FeedbackUiModel.chips(ready)
        assertEquals(listOf("Screenshot", "State · 12 fields", "Logs · 48 lines · 2 warnings"), chips.map { it.label })
        assertTrue(chips.all { it.status == ChipStatus.INCLUDED })
    }

    @Test
    fun chipCountsAreSingularAndOmitZeroWarnings() {
        val chips = FeedbackUiModel.chips(
            CaptureUi(
                state = AttachmentPartState.Ready(mapOf("tab" to "Home")),
                log = AttachmentPartState.Ready(LogPart("x", lines = 1, warnings = 0)),
            ),
        )
        assertEquals(listOf("State · 1 field", "Logs · 1 line"), chips.map { it.label })
        assertEquals(
            "Logs · 3 lines · 1 warning",
            FeedbackUiModel.chips(CaptureUi(log = AttachmentPartState.Ready(LogPart("x", 3, 1)))).single().label,
        )
    }

    @Test
    fun pendingAndUnavailablePartsSaySo() {
        val capture = CaptureUi(shot = AttachmentPartState.Pending, log = AttachmentPartState.Unavailable)
        val chips = FeedbackUiModel.chips(capture)
        assertEquals(listOf(ChipStatus.PENDING, ChipStatus.UNAVAILABLE), chips.map { it.status })
        assertEquals(listOf("Adding…", "Not available"), chips.map { it.detail })
        assertTrue(capture.awaitingIncluded)
        assertNull(capture.payload(includeContext = true))
    }

    @Test
    fun noCaptureMeansNoChipsNoNoteNoPayload() {
        val none = CaptureUi()
        assertFalse(none.hasParts)
        assertTrue(FeedbackUiModel.chips(none).isEmpty())
        assertNull(FeedbackUiModel.withheldNote(none, "Layer"))
        assertNull(none.payload(includeContext = true))
    }

    @Test
    fun removeKeepsChipInPlaceAndRestoreBringsTheSamePartBack() {
        val removed = ready.remove(AttachmentKind.STATE)
        val chips = FeedbackUiModel.chips(removed)
        assertEquals(AttachmentKind.entries.toList(), chips.map { it.kind })
        assertEquals(ChipStatus.REMOVED, chips[1].status)
        assertEquals("State · 12 fields", chips[1].label)
        assertEquals(ready, removed.restore(AttachmentKind.STATE))
    }

    @Test
    fun payloadHoldsOnlyIncludedReadyParts() {
        assertEquals(FeedbackAttachmentPayload(shot, stateMap, log.text), ready.payload(includeContext = true))
        assertEquals(
            FeedbackAttachmentPayload(screenshot = null, state = stateMap, log = log.text),
            ready.remove(AttachmentKind.SHOT).payload(includeContext = true),
        )
        assertEquals(
            FeedbackAttachmentPayload(screenshot = shot, state = emptyMap(), log = null),
            ready.copy(state = AttachmentPartState.Pending, log = AttachmentPartState.Unavailable)
                .payload(includeContext = true),
        )
    }

    @Test
    fun payloadIsNullWhenEverythingIsRemovedOrContextIsOff() {
        val none = AttachmentKind.entries.fold(ready) { c, kind -> c.remove(kind) }
        assertNull(none.payload(includeContext = true))
        assertNull(ready.payload(includeContext = false))
    }

    @Test
    fun sendDoesNotWaitForRemovedParts() {
        val capture = ready.copy(shot = AttachmentPartState.Pending)
        assertTrue(capture.awaitingIncluded)
        assertFalse(capture.remove(AttachmentKind.SHOT).awaitingIncluded)
        assertFalse(ready.awaitingIncluded)
    }

    @Test
    fun vaultAppsShowOnePrivacyLineAndNeverChipsOrPayload() {
        // Even if parts somehow arrived, nothing is shown or attached.
        val vault = ready.copy(withheld = CaptureWithheld.VAULT)
        assertEquals("Debug info withheld for Pass", FeedbackUiModel.withheldNote(vault, "Pass"))
        assertTrue(FeedbackUiModel.chips(vault).isEmpty())
        assertNull(vault.payload(includeContext = true))
    }

    @Test
    fun vaultPackageIsWithheldEvenWithoutTheExtra() {
        assertEquals(CaptureWithheld.VAULT, FeedbackUiModel.withheldReason(null, "dev.mandel.layer.pass"))
        assertEquals(CaptureWithheld.VAULT, FeedbackUiModel.withheldReason(CapturePolicy.WITHHELD_SECURE, "dev.mandel.layer.totp"))
        assertEquals(CaptureWithheld.VAULT, FeedbackUiModel.withheldReason(CapturePolicy.WITHHELD_VAULT, ""))
        assertEquals(CaptureWithheld.SECURE, FeedbackUiModel.withheldReason(CapturePolicy.WITHHELD_SECURE, podsCtx.appPackage))
        assertEquals(CaptureWithheld.NONE, FeedbackUiModel.withheldReason(null, podsCtx.appPackage))
    }

    @Test
    fun secureNoteOnlyClaimsWhatWasActuallyWithheld() {
        val stateOnly = CaptureUi(withheld = CaptureWithheld.SECURE, state = AttachmentPartState.Ready(stateMap))
        assertEquals(
            "Protected screen, so no screenshot or logs were taken.",
            FeedbackUiModel.withheldNote(stateOnly, "Pods"),
        )
        assertEquals(listOf(AttachmentKind.STATE), FeedbackUiModel.chips(stateOnly).map { it.kind })
        assertNotNull(stateOnly.payload(includeContext = true))
        assertEquals(
            "Protected screen, so no screenshot was taken.",
            FeedbackUiModel.withheldNote(stateOnly.copy(log = AttachmentPartState.Ready(log)), "Pods"),
        )
    }

    // ---- Delivery ----

    private fun delivering(state: FeedbackDeliveryState, error: String? = null) =
        item("a", 1L).copy(deliveryState = state, syncError = error)

    @Test
    fun deliveryBadges() {
        fun label(state: FeedbackDeliveryState) = FeedbackUiModel.statusLabel(delivering(state))
        assertEquals("Queued offline", label(FeedbackDeliveryState.QUEUED_OFFLINE))
        assertEquals("Waiting for mailbox setup", label(FeedbackDeliveryState.WAITING_KEY))
        assertEquals("Couldn't send", label(FeedbackDeliveryState.FAILED))
        assertEquals("Open", label(FeedbackDeliveryState.SENT))
        val waiting = FeedbackUiModel.delivery(delivering(FeedbackDeliveryState.WAITING_KEY))
        assertTrue(waiting.detail!!.contains("layer feedback init --publish"))
        assertEquals(DeliveryAction.SETUP_KEY, waiting.action)
        assertEquals("Set up key", waiting.action?.label)
        assertEquals(
            DeliveryAction.SYNC,
            FeedbackUiModel.delivery(delivering(FeedbackDeliveryState.QUEUED_OFFLINE)).action,
        )
    }

    @Test
    fun sentReportsHaveNoDetailOrAction() {
        val open = FeedbackUiModel.delivery(item("a", 1L))
        assertEquals(DeliveryUi("Open", BadgeTone.NEUTRAL), open)
        val fixed = FeedbackUiModel.delivery(item("a", 1L, status = FeedbackItem.STATUS_RESOLVED))
        assertEquals(DeliveryUi("Fixed", BadgeTone.DONE), fixed)
    }

    @Test
    fun sendingNeedsLiveEvidenceSoItCanNeverStick() {
        val queued = delivering(FeedbackDeliveryState.QUEUED_OFFLINE)
        assertEquals("Sending…", FeedbackUiModel.delivery(queued, uploadingIds = setOf("a")).label)
        val sending = delivering(FeedbackDeliveryState.SENDING)
        assertEquals("Sending…", FeedbackUiModel.delivery(sending, syncing = true).label)
        assertEquals("Queued offline", FeedbackUiModel.delivery(sending, syncing = false).label)
        // A stale uploading ID never downgrades a confirmed or rejected report.
        assertEquals("Open", FeedbackUiModel.delivery(item("a", 1L), uploadingIds = setOf("a")).label)
        assertEquals(
            "Couldn't send",
            FeedbackUiModel.delivery(delivering(FeedbackDeliveryState.FAILED), uploadingIds = setOf("a")).label,
        )
    }

    @Test
    fun failureDetailIsPlainEnglishForEveryEngineError() {
        assertEquals(
            "Report exceeded server size limit.",
            FeedbackUiModel.failureDetail(FeedbackMailboxEngine.permanentErrorMessage(413, "")),
        )
        val errors = listOf(400, 409, 413, 422, 418).map { FeedbackMailboxEngine.permanentErrorMessage(it, "{}") } +
            listOf(null, "", "Corrupt queued feedback payload", "java.io.IOException: HTTP 500 https://peer/v1")
        for (e in errors) {
            val detail = FeedbackUiModel.failureDetail(e)
            assertTrue(detail, detail.endsWith(".") && detail.length > 10)
            assertFalse(detail, Regex("\\d{3}|Exception|http|Could not deliver", RegexOption.IGNORE_CASE).containsMatchIn(detail))
        }
    }

    @Test
    fun retryDropsAttachmentsOnlyWhenTheyCausedTheRejection() {
        val att = FeedbackAttachmentSummary(shotWidth = 591, shotHeight = 1280, shotBytes = 9)
        fun action(status: Int, withAtt: Boolean) = FeedbackUiModel.delivery(
            delivering(FeedbackDeliveryState.FAILED, FeedbackMailboxEngine.permanentErrorMessage(status, ""))
                .copy(att = att.takeIf { withAtt }, blobPresent = withAtt),
        ).action
        assertEquals(DeliveryAction.RESEND_WITHOUT_ATTACHMENTS, action(413, withAtt = true))
        assertEquals(DeliveryAction.RESEND_WITHOUT_ATTACHMENTS, action(422, withAtt = true))
        assertEquals(DeliveryAction.RESEND, action(413, withAtt = false))
        assertEquals(DeliveryAction.RESEND, action(409, withAtt = true))
    }

    @Test
    fun resendCopyKeepsTheNoteButStartsAFreshDelivery() {
        val failed = delivering(FeedbackDeliveryState.FAILED, "x").copy(blobPresent = true, serverHasAttachments = true)
        val copy = FeedbackUiModel.resendCopy(failed, "b")
        assertNotEquals(failed.id, copy.id)
        assertEquals(failed.text, copy.text)
        assertEquals(failed.appPackage, copy.appPackage)
        assertEquals(failed.createdAtMs, copy.createdAtMs)
        assertEquals(FeedbackDeliveryState.QUEUED_OFFLINE, copy.deliveryState)
        assertNull(copy.syncError)
        assertFalse(copy.blobPresent || copy.serverHasAttachments)
    }

    @Test
    fun aNewNoteIsNeverShownAsDeliveredBeforeItLeaves() {
        val built = FeedbackUiModel.buildItem("id1", "Note", podsCtx, includeContext = true, nowMs = 42L)
        assertEquals("Queued offline", FeedbackUiModel.statusLabel(built))
    }

    // ---- Saved report attachments ----

    private val fullAtt = FeedbackAttachmentSummary(
        shotWidth = 591, shotHeight = 1280, shotBytes = 71_204, stateBytes = 812, logLines = 84, logErrCount = 3,
    )

    @Test
    fun reportAttachmentsListOnlySentParts() {
        val full = item("a", 1L).copy(att = fullAtt, blobPresent = true)
        assertEquals(ReportAttachmentsUi("Screenshot · State · Logs"), FeedbackUiModel.reportAttachments(full))
        val logsOnly = full.copy(att = FeedbackAttachmentSummary(logLines = 4))
        assertEquals("Logs", FeedbackUiModel.reportAttachments(logsOnly)?.label)
        assertNull(FeedbackUiModel.reportAttachments(item("a", 1L)))
        // Local copy gone and the mailbox has none: promise nothing.
        assertNull(FeedbackUiModel.reportAttachments(full.copy(blobPresent = false)))
    }

    @Test
    fun evictedAttachmentsShowAQuietNote() {
        val evicted = item("a", 1L).copy(att = fullAtt, attachmentsEvicted = true)
        assertEquals(
            ReportAttachmentsUi(note = "Debug attachments cleared"),
            FeedbackUiModel.reportAttachments(evicted),
        )
        // The phone's copy stays viewable and removable.
        val local = FeedbackUiModel.reportAttachments(evicted.copy(blobPresent = true))!!
        assertEquals("Screenshot · State · Logs", local.label)
        assertTrue(local.note!!.startsWith("Debug attachments cleared"))
    }

    @Test
    fun mailboxOnlyAttachmentsCanStillBeOpenedToRemove() {
        val remote = item("a", 1L).copy(att = fullAtt, serverHasAttachments = true)
        assertEquals("Attachments in mailbox", FeedbackUiModel.reportAttachments(remote)?.label)
    }

    @Test
    fun removingAttachmentsKeepsTheReport() {
        val before = item("a", 1L).copy(att = fullAtt, blobPresent = true, serverHasAttachments = true, reply = "ok")
        val after = FeedbackUiModel.withoutAttachments(before)
        assertNull(FeedbackUiModel.reportAttachments(after))
        assertEquals(before.text, after.text)
        assertEquals(before.reply, after.reply)
        assertEquals(before.deliveryState, after.deliveryState)
    }

    // ---- Freshness and replies ----

    @Test
    fun freshnessNeverLosesTheLastGoodCheck() {
        val now = 10L * 3_600_000L
        val threeHoursAgo = now - 3L * 3_600_000L
        fun label(synced: Long?, checking: Boolean = false, failed: Boolean = false) =
            FeedbackUiModel.freshnessLabel(now, synced, checking, failed)
        assertEquals("Checked just now", label(now))
        assertEquals("Checked 3 h ago", label(threeHoursAgo))
        assertEquals("Checking for replies…", label(threeHoursAgo, checking = true))
        assertEquals("Couldn't check. Last checked 3 h ago", label(threeHoursAgo, failed = true))
        assertEquals("Couldn't reach your mailbox", label(null, failed = true))
        assertEquals("Not checked yet", label(null))
        assertEquals("Not checked yet", label(0L))
    }

    @Test
    fun replyHeadingUsesReplyTimeWhenKnown() {
        val now = 3_600_000L
        val replied = item("a", 1L).copy(reply = "Done", repliedAtMs = now - 5 * 60_000L)
        assertEquals("Verified agent reply · 5 min ago", FeedbackUiModel.replyHeading(replied, now))
        assertEquals("Verified agent reply", FeedbackUiModel.replyHeading(item("a", 1L), now))
    }

    @Test
    fun reportWithoutLocalTextSaysSo() {
        assertEquals("note a", FeedbackUiModel.reportText(item("a", 1L)))
        assertTrue(FeedbackUiModel.reportText(item("a", 1L).copy(text = "")).contains("isn't on this phone"))
    }
}
