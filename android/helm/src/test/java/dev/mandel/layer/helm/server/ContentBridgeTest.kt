package dev.mandel.layer.helm.server

import android.database.MatrixCursor
import dev.mandel.layer.helm.JsSession
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ContentBridgeTest {
    @Test fun encodesTypedCursorRowsAndTruncatesCleanly() {
        val cursor = MatrixCursor(arrayOf("_id", "title", "score", "note", "photo"))
        cursor.addRow(arrayOf<Any?>(1L, "Call: Sam, Mom\nLine 2", 3.5, null, byteArrayOf(1, 2, 3, 4)))
        cursor.addRow(arrayOf<Any?>(2L, "Second row", 1.0, "ok", null))

        val full = JSONObject(ContentBridge.encodeCursor(cursor, 10, 65536))
        assertFalse(full.has("note"))
        val rows = full.getJSONArray("rows")
        assertEquals(2, rows.length())
        val first = rows.getJSONObject(0)
        assertEquals(1L, first.getLong("_id"))
        assertEquals("Call: Sam, Mom\nLine 2", first.getString("title"))
        assertEquals(3.5, first.getDouble("score"), 0.0001)
        assertTrue(first.isNull("note"))
        assertEquals("<blob 4 bytes>", first.getString("photo"))

        cursor.moveToPosition(-1)
        val limited = JSONObject(ContentBridge.encodeCursor(cursor, 1, 65536))
        assertEquals(1, limited.getJSONArray("rows").length())
        assertTrue(limited.getString("note").contains("Showing first 1 rows"))
    }

    @Test fun convertsJsonValuesIntoTypedContentValues() {
        val cv = ContentBridge.toContentValues(
            JSONObject()
                .put("calendar_id", 7)
                .put("dtstart", 1798827313649L)
                .put("title", "Call: Sam 'quoted'")
                .put("allDay", true)
                .put("weight", 2.5)
                .put("sync1", JSONObject.NULL)
        )
        assertEquals(7, cv.getAsInteger("calendar_id"))
        assertEquals(1798827313649L, cv.getAsLong("dtstart"))
        assertEquals("Call: Sam 'quoted'", cv.getAsString("title"))
        assertEquals(true, cv.getAsBoolean("allDay"))
        assertEquals(2.5, cv.getAsDouble("weight"), 0.0001)
        assertTrue(cv.containsKey("sync1"))
        assertNull(cv.get("sync1"))
    }

    @Test fun jsPreludeBridgesShRunAndContentVerbs() = runBlocking {
        val seen = mutableListOf<Pair<String, JSONObject>>()
        val js = JsSession({ java.io.File("src/main/assets/prelude.js").readText() }) { op, args ->
            seen += op to args
            when (op) {
                "shRun" -> "ok-out"
                "contentQuery" -> JSONObject().put("rows", JSONArray().put(JSONObject().put("_id", 42).put("title", "Call: Sam"))).toString()
                "contentInsert" -> JSONObject().put("uri", "content://com.android.calendar/events/42").put("id", "42").toString()
                "contentUpdate" -> JSONObject().put("updated", 1).toString()
                "contentDelete" -> JSONObject().put("deleted", 1).toString()
                else -> "{}"
            }
        }
        try {
            val out = js.run("""
                const a = sh.run(["settings", "get", "system", "screen_brightness"]);
                const b = sh.run("getprop", "persist.sys.timezone");
                const rows = content.query("content://com.android.calendar/calendars", {projection: ["_id", "title"], where: "_id=?", args: [42]});
                const ins = content.insert("content://com.android.calendar/events", {title: "Call: Sam"});
                const upd = content.update("content://com.android.calendar/events", {title: "Updated"}, {where: "_id=?", args: [42]});
                const del = content.delete("content://com.android.calendar/events", {where: "_id=?", args: [42]});
                print(JSON.stringify({a, b, rows, ins, upd, del}));
            """, 6000) {}
            assertFalse(out, js.failed)
            val parsed = JSONObject(out.trim())
            assertEquals("ok-out", parsed.getString("a"))
            assertEquals("ok-out", parsed.getString("b"))
            assertEquals(42, parsed.getJSONArray("rows").getJSONObject(0).getInt("_id"))
            assertEquals("42", parsed.getJSONObject("ins").getString("id"))
            assertEquals(1, parsed.getJSONObject("upd").getInt("updated"))
            assertEquals(1, parsed.getJSONObject("del").getInt("deleted"))
            assertEquals(listOf("shRun", "shRun", "contentQuery", "contentInsert", "contentUpdate", "contentDelete"), seen.map { it.first })
            assertEquals(listOf("getprop", "persist.sys.timezone"), (0 until 2).map { seen[1].second.getJSONArray("argv").getString(it) })
        } finally { js.close() }
    }
}
