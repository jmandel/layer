package dev.mandel.layer

import androidx.work.ListenableWorker
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NightlyAndPagingTest {

    @Test
    fun nightlyBtSyncFallsBackSmoothlyWhenForegroundPromotionRefused() = runBlocking {
        var syncRan = false
        val recorded = mutableListOf<String>()

        val result = runNightlyBtSync(
            hasDevice = { true },
            joined = { true },
            isPlugged = { true },
            tryPromoteForeground = {
                throw IllegalStateException("startForegroundService() not allowed due to mAllowStartForeground false")
            },
            runSync = { syncRan = true },
            recordBt = { recorded += it },
        )

        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue("BT sync must still run inside worker when FGS is refused", syncRan)
        assertTrue("must not record nightly error on FGS refusal", recorded.isEmpty())
    }

    @Test
    fun nightlyBtSyncSkipsWhenNotCharging() = runBlocking {
        var syncRan = false
        val recorded = mutableListOf<String>()

        val result = runNightlyBtSync(
            hasDevice = { true },
            joined = { true },
            isPlugged = { false },
            tryPromoteForeground = { error("should not promote when not charging") },
            runSync = { syncRan = true },
            recordBt = { recorded += it },
        )

        assertEquals(ListenableWorker.Result.success(), result)
        assertFalse(syncRan)
        assertEquals(listOf("nightly skipped: not charging"), recorded)
    }

    @Test
    fun buildListPagePaginatesDeterministicallyUnderByteBudget() {
        val store = linkedMapOf(
            "z-last" to """{"v":"${"x".repeat(40)}"}""",
            "a-first" to """{"v":"${"a".repeat(40)}"}""",
            "m-mid" to """{"v":"${"m".repeat(40)}"}""",
            "b-second" to """{"v":"${"b".repeat(40)}"}""",
            "c-filtered" to "",
        )

        val collected = linkedMapOf<String, String>()
        var cursor: String? = null
        var pages = 0
        while (true) {
            val page = LayerProvider.buildListPage(
                ids = store.keys.toList(),
                afterId = cursor,
                maxBytes = 100, // fits ~1 record per page
                readFilteredJson = { id -> store[id]?.takeIf { it.isNotEmpty() } },
            )
            pages++
            for (k in page.records.keys()) {
                collected[k] = page.records.getJSONObject(k).getString("v")
            }
            if (!page.hasMore) {
                assertNull(page.nextAfterId)
                break
            }
            cursor = page.nextAfterId
            assertTrue("cursor must advance", cursor != null)
        }

        assertEquals(4, pages)
        assertEquals(listOf("a-first", "b-second", "m-mid", "z-last"), collected.keys.toList())
        assertEquals("a".repeat(40), collected["a-first"])
        assertEquals("x".repeat(40), collected["z-last"])
    }

    @Test
    fun buildListPageMakesForwardProgressOnOversizedSingleRecord() {
        val big = """{"body":"${"q".repeat(500)}"}"""
        val page = LayerProvider.buildListPage(
            ids = listOf("a", "b"),
            afterId = null,
            maxBytes = 50,
            readFilteredJson = { big },
        )
        assertEquals(1, page.records.length())
        assertTrue(page.records.has("a"))
        assertTrue(page.hasMore)
        assertEquals("a", page.nextAfterId)

        val page2 = LayerProvider.buildListPage(
            ids = listOf("a", "b"),
            afterId = page.nextAfterId,
            maxBytes = 50,
            readFilteredJson = { big },
        )
        assertEquals(1, page2.records.length())
        assertTrue(page2.records.has("b"))
        assertFalse(page2.hasMore)
        assertNull(page2.nextAfterId)
    }
}
