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
        val remote = layer.listAllPaged(CHAT)
        val removed = layer.deleted(CHAT).associate { it.id to it.deletedAt }
        val local = chats.db.heads().map { it.id }.toSet()
        var changed = false
        for (id in local) {
            if (id in running) continue
            val c = chats.db.skeleton(id) ?: continue
            if (c.agent != null) continue
            val r = remote.optJSONObject(id)
            if (r == null) {
                if ((removed[id] ?: 0) > c.updatedAt) { store.chat(id); idle(id) { drop(id) }; changed = true } else push(c)
                continue
            }
            val merged = merge(c, r)
            // Opened first, for nobody can send anything while [idle] has them wait.
            if (merged != c) { store.chat(id); idle(id) { store.edit(id) { merge(it, r) } }; changed = true }
            if (shared(merged) != shared(merge(empty(id), r))) push(merged)
        }
        for (id in remote.keys()) if (id !in local && id !in running && store.chat(id) == null) {
            store.add(chats.db.back(merge(empty(id), remote.getJSONObject(id))))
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

    fun describe() {
        runCatching {
            layer.describe(CHAT, "Helm", listOf("title"), emptyList())
            layer.describe(SKILL, "Helm", listOf("text"), emptyList())
            layer.describe(SKILL_POLICY, "Helm", emptyList(), emptyList())
        }
    }

    companion object {
        const val CHAT = "helm.chat"
        const val NOTE = "helm.note"
        const val SKILL = "helm.skill"
        const val SKILL_POLICY = "helm.skillPolicy"
        private const val ENTRIES_MAX = 400

        fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

        private fun empty(id: String) = Chat(id, "")

        /** Without what's between Helm and the model that works here. What came after that follows what came before it. */
        private fun common(c: Chat): Chat {
            val ours = c.entries.filter { it.kind == Entry.Kind.COMPACTION || it.tool?.name == Compactor.NAME }.associateBy { it.id }
            if (ours.isEmpty()) return c
            fun past(id: String?): String? { var at = id; while (at in ours) at = ours.getValue(at!!).parent; return at }
            return c.copy(entries = c.entries.filter { it.id !in ours }.map { if (it.parent in ours) it.copy(parent = past(it.parent)) else it }, leaf = past(c.leaf))
        }

        /** A chat as other phones see it: every branch, without what tools returned. */
        fun shared(chat: Chat): String = common(chat).let { c -> JSONObject().put("originRoutineId", c.originRoutineId).put("originRunId", c.originRunId).put("promotedAt", c.promotedAt).put("title", c.title).put("updatedAt", c.updatedAt).put("leaf", c.leaf ?: "")
            .put(
                "entries",
                JSONArray().apply {
                    for (e in c.entries.takeLast(ENTRIES_MAX)) if (e.kind != Entry.Kind.THINKING || c.entries.any { it.parent == e.id }) {
                        put(Chats.encode(e.copy(text = if (e.kind == Entry.Kind.THINKING) "" else e.text, carry = null, seen = "", tool = e.tool?.copy(output = "", pictures = emptyList(), shown = null))))
                    }
                },
            ).toString() }

        /** Both phones' entries. One both have keeps this phone's details, unless they couldn't be read here. */
        fun merge(local: Chat, remote: JSONObject): Chat {
            val a = remote.optJSONArray("entries") ?: JSONArray()
            val have = local.entries.associateBy { it.id }
            val incoming = List(a.length()) { Chats.entry(a.getJSONObject(it)).let { e -> e.copy(tool = e.tool?.copy(shown = null)) } }
            val boundaries = incoming.associate { it.id to it.routineRunId }
            val mine = local.entries.map { e -> boundaries[e.id]?.takeIf { e.routineRunId == null }?.let { e.copy(routineRunId = it) } ?: e }
            val theirs = incoming.filter { e -> have[e.id]?.let { it.standsIn && !e.standsIn } ?: true }
            val ids = theirs.map { it.id }.toSet()
            val newer = remote.optLong("updatedAt") > local.updatedAt
            return local.copy(
                originRoutineId = local.originRoutineId ?: remote.opt("originRoutineId") as? String,
                originRunId = local.originRunId ?: remote.opt("originRunId") as? String,
                promotedAt = listOfNotNull(local.promotedAt, (remote.opt("promotedAt") as? Number)?.toLong()).minOrNull(),
                title = if (newer) remote.optString("title") else local.title,
                entries = if (theirs.isEmpty()) mine else (mine.filter { it.id !in ids } + theirs).sortedBy { it.at },
                leaf = if (newer) remote.optString("leaf").ifEmpty { local.leaf } else local.leaf,
                updatedAt = maxOf(local.updatedAt, remote.optLong("updatedAt")),
            ).numbered()
        }
    }
}
