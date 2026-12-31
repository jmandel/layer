package dev.mandel.layer.leaf

import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.leaf.core.*
import dev.mandel.layer.leaf.db.*
import dev.mandel.layer.leaf.sync.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

class MergeTest {
    @Test fun rewindJoinsBothHeadsDespiteClockSkew() {
        val before = mapOf("A" to 3L)
        val a = Branch("A", "8", 9000, before.advance("A"))
        val b = Branch("B", "3", 1, before.advance("B"))
        assertEquals(listOf(b,a), heads(listOf(a,b), "B"))
        val joined = a.copy(value = "3", vector = a.vector.advance("A", listOf(b.vector)))
        assertEquals(mapOf("A" to 5L, "B" to 1L), joined.vector)
        assertEquals(listOf(joined), heads(listOf(a,b,joined), "B"))
    }
    @Test fun independentFieldsAndFirstPull() {
        val key = Key(MARK,"m")
        val base = mapOf("ink" to "0", "note_a" to "mine")
        val local = Row(key, base + ("ink" to "2"), base, false, true, 4, 0)
        val remote = base + ("note_b" to "theirs")
        assertEquals(remote + ("ink" to "2"), reconcile(local,key,remote,false).fields)
        assertEquals(remote, reconcile(local.copy(base = null),key,remote,false).fields)
        assertTrue(reconcile(local,key,remote,true).removed)
    }
}

private class Fake : Gateway {
    val records = mutableMapOf<Key,Fields>()
    val trash = mutableMapOf<Key,Fields>()
    var sent = 0
    var fail = false
    var interrupt = false
    var during: () -> Unit = {}
    override fun page(collection: String, after: String?): LayerClient.ListPage {
        if (after != null && fail) error("Disconnected")
        val keys = records.keys.filter { it.collection == collection && it.id > after.orEmpty() }.sortedBy { it.id }
        val json = JSONObject()
        keys.firstOrNull()?.let { json.put(it.id, JSONObject(records[it]!!)) }
        return LayerClient.ListPage(json, keys.firstOrNull()?.id, keys.size > 1)
    }
    override fun deleted(collection: String) = trash.filterKeys { it.collection == collection }
        .map { LayerClient.Removed(it.key.id, 1, JSONObject(it.value)) }
    override fun send(batch: List<LayerClient.Write>) {
        during()
        for (write in batch) {
            sent++
            val key = Key(write.coll, write.id)
            val patch = write.fields
            if (patch == null) trash[key] = records.remove(key).orEmpty()
            else {
                trash.remove(key)
                records[key] = records[key].orEmpty() + patch.strings()
            }
        }
        if (interrupt) error("Lost acknowledgment")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExchangeTest {
    @Test fun pagedOfflineSync() {
        val app = RuntimeEnvironment.getApplication()
        LeafDb(app).use { db ->
            val gateway = Fake()
            val exchange = Exchange(db, gateway)
            val key = Key(BOOK, "a")
            val fields = mapOf("added" to "1", "title" to "A")
            gateway.records[key] = fields
            gateway.records[Key(BOOK, "b")] = fields
            gateway.fail = true
            assertTrue(runCatching { exchange.run() }.isFailure)
            assertTrue(db.rows(BOOK).isEmpty())
            gateway.fail = false
            exchange.run()
            assertEquals(2, db.rows(BOOK).size)
            assertEquals(0, gateway.sent)
            fun title(value: String) = db.write { db.change(key, mapOf("title" to value)) }
            title("B")
            gateway.during = { title("C") }
            exchange.run()
            assertTrue(db.get(key)!!.dirty)
            gateway.during = {}
            gateway.interrupt = true
            assertTrue(runCatching { exchange.run() }.isFailure)
            gateway.interrupt = false
            exchange.run()
            exchange.run()
            assertEquals(2, gateway.sent)
            assertEquals("C", gateway.records[key]!!["title"])
            title("D")
            gateway.trash[key] = gateway.records.remove(key)!!
            exchange.run()
            assertTrue(db.get(key)!!.removed)
            gateway.records[key] = gateway.trash.remove(key)!!
            exchange.run()
            assertFalse(db.get(key)!!.removed)
            assertEquals("C", db.get(key)!!.fields["title"])
        }
    }
}
