package dev.mandel.layer.leaf

import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.leaf.core.*
import dev.mandel.layer.leaf.db.*
import dev.mandel.layer.leaf.margin.Index
import dev.mandel.layer.leaf.sync.Exchange
import dev.mandel.layer.leaf.sync.Gateway
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.measureTimeMillis

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScaleTest {
    @Test fun readsAndWritesDuringStalledPullAndIndexing() {
        val app = RuntimeEnvironment.getApplication()
        LeafDb(app).use { db ->
            val key = Key(BOOK,"1".repeat(64))
            db.write { db.change(key,mapOf("title" to "River","added" to "1")) }
            val blocked = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val gateway = object : Gateway {
                override fun page(collection: String, after: String?): LayerClient.ListPage {
                    blocked.countDown()
                    check(resume.await(60,TimeUnit.SECONDS))
                    return LayerClient.ListPage(JSONObject(),null,false)
                }
                override fun deleted(collection: String) = emptyList<LayerClient.Removed>()
                override fun send(batch: List<LayerClient.Write>) = Unit
            }
            runBlocking {
                val pull = launch(Dispatchers.IO) { Exchange(db,gateway).run() }
                assertTrue(blocked.await(5,TimeUnit.SECONDS))
                try {
                    val index = Index(db,key.id)
                    val block = "Nell and the river. ".repeat(88)
                    val blocks = List(60) { block }
                    val start = CompletableDeferred<Unit>()
                    val work = launch(Dispatchers.IO) {
                        repeat(1000) {
                            index.save(it,blocks)
                            if (it == 8) start.complete(Unit)
                        }
                    }
                    start.await()
                    val reads = mutableListOf<Long>()
                    val writes = mutableListOf<Long>()
                    repeat(16) { turn ->
                        reads += measureTimeMillis { assertEquals("River",db.library().single().title) }
                        writes += measureTimeMillis {
                            db.savePlace(key.id,Branch(db.writer,"page $turn",0,mapOf(db.writer to turn.toLong())))
                        }
                    }
                    work.join()
                    assertEquals("page 15",db.library().single().current!!.value)
                    db.readableDatabase.rawQuery("SELECT count(*),sum(length(body)) FROM block",null).use {
                        it.moveToFirst()
                        assertEquals(60000,it.getInt(0))
                        assertTrue(it.getLong(1) >= 100000000)
                        println("Leaf fixture · ${it.getLong(1)} bytes · reads ${reads.sorted()} ms · writes ${writes.sorted()} ms")
                    }
                    val evidence = index.evidence(Boundary(999,selection = "Nell"),Question.Who)
                    assertTrue(evidence.previous.isNotEmpty())
                    assertTrue(evidence.previous.all { it.unit < 999 })
                } finally { resume.countDown() }
                pull.join()
            }
        }
    }
}
