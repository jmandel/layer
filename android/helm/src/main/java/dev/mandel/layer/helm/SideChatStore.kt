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

internal fun ChatDb.deleteSide(chatId: String, sideId: String) = db {
    transact {
        for (table in listOf("side_messages", "side_threads"))
            delete(table, "chat_id=? and side_id=?", arrayOf(chatId, sideId))
    }
}
