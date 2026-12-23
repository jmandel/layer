@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)

package dev.mandel.layer.leaf.margin

import dev.mandel.layer.leaf.core.*
import dev.mandel.layer.leaf.db.LeafDb
import dev.mandel.layer.leaf.reader.Reader
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.readium.r2.shared.publication.services.content.Content
import org.readium.r2.shared.publication.services.content.content

// A unit is committed as a whole. Even an empty scan gets a row. Current text never goes
// through FTS, whose tokenizer, snippets and corpus statistics would include a future suffix.
class Index(private val db: LeafDb, private val id: String) {
    suspend fun prepare(reader: Reader, end: Int, progress: (Int) -> Unit) {
        val existing = db.readableDatabase.rawQuery("SELECT DISTINCT unit FROM block WHERE book=? AND unit<?",
            arrayOf(id,end.toString())).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getInt(0)) } }
        val order = reader.pub.readingOrder
        val repeated = order.groupingBy { it.url() }.eachCount()
        for (unit in (0 until end).reversed()) {
            currentCoroutineContext().ensureActive()
            if (unit !in existing) {
                val blocks = mutableListOf<String>()
                val buffer = StringBuilder()
                fun append(text: String) {
                    if (buffer.isNotEmpty()) buffer.append('\n')
                    buffer.append(text)
                    while (buffer.length >= 1800) {
                        val split = buffer.lastIndexOf(" ", 1799).takeIf { it > 900 } ?: 1799
                        val cut = if (buffer[split].isLowSurrogate()) split - 1 else split
                        blocks.add(buffer.substring(0, cut))
                        buffer.delete(0, cut)
                    }
                }
                if (reader.pdf != null) append(reader.pdf.file.text(unit))
                else {
                    val link = order[unit]
                    if (repeated[link.url()] == 1) {
                        val locator = requireNotNull(reader.pub.locatorFromLink(link))
                        val content = requireNotNull(reader.pub.content(locator)).iterator()
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val item = content.nextOrNull() ?: break
                            if (item.locator.href != locator.href) break
                            if (item is Content.TextElement) append(item.text)
                        }
                    }
                }
                if (blocks.isEmpty() || buffer.isNotEmpty()) blocks.add(buffer.toString())
                save(unit, blocks)
            }
            progress(end - unit)
        }
    }

    internal fun save(unit: Int, blocks: List<String>) = db.write(notify = false) {
        delete("block", "book=? AND unit=?", arrayOf(id,unit.toString()))
        for ((n, text) in blocks.withIndex()) {
            execSQL("INSERT INTO block(book,unit,ordinal,body) VALUES(?,?,?,?)", arrayOf<Any?>(id,unit,n,text))
            execSQL("INSERT INTO terms(docid,body) VALUES(last_insert_rowid(),?)", arrayOf<Any?>(text))
        }
    }

    fun recap(cut: Boundary): List<Block> = buildList {
        require(cut.selection.isEmpty())
        fun read(start: Int, order: String, limit: Int) {
            db.readableDatabase.rawQuery("""SELECT unit,ordinal,body FROM block
                WHERE book=? AND unit>=? AND unit<? AND body<>'' ORDER BY unit $order,ordinal $order LIMIT $limit""",
                arrayOf(id, start.toString(), cut.unit.toString())).use { cursor ->
                while (cursor.moveToNext()) add(Block(id, cursor.getInt(0), cursor.getInt(1), cursor.getString(2)))
            }
        }
        for (i in 0 until cut.unit step maxOf(1, cut.unit / 24)) read(i, "ASC", 1)
        read(0, "DESC", 6)
    }
}
