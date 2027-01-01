package dev.mandel.layer.helm

import org.json.JSONObject

internal val SIDE_SCHEMA = listOf(
    """create table if not exists side_threads(
        chat_id text not null, side_id text not null, title text not null, archived_at integer,
        draft text not null, draft_anchor text, unread integer not null, generation integer not null,
        created_at integer not null, updated_at integer not null, handoff text, usage text,
        primary key(chat_id, side_id)) without rowid""",
    """create table if not exists side_messages(
        chat_id text not null, side_id text not null, id text not null, ordinal integer not null,
        owner integer not null, text text not null, created_at integer not null, anchor text,
        snapshot_leaf text, status text, primary key(chat_id, side_id, id),
        unique(chat_id, side_id, ordinal)) without rowid""",
)

private fun SideAnchor.encode() = JSONObject().put("entry", entryId).put("turn", turnId)
    .put("text", selectedText).toString()

private fun anchor(raw: String?) = raw?.let {
    val a = JSONObject(it)
    SideAnchor(a.getString("entry"), a.optString("turn").ifEmpty { null }, a.getString("text"))
}

private fun SideUsage.encode() = JSONObject().put("model", model).put("input", input)
    .put("output", output).put("cached", cached).put("cost", cost).put("context", context)
    .put("finish", finish).toString()

private fun usage(raw: String?) = raw?.let {
    val u = JSONObject(it)
    SideUsage(u.getString("model"), u.getLong("input"), u.getLong("output"), u.getLong("cached"),
        if (u.has("cost")) u.getLong("cost") else null, u.getInt("context"), u.getString("finish"))
} ?: SideUsage()

internal fun ChatDb.sideThreads(chatId: String): List<SideThread> = db {
    transact {
        // A session loads once, before accepting sends. Never replay a pending request on restart.
        execSQL("update side_messages set status='Interrupted' where chat_id=? and status=?",
            arrayOf(chatId, STREAMING))
        val messages = large("""select side_id,id,owner,text,created_at,anchor,snapshot_leaf,status
            from side_messages where chat_id=? order by side_id,ordinal""", chatId) {
            getString(0) to SideMessage(getString(1), getInt(2) != 0, getString(3), getLong(4),
                anchor(getString(5)), getString(6), getString(7))
        }.groupBy({ it.first }, { it.second })
        large("""select side_id,title,archived_at,draft,draft_anchor,unread,generation,created_at,
            updated_at,handoff,usage from side_threads where chat_id=? order by updated_at desc""", chatId) {
            SideThread(chatId, getString(0), getString(1), if (isNull(2)) null else getLong(2),
                getString(3), anchor(getString(4)), getInt(5) != 0, getLong(6), getLong(7), getLong(8),
                getString(9), usage(getString(10)), messages[getString(0)].orEmpty())
        }
    }
}

/** Ordered on ChatDb's single writer. Messages are append-only except for a reply being retried. */
internal fun ChatDb.saveSide(thread: SideThread, before: SideThread? = null) = db {
    transact {
        with(thread) {
            execSQL("""insert or replace into side_threads
                (chat_id,side_id,title,archived_at,draft,draft_anchor,unread,generation,created_at,updated_at,handoff,usage)
                values(?,?,?,?,?,?,?,?,?,?,?,?)""", arrayOf<Any?>(chatId, sideId, title, archivedAt, draft,
                draftAnchor?.encode(), if (unread) 1 else 0, generation, createdAt, updatedAt, handoff, usage.encode()))
            if (messages !== before?.messages) messages.forEachIndexed { i, m ->
                if (before?.messages?.getOrNull(i) != m) execSQL("""insert or replace into side_messages
                    (chat_id,side_id,id,ordinal,owner,text,created_at,anchor,snapshot_leaf,status)
                    values(?,?,?,?,?,?,?,?,?,?)""", arrayOf<Any?>(chatId, sideId, m.id, i, if (m.owner) 1 else 0,
                    m.text, m.at, m.anchor?.encode(), m.snapshotLeaf, m.status))
            }
        }
    }
}

internal fun ChatDb.sideThread(chatId: String, sideId: String): SideThread? = db {
    transact {
        val thread = large("""select side_id,title,archived_at,draft,draft_anchor,unread,generation,created_at,
            updated_at,handoff,usage from side_threads where chat_id=? and side_id=?""", chatId, sideId) {
            SideThread(chatId, getString(0), getString(1), if (isNull(2)) null else getLong(2),
                getString(3), anchor(getString(4)), getInt(5) != 0, getLong(6), getLong(7), getLong(8),
                getString(9), usage(getString(10)))
        }.singleOrNull() ?: return@transact null
        val messages = large("""select id,owner,text,created_at,anchor,snapshot_leaf,status
            from side_messages where chat_id=? and side_id=? order by ordinal""", chatId, sideId) {
            SideMessage(getString(0), getInt(1) != 0, getString(2), getLong(3),
                anchor(getString(4)), getString(5), getString(6))
        }
        thread.copy(messages = messages)
    }
}

/** Bounded JSON snapshot of one owner-shared side chat, excluding drafts and in-flight/failed replies. */
internal fun SideThread.toSharedJson(maxBytes: Int = 65_536): JSONObject {
    val settled = messages.filter { it.status == null }
    val kept = mutableListOf<JSONObject>()
    var used = 0
    var truncated = false
    for (m in settled.asReversed()) {
        val item = JSONObject()
            .put("role", if (m.owner) "owner" else "side")
            .put("text", m.text)
            .put("at", m.at)
            .apply { m.anchor?.selectedText?.takeIf(String::isNotBlank)?.let { put("quote", it) } }
        val size = item.toString().toByteArray().size + 2
        if (kept.isNotEmpty() && used + size > maxBytes) {
            truncated = true
            break
        }
        kept += item
        used += size
    }
    val arr = org.json.JSONArray()
    for (item in kept.asReversed()) arr.put(item)
    return JSONObject()
        .put("id", sideId)
        .put("title", title)
        .put("messages", arr)
        .put("truncated", truncated)
}

internal fun ChatDb.sideThreadById(sideId: String): SideThread? = db {
    transact {
        val thread = large("""select chat_id,side_id,title,archived_at,draft,draft_anchor,unread,generation,created_at,
            updated_at,handoff,usage from side_threads where side_id=? order by updated_at desc limit 1""", sideId) {
            SideThread(getString(0), getString(1), getString(2), if (isNull(3)) null else getLong(3),
                getString(4), anchor(getString(5)), getInt(6) != 0, getLong(7), getLong(8), getLong(9),
                getString(10), usage(getString(11)))
        }.singleOrNull() ?: return@transact null
        val messages = large("""select id,owner,text,created_at,anchor,snapshot_leaf,status
            from side_messages where chat_id=? and side_id=? order by ordinal""", thread.chatId, sideId) {
            SideMessage(getString(0), getInt(1) != 0, getString(2), getLong(3),
                anchor(getString(4)), getString(5), getString(6))
        }
        thread.copy(messages = messages)
    }
}

internal fun ChatDb.listSideThreads(chatId: String? = null, limit: Int = 50): List<SideThread> = db {
    val sql = if (chatId != null)
        """select chat_id,side_id,title,archived_at,draft,draft_anchor,unread,generation,created_at,
            updated_at,handoff,usage from side_threads where chat_id=? order by updated_at desc limit ?"""
    else
        """select chat_id,side_id,title,archived_at,draft,draft_anchor,unread,generation,created_at,
            updated_at,handoff,usage from side_threads order by updated_at desc limit ?"""
    val args = if (chatId != null) arrayOf(chatId, limit.toString()) else arrayOf(limit.toString())
    large(sql, *args) {
        SideThread(getString(0), getString(1), getString(2), if (isNull(3)) null else getLong(3),
            getString(4), anchor(getString(5)), getInt(6) != 0, getLong(7), getLong(8), getLong(9),
            getString(10), usage(getString(11)))
    }
}

internal fun ChatDb.deleteSide(chatId: String, sideId: String) = db {
    transact {
        for (table in listOf("side_messages", "side_threads"))
            delete(table, "chat_id=? and side_id=?", arrayOf(chatId, sideId))
    }
}
