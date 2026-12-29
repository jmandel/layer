package dev.mandel.layer.helm

import android.content.Context
import dev.mandel.layer.client.LayerClient
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Keeps chats, notes and learned skills the same on the owner's phones.
 *
 *   helm.chat/<id>     {title, updatedAt, leaf, entries}   every branch: what was said and which tools ran
 *   helm.note/<hash>   {text, at}
 *   helm.skill/<name>  {text, at}
 *
 * What tools returned stays on the phone it ran on. Everything here is
 * optional: without Layer, or when it's busy, Helm works from its own files.
 */
class Sync(ctx: Context, private val chats: Chats, private val store: Store, private val skills: Skills, private val idle: (chat: String, () -> Unit) -> Unit, private val drop: (chat: String) -> Unit) {
    private val app = ctx.applicationContext
    private val layer = LayerClient(app)
    private val prefs = app.getSharedPreferences("sync", Context.MODE_PRIVATE)

    /** One pass, both ways. Returns true if anything here changed. */
    @Synchronized
    fun run(running: Set<String>): Boolean {
        if (!LayerClient.isAvailable(app)) return false
        return runCatching { syncChats(running) or syncNotes() or syncSkills() }.getOrDefault(false)
    }

    @Synchronized fun deleted(coll: String, id: String) {
        // Remembered until Layer has it, so the next pass doesn't bring it back.
        prefs.edit().putStringSet("gone", gone() + "$coll/$id").apply()
    }

    @Synchronized fun purged(coll: String, id: String) {
        prefs.edit().putStringSet("gone", gone() + "$coll/$id").putStringSet("purge", purgeQueue() + "$coll/$id").apply()
    }

    private fun gone(): Set<String> = prefs.getStringSet("gone", emptySet()).orEmpty()
    private fun purgeQueue(): Set<String> = prefs.getStringSet("purge", emptySet()).orEmpty()

    private fun pushDeletes(coll: String) {
        val toPurge = purgeQueue()
        for (g in gone().filter { it.startsWith("$coll/") }) {
            val id = g.substringAfter('/')
            if (g in toPurge && coll == CHAT) {
                // Overwrite synced payload with an empty shell before deleting so Layer Trash does not retain messages.
                layer.set(coll, id, JSONObject().put("title", "").put("updatedAt", System.currentTimeMillis()).put("leaf", "").put("entries", JSONArray()))
            }
            layer.delete(coll, id)
            prefs.edit().putStringSet("gone", gone() - g).putStringSet("purge", purgeQueue() - g).apply()
        }
    }

    private fun syncChats(running: Set<String>): Boolean {
        pushDeletes(CHAT)
        val records = layer.listAllPaged(CHAT)
        val removed = layer.deleted(CHAT).associate { it.id to it.deletedAt }
        val local = chats.db.heads().map { it.id }.toSet()
        var changed = false
        for (id in local) {
            if (id in running) continue
            val c = chats.db.skeleton(id) ?: continue
            if (c.agent != null) continue
            val r = records.optJSONObject(id)
            if (r == null) {
                if ((removed[id] ?: 0) > c.updatedAt) { store.chat(id); idle(id) { drop(id) }; changed = true } else push(c)
                continue
            }
            syncChat(c, r, push = ::push) { update ->
                // Open first, since nobody can send while [idle] has them wait.
                store.chat(id)
                idle(id) { store.edit(id, f = update) }
                changed = true
            }
        }
        for (id in records.keys()) if (id !in local && id !in running && store.chat(id) == null) {
            store.add(chats.db.back(remote(id, records.getJSONObject(id)).numbered()))
            store.save(id)
            changed = true
        }
        return changed
    }

    private fun push(c: Chat) = layer.set(CHAT, c.id, JSONObject(shared(c)))

    private fun syncNotes(): Boolean {
        pushDeletes(NOTE)
        val remote = layer.listAllPaged(NOTE)
        val removed = layer.deleted(NOTE).map { it.id }.toSet()
        val local = chats.notes()
        val keep = local.filter { hash(it) !in removed || remote.has(hash(it)) }
        for (n in keep) if (!remote.has(hash(n))) layer.set(NOTE, hash(n), JSONObject().put("text", n).put("at", System.currentTimeMillis()))
        val here = keep.map(::hash).toSet()
        val new = remote.keys().asSequence().filter { it !in here }.map { remote.getJSONObject(it) }.sortedBy { it.optLong("at") }.map { it.optString("text") }.toList()
        val all = (keep + new).takeLast(Chats.NOTES_MAX)
        if (all == local) return false
        chats.setNotes(all)
        return true
    }

    private fun syncSkills(): Boolean {
        val before = skills.revision.value
        val legacy = gone().filter { it.startsWith("$SKILL/") }
        if (legacy.isNotEmpty()) {
            skills.migrateDeletes(legacy.map { it.substringAfter('/') }.toSet())
            prefs.edit().putStringSet("gone", gone() - legacy.toSet()).commit()
        }
        val policyRecords = layer.listAllPaged(SKILL_POLICY)
        val remotePolicies = HashMap<String, SkillPolicy>()
        for (name in policyRecords.keys()) {
            val r = policyRecords.getJSONObject(name)
            if (r.has("allowAgentUpdate")) {
                remotePolicies[name] = SkillPolicy(r.optBoolean("allowAgentUpdate", false), r.optLong("at"))
            }
        }
        for ((name, policy) in skills.reconcilePolicies(remotePolicies)) {
            if (!skills.stillPendingPolicy(name, policy)) continue
            layer.set(SKILL_POLICY, name, policy.json())
            skills.sentPolicy(name, policy)
        }
        val records = layer.listAllPaged(SKILL)
        val remote = layer.deleted(SKILL).associate { it.id to SkillVersion(null, it.deletedAt) }.toMutableMap()
        for (name in records.keys()) {
            val r = records.getJSONObject(name)
            val text = r.opt("text") as? String ?: continue
            remote[name] = SkillVersion(text, r.optLong("at"))
        }
        // Network IO never holds the editor's lock. Acknowledge only the revision sent.
        // Publish a renamed guide before dropping the old name, even on older Layer versions.
        for ((name, value) in skills.reconcile(remote).entries.sortedBy { it.value.text == null }) {
            if (!skills.stillPending(name, value)) continue
            if (value.text == null) layer.delete(SKILL, name)
            else layer.set(SKILL, name, value.json())
            skills.sent(name, value)
        }
        return skills.revision.value != before
    }

    private var described = false

    @Synchronized fun describe() {
        if (described) return
        runCatching {
            layer.describe(CHAT, "Helm", listOf("title"), emptyList())
            layer.describe(SKILL, "Helm", listOf("text"), emptyList())
            layer.describe(SKILL_POLICY, "Helm", emptyList(), emptyList())
            described = true
        }
    }

    companion object {
        const val CHAT = "helm.chat"
        const val NOTE = "helm.note"
        const val SKILL = "helm.skill"
        const val SKILL_POLICY = "helm.skillPolicy"
        private const val ENTRIES_MAX = 400

        fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

        /** Without what's between Helm and the model that works here. What came after that follows what came before it. */
        private fun common(c: Chat): Chat {
            val ours = c.entries.filter { it.kind == Entry.Kind.COMPACTION || it.tool?.name == Compactor.NAME }.associateBy { it.id }
            if (ours.isEmpty()) return c
            fun past(id: String?): String? { var at = id; while (at in ours) at = ours.getValue(at!!).parent; return at }
            return c.copy(entries = c.entries.filter { it.id !in ours }.map { if (it.parent in ours) it.copy(parent = past(it.parent)) else it }, leaf = past(c.leaf))
        }

        /** A chat as other phones see it: every branch, without what tools returned. */
        fun shared(chat: Chat): String {
            val c = common(chat)
            val kept = c.entries.takeLast(ENTRIES_MAX)
            // Keep only THINKING ancestors of visible entries, including chains of thoughts.
            val thoughts = kept.filter { it.kind == Entry.Kind.THINKING }.associateBy { it.id }
            val needed = mutableSetOf<String>()
            val entries = JSONArray()
            for (e in kept) {
                if (e.kind == Entry.Kind.THINKING) continue
                var parent = e.parent
                while (parent != null && parent in thoughts && needed.add(parent)) parent = thoughts.getValue(parent).parent
            }
            for (e in kept) {
                if (e.kind == Entry.Kind.THINKING && e.id !in needed) continue
                val tool = e.tool?.let { it.copy(state = it.state.kept(), output = "", pictures = emptyList(), shown = null) }
                entries.put(Chats.encode(e.copy(text = if (e.kind == Entry.Kind.THINKING) "" else e.text, carry = null, seen = "", tool = tool)))
            }
            return JSONObject().put("originRoutineId", c.originRoutineId).put("originRunId", c.originRunId)
                .put("title", c.title).put("updatedAt", c.updatedAt).put("leaf", c.leaf ?: "")
                .put("entries", entries).toString()
        }

        /** Decode in stored order. Timestamps need not increase in conversation order. */
        internal fun remote(id: String, r: JSONObject): Chat {
            val a = r.optJSONArray("entries") ?: JSONArray()
            return Chat(
                id, r.optString("title"),
                entries = List(a.length()) { Chats.entry(a.getJSONObject(it)).let { e -> e.copy(tool = e.tool?.copy(shown = null)) } },
                leaf = r.optString("leaf").ifEmpty { null },
                updatedAt = r.optLong("updatedAt"),
                originRoutineId = r.opt("originRoutineId") as? String,
                originRunId = r.opt("originRunId") as? String,
            )
        }

        internal fun syncChat(local: Chat, record: JSONObject, push: (Chat) -> Unit, edit: ((Chat) -> Chat) -> Unit) {
            val other = remote(local.id, record)
            val merged = merge(local, other)
            // Reapply to the full chat while idle, preserving local-only details.
            if (merged != local) edit { merge(it, other) }
            if (shared(merged) != shared(other)) push(merged)
        }

        fun merge(local: Chat, remote: JSONObject): Chat = merge(local, Sync.remote(local.id, remote))

        /** Both phones' entries. One both have keeps this phone's details, unless they couldn't be read here. */
        private fun merge(local: Chat, remote: Chat): Chat {
            val have = local.entries.associateBy { it.id }
            val incoming = remote.entries
            val boundaries = incoming.associate { it.id to it.routineRunId }
            val mine = local.entries.map { e -> boundaries[e.id]?.takeIf { e.routineRunId == null }?.let { e.copy(routineRunId = it) } ?: e }
            val theirs = incoming.filter { e -> have[e.id]?.let { it.standsIn && !e.standsIn } ?: true }
            val ids = theirs.map { it.id }.toSet()
            val newer = remote.updatedAt > local.updatedAt
            return local.copy(
                originRoutineId = local.originRoutineId ?: remote.originRoutineId,
                originRunId = local.originRunId ?: remote.originRunId,
                title = if (newer) remote.title else local.title,
                entries = if (theirs.isEmpty()) mine else (mine.filter { it.id !in ids } + theirs).sortedBy { it.at },
                leaf = if (newer) remote.leaf ?: local.leaf else local.leaf,
                updatedAt = maxOf(local.updatedAt, remote.updatedAt),
            ).numbered()
        }
    }
}
