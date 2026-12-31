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
            assertTrue(api["excerpt"].handler(args, null).data.getString("text").contains("Nell"))
            args.put("query", "Nell")
            suspend fun search() = api["search"].handler(args, null).data.getJSONArray("items")
            assertEquals(0, search().length())
            args.put("scope", "wholeBook")
            suspend fun errorCode() = (runCatching { search() }.exceptionOrNull() as AppApiError).code
            assertEquals("INDEX_INCOMPLETE", errorCode())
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
