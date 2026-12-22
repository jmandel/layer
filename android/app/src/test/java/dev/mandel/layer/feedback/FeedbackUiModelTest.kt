package dev.mandel.layer.feedback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            for (msg in listOf(send, del)) {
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
}
