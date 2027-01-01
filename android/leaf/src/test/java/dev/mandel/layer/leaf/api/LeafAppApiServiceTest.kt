package dev.mandel.layer.leaf.api

import android.os.ParcelFileDescriptor
import dev.mandel.layer.client.appapi.*
import dev.mandel.layer.leaf.LeafController
import dev.mandel.layer.leaf.epub
import dev.mandel.layer.leaf.margin.Index
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LeafAppApiServiceTest {
    @Test fun coldImportUpdateReadAndSearch() = runBlocking {
        val controller = LeafController(RuntimeEnvironment.getApplication())
        try {
            val api = AppApiRegistry().also { LeafApi(controller).register(it) }
            val file = epub(controller.app.cacheDir)
            suspend fun add() = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
                api["add"].handler(JSONObject(), it).data.getString("id")
            }
            val id = add()
            assertEquals(id, add())
            assertEquals(1, api["books"].handler(JSONObject(), null).data.getJSONArray("items").length())
            val args = JSONObject().put("id", id)
            assertTrue(api["update"].handler(args.put("finished", true), null).data.getBoolean("finished"))
            assertTrue(api["book"].handler(args, null).data.has("marks"))
            assertEquals(2, api["toc"].handler(args, null).data.getJSONArray("items").length())
            val ex1 = api["excerpt"].handler(JSONObject().put("id", id).put("maxChars", 4), null).data
            assertTrue(ex1.getBoolean("truncated"))
            val ex2 = api["excerpt"].handler(JSONObject().put("id", id).put("maxChars", 100).put("cursor", ex1.getString("nextCursor")), null).data
            assertTrue((ex1.getString("text") + ex2.getString("text")).contains("Nell"))
            args.put("query", "Nell")
            suspend fun search() = api["search"].handler(args, null).data.getJSONArray("items")
            suspend fun errorCode() = (runCatching { search() }.exceptionOrNull() as AppApiError).code
            // Default scope is wholeBook; unindexed book reports INDEX_INCOMPLETE.
            assertEquals("INDEX_INCOMPLETE", errorCode())
            // Explicit readSoFar with no saved place returns 0 hits.
            args.put("scope", "readSoFar")
            assertEquals(0, search().length())
            args.remove("scope")
            val index = Index(controller.db, id)
            index.save(0, listOf(""))
            index.save(1, listOf(""))
            assertEquals("NO_EXTRACTABLE_TEXT", errorCode())
            index.save(0, listOf("Nell opens the door"))
            assertEquals(1, search().length())
            controller.db.file(id).delete()
            assertEquals("NO_LOCAL_COPY", errorCode())
        } finally {
            controller.io.coroutineContext.job.cancelAndJoin()
            controller.db.close()
        }
    }
}
