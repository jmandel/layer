package dev.mandel.layer.helm

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

enum class SkillSource { LEARNED, BUILT_IN, CUSTOMIZED }

data class SkillDetail(
    val name: String,
    val text: String,
    val original: String?,
    val source: SkillSource,
    val revision: String,
    val agentEditable: Boolean = false,
)

internal data class SkillVersion(val text: String?, val at: Long) {
    val key get() = "$at:" + (text?.let(Sync::hash) ?: "deleted")
    fun json(): JSONObject = JSONObject().put("text", text).put("at", at)
}

internal data class SkillConflict(val name: String, val local: SkillVersion, val remote: SkillVersion)

/** Last acknowledged Layer version, current local intent, and any conflicting remote edit. */
private data class LocalSkill(
    val value: SkillVersion, val owner: Boolean, val base: String? = null,
    val pending: Boolean = true, val conflict: SkillVersion? = null,
) {
    fun json(): JSONObject = value.json().put("owner", owner).put("base", base).put("pending", pending)
        .put("conflict", conflict?.json())
}

/** One local transaction can change two slugs (rename). The atomically replaced journal
 * is authoritative. The ordinary .md files are repaired from it after an interrupted write. */
class Skills internal constructor(
    private val dir: File,
    assets: () -> Map<String, String>,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(ctx: Context) : this(File(ctx.filesDir, "skills"), {
        ctx.assets.list("skills").orEmpty().filter { it.endsWith(".md") }.associate { file ->
            file.removeSuffix(".md") to ctx.assets.open("skills/$file").bufferedReader().use { it.readText() }
        }
    })

    data class Skill(val name: String, val about: String, val source: SkillSource)

    private val built by lazy(assets)
    private val journal = File(dir, ".state")
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    private val local by lazy { load() }

    private fun load(): MutableMap<String, LocalSkill> {
        check(dir.isDirectory || dir.mkdirs()) { "Cannot open skills" }
        val result = mutableMapOf<String, LocalSkill>()
        if (journal.exists()) {
            val data = JSONObject(journal.readText())
            fun version(o: JSONObject) = SkillVersion(if (o.has("text")) o.getString("text") else null, o.getLong("at"))
            for (name in data.keys()) {
                check(valid(name))
                val o = data.getJSONObject(name)
                val item = LocalSkill(version(o), o.getBoolean("owner"), o.optString("base").ifEmpty { null },
                    o.getBoolean("pending"), o.optJSONObject("conflict")?.let(::version))
                result[name] = item
                project(name, item.value)
            }
        }
        // Pre-editor installs only had model-learned files and modification times.
        for (file in dir.listFiles().orEmpty()) {
            val name = file.nameWithoutExtension
            if (file.extension != "md" || !valid(name) || name in result) continue
            result[name] = LocalSkill(SkillVersion(file.readText(), file.lastModified()), owner = false, base = LEGACY)
        }
        return result
    }

    private fun replace(file: File, text: String) {
        val tmp = File.createTempFile("skill", ".tmp", dir)
        try {
            tmp.outputStream().use { it.write(text.toByteArray()); it.fd.sync() }
            check(tmp.renameTo(file)) { "Could not replace ${file.name}" }
        } finally { tmp.delete() }
    }

    private fun project(name: String, value: SkillVersion) {
        val file = File(dir, "$name.md")
        if (value.text == null) {
            check(!file.exists() || file.delete()) { "Cannot remove $name" }
        } else if (!file.exists() || file.readText() != value.text) replace(file, value.text)
    }

    private fun commit(edits: Map<String, LocalSkill>) {
        val changed = edits.filter { local[it.key] != it.value }
        if (changed.isEmpty()) return
        val data = JSONObject()
        for ((name, item) in local + changed) data.put(name, item.json())
        replace(journal, data.toString())
        local.putAll(changed)
        changes.value++
        for ((name, item) in changed) project(name, item.value)
    }

    @Synchronized fun detail(name: String): SkillDetail? {
        val n = clean(name)
        val asset = built[n]
        val value = local[n]?.value
        val text = value?.text ?: asset ?: return null
        val source = when {
            value?.text == null -> SkillSource.BUILT_IN
            asset == null -> SkillSource.LEARNED
            else -> SkillSource.CUSTOMIZED
        }
        val agentEditable = asset == null && local[n]?.owner == false
        return SkillDetail(n, text, asset, source, "${value?.at}:${Sync.hash(text)}:$source:$agentEditable", agentEditable)
    }

    @Synchronized fun all() = (built.keys + local.keys).sorted().mapNotNull { name ->
        detail(name)?.let { Skill(name, first(it.text), it.source) }
    }

    fun builtin(name: String) = built[clean(name)]
    fun read(name: String) = detail(name)?.text

    internal fun guide(name: String, privateMemory: Boolean, info: Boolean, section: String? = null): String {
        val d = if (!privateMemory) detail(name) else builtin(name)?.let {
            SkillDetail(name, it, it, SkillSource.BUILT_IN, "null:${Sync.hash(it)}:BUILT_IN")
        }
        if (d == null) return "error: there's no guide called $name"
        if (info) return JSONObject().put("revision", d.revision).put("source", d.source.name).put("about", first(d.text)).toString()
        if (section == null) return d.text
        val lines = d.text.lines()
        fun heading(s: String) = s.trim().trimStart('#').trim().removeSuffix(":")
        val start = lines.indexOfFirst { section.isNotBlank() && heading(it).equals(heading(section), true) }
        if (start < 0) return "error: no such section in $name"
        val level = lines[start].takeWhile { it == '#' }.length
        val end = (start + 1 until lines.size).firstOrNull {
            val line = lines[it]
            if (level == 0) line.isBlank() && it > start + 1
            else line.takeWhile { c -> c == '#' }.length in 1..level && line.trimStart('#').startsWith(' ')
        } ?: lines.size
        return lines.subList(start, end).joinToString("\n").trimEnd()
    }

    fun index(without: Set<String> = emptySet(), privateMemory: Boolean = false): String {
        val rows = if (privateMemory) built.toSortedMap().map { (n, text) -> Skill(n, first(text), SkillSource.BUILT_IN) } else all()
        return rows.filter { it.name !in without }.joinToString("\n") { "- ${it.name}: ${it.about}" }
    }

    /** Compact names-only guide list for on-device models with tighter prompt budgets. */
    fun names(without: Set<String> = emptySet(), privateMemory: Boolean = false): String {
        val rows = if (privateMemory) built.toSortedMap().map { (n, text) -> Skill(n, first(text), SkillSource.BUILT_IN) } else all()
        return rows.filter { it.name !in without }.joinToString(", ") { it.name }
    }

    private fun edit(name: String, text: String?, owner: Boolean): LocalSkill {
        val prior = local[name]
        check(prior?.conflict == null) { "Resolve the sync conflict first" }
        val at = maxOf(now(), (prior?.value?.at ?: 0) + 1)
        return LocalSkill(SkillVersion(text, at), owner, prior?.base?.takeUnless { it == LEGACY })
    }

    private fun checked(name: String, revision: String?): SkillDetail {
        val old = detail(name)
        check(old != null && old.revision == revision) { "Skill changed. Reload or save as new." }
        return old
    }

    @Synchronized fun save(originalName: String?, name: String, text: String, expectedRevision: String?, allowAgentUpdate: Boolean = false): String {
        val old = originalName?.let { checked(it, expectedRevision) }
        val slug = clean(name)
        problem(name, text, old?.name, all().map { it.name })?.let { error(it) }
        val ownerLocked = slug in built || !allowAgentUpdate
        val edits = mutableMapOf(slug to edit(slug, body(text), owner = ownerLocked))
        if (old != null && old.name != slug) {
            require(old.source == SkillSource.LEARNED) { "Built-in names are fixed" }
            edits[old.name] = edit(old.name, null, owner = true)
        }
        commit(edits)
        return slug
    }

    @Synchronized fun learn(name: String, text: String) {
        val slug = clean(name)
        problem(name, text, null, emptyList())?.let { error(it) }
        val old = local[slug]
        require(slug !in built && old?.owner != true) { "Choose another name. This skill is protected." }
        require(old?.value?.text == null || name == slug) { "To update a learned skill use its exact name: $slug" }
        commit(mapOf(slug to edit(slug, body(text), owner = false)))
    }

    @Synchronized fun remove(name: String, revision: String, reset: Boolean) {
        val old = checked(name, revision)
        require(old.source == (if (reset) SkillSource.CUSTOMIZED else SkillSource.LEARNED)) { "Cannot remove this skill" }
        commit(mapOf(old.name to edit(old.name, null, owner = true)))
    }

    @Synchronized internal fun conflicts() = local.mapNotNull { (name, item) ->
        item.conflict?.let { SkillConflict(name, item.value, it) }
    }

    @Synchronized internal fun resolve(choice: SkillConflict, keepLocal: Boolean) {
        val item = local.getValue(choice.name)
        check(choice.remote == item.conflict && choice.local == item.value) { "Conflict changed. Review it again." }
        val next = if (keepLocal) LocalSkill(
            item.value.copy(at = maxOf(now(), item.value.at + 1, choice.remote.at + 1)), true, choice.remote.key,
        ) else accepted(choice.remote)
        commit(mapOf(choice.name to next))
    }

    private fun accepted(v: SkillVersion) = LocalSkill(v, owner = true, base = v.key, pending = false)

    /** Legacy deletes were queued separately. A file already recreated locally wins. */
    @Synchronized internal fun migrateDeletes(names: Set<String>) {
        val edits = mutableMapOf<String, LocalSkill>()
        for (name in names.filter(::valid)) {
            val old = local[name]
            if (old == null) edits[name] = edit(name, null, owner = true)
            else if (old.base == LEGACY) edits[name] = old.copy(base = null)
        }
        commit(edits)
    }

    /** A missing Layer record by itself is not proof of deletion. Keep a known tombstone
     * locally so a future recreation advances past it even when the clock went backwards. */
    @Synchronized internal fun reconcile(remote: Map<String, SkillVersion>): Map<String, SkillVersion> {
        val edits = mutableMapOf<String, LocalSkill>()
        for ((name, incoming) in remote) {
            if (!valid(name) || incoming.at !in 1 until Long.MAX_VALUE) continue
            val text = incoming.text
            if (text != null && (text.isBlank() || text.removeSuffix("\n").length > MAX)) continue
            val here = local[name]
            edits[name] = when {
                here == null -> accepted(incoming)
                here.base == LEGACY && incoming.at > here.value.at -> accepted(incoming)
                here.base == LEGACY && incoming.at < here.value.at -> here.copy(base = incoming.key)
                incoming == here.value -> here.copy(pending = false, base = incoming.key, conflict = null)
                incoming.key == here.base -> here.copy(conflict = null)
                incoming.text == here.value.text -> when {
                    incoming.at >= here.value.at -> LocalSkill(incoming, here.owner, incoming.key, pending = false)
                    incoming.text == null -> here.copy(base = incoming.key, pending = false, conflict = null)
                    else -> here.copy(base = incoming.key, conflict = null)
                }
                !here.pending && incoming.at > here.value.at -> accepted(incoming)
                here.pending && incoming.text == null && (here.base == null || here.base.endsWith(":deleted")) ->
                    here.copy(value = here.value.copy(at = maxOf(here.value.at, incoming.at + 1)), base = incoming.key, conflict = null)
                else -> here.copy(conflict = incoming)
            }
        }
        commit(edits)
        return local.filterValues { it.pending && it.conflict == null }.mapValues { it.value.value }
    }

    @Synchronized internal fun stillPending(name: String, value: SkillVersion): Boolean {
        val item = local[name] ?: return false
        return item.pending && item.conflict == null && item.value == value
    }

    /** A save made during Layer IO stays pending, based on the write that just landed. */
    @Synchronized internal fun sent(name: String, sent: SkillVersion) {
        val here = local.getValue(name)
        commit(mapOf(name to here.copy(base = sent.key, pending = here.value != sent)))
    }

    companion object {
        private const val LEGACY = "legacy"
        const val MAX = 12_000
        internal fun clean(name: String) = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        internal fun valid(name: String) = name.length in 1..48 && name == clean(name)
        internal fun body(text: String) = text.trim() + "\n"
        internal fun first(text: String) = text.lineSequence().first().trim().take(200).dropLastWhile { it.isHighSurrogate() }

        internal fun problem(name: String, text: String, original: String?, names: Collection<String>): String? {
            val slug = clean(name)
            return when {
                slug.isEmpty() -> "Use letters or numbers in the name"
                slug.length > 48 -> "Use at most 48 characters in the slug"
                slug != original && slug in names -> "That name is already in use"
                text.isBlank() -> "Add a guide"
                text.length > MAX -> "Use at most $MAX characters"
                else -> null
            }
        }
    }
}
