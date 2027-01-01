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
    val canToggleAgentEdit: Boolean = false,
)

internal data class SkillVersion(val text: String?, val at: Long) {
    val key get() = "$at:" + (text?.let(Sync::hash) ?: "deleted")
    fun json(): JSONObject = JSONObject().put("text", text).put("at", at)
}

internal data class SkillPolicy(val allowAgentUpdate: Boolean, val at: Long) {
    val key get() = "$at:$allowAgentUpdate"
    fun json(): JSONObject = JSONObject().put("allowAgentUpdate", allowAgentUpdate).put("at", at)
}

internal data class SkillConflict(val name: String, val local: SkillVersion, val remote: SkillVersion)

/** Last acknowledged Layer version, current local intent, and any conflicting remote edit. */
private data class LocalSkill(
    val value: SkillVersion,
    val owner: Boolean,
    val base: String? = null,
    val pending: Boolean = true,
    val conflict: SkillVersion? = null,
    val agentEdited: Boolean = false,
    val policy: SkillPolicy? = null,
    val policyBase: String? = null,
    val policyPending: Boolean = false,
    val policyConflict: SkillPolicy? = null,
) {
    fun json(): JSONObject = value.json()
        .put("owner", owner)
        .put("base", base)
        .put("pending", pending)
        .put("conflict", conflict?.json())
        .put("agentEdited", agentEdited)
        .put("policy", policy?.json())
        .put("policyBase", policyBase)
        .put("policyPending", policyPending)
        .put("policyConflict", policyConflict?.json())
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
            fun version(o: JSONObject) = SkillVersion(if (o.has("text") && !o.isNull("text")) o.getString("text") else null, o.getLong("at"))
            fun policy(o: JSONObject) = SkillPolicy(o.getBoolean("allowAgentUpdate"), o.getLong("at"))
            for (name in data.keys()) {
                check(valid(name))
                val o = data.getJSONObject(name)
                val item = LocalSkill(
                    value = version(o),
                    owner = o.getBoolean("owner"),
                    base = o.optString("base").ifEmpty { null },
                    pending = o.getBoolean("pending"),
                    conflict = o.optJSONObject("conflict")?.let(::version),
                    agentEdited = o.optBoolean("agentEdited", false),
                    policy = o.optJSONObject("policy")?.let(::policy),
                    policyBase = o.optString("policyBase").ifEmpty { null },
                    policyPending = o.optBoolean("policyPending", false),
                    policyConflict = o.optJSONObject("policyConflict")?.let(::policy),
                )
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

    private fun canConfigureAgentEdit(slug: String): Boolean = slug !in built || slug in EDITABLE_BUILT_INS

    private fun effectiveAllowAgent(slug: String): Boolean {
        if (!canConfigureAgentEdit(slug)) return false
        val item = local[slug]
        if (item?.policyConflict != null) return false
        if (item?.policy != null) return item.policy.allowAgentUpdate
        if (item != null) return !item.owner
        return slug in EDITABLE_BUILT_INS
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
        val agentEditable = effectiveAllowAgent(n)
        val canToggle = canConfigureAgentEdit(n)
        val policyAt = local[n]?.policy?.at ?: 0L
        return SkillDetail(n, text, asset, source, "${value?.at}:$policyAt:${Sync.hash(text)}:$source:$agentEditable", agentEditable, canToggle)
    }

    @Synchronized fun all() = (built.keys + local.keys).sorted().mapNotNull { name ->
        detail(name)?.let { Skill(name, first(it.text), it.source) }
    }

    fun builtin(name: String) = built[clean(name)]
    fun read(name: String) = detail(name)?.text

    private fun allowed(name: String, only: Set<String>?) =
        if (only == null) clean(name) != "subagent-worker" else clean(name) in only

    internal fun guide(
        name: String, privateMemory: Boolean, info: Boolean, section: String? = null, only: Set<String>? = null,
    ): String {
        val d = when {
            !allowed(name, only) -> null
            !privateMemory -> detail(name)
            else -> builtin(name)?.let {
                SkillDetail(name, it, it, SkillSource.BUILT_IN, "null:${Sync.hash(it)}:BUILT_IN")
            }
        }
        if (d == null) {
            return if (info) JSONObject().put("exists", false).put("name", clean(name)).toString()
            else "error: there's no guide called $name"
        }
        if (info) return JSONObject()
            .put("exists", true)
            .put("revision", d.revision)
            .put("source", d.source.name)
            .put("about", first(d.text))
            .put("agentEditable", d.agentEditable)
            .toString()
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

    private fun visible(without: Set<String>, privateMemory: Boolean, only: Set<String>?): List<Skill> {
        val rows = if (privateMemory) built.toSortedMap().map { (n, text) -> Skill(n, first(text), SkillSource.BUILT_IN) } else all()
        return rows.filter { it.name !in without && allowed(it.name, only) }
    }

    fun index(without: Set<String> = emptySet(), privateMemory: Boolean = false, only: Set<String>? = null) =
        visible(without, privateMemory, only).joinToString("\n") { "- ${it.name}: ${it.about}" }

    /** Compact names-only guide list for on-device models with tighter prompt budgets. */
    fun names(without: Set<String> = emptySet(), privateMemory: Boolean = false, only: Set<String>? = null) =
        visible(without, privateMemory, only).joinToString(", ") { it.name }

    private fun edit(name: String, text: String?, owner: Boolean, agentEdited: Boolean = false, policy: SkillPolicy? = null, policyPending: Boolean? = null): LocalSkill {
        val prior = local[name]
        check(prior?.conflict == null) { "Resolve the sync conflict first" }
        val at = maxOf(now(), (prior?.value?.at ?: 0) + 1)
        return LocalSkill(
            value = SkillVersion(text, at),
            owner = owner,
            base = prior?.base?.takeUnless { it == LEGACY },
            pending = true,
            conflict = null,
            agentEdited = agentEdited,
            policy = policy ?: prior?.policy,
            policyBase = prior?.policyBase,
            policyPending = policyPending ?: (prior?.policyPending ?: false),
            policyConflict = prior?.policyConflict,
        )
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
        val configurable = canConfigureAgentEdit(slug)
        val effectiveAllow = configurable && allowAgentUpdate
        val ownerLocked = !effectiveAllow
        val prior = local[slug]
        val normalizedBody = body(text)
        val newPolicy = if (configurable) {
            val prevAt = prior?.policy?.at ?: 0L
            val policyChanged = prior?.policy == null || prior.policy.allowAgentUpdate != effectiveAllow || prior.policyConflict != null
            if (policyChanged) SkillPolicy(effectiveAllow, maxOf(now(), prevAt + 1)) else prior.policy
        } else {
            null
        }
        val policyNowPending = configurable && (newPolicy != prior?.policy || prior?.policyPending == true)
        val stockUntouchedBuiltIn = slug in built && prior?.value?.text == null && normalizedBody == body(built.getValue(slug))
        val updated = if (stockUntouchedBuiltIn) {
            LocalSkill(
                value = prior?.value ?: SkillVersion(null, 0L),
                owner = ownerLocked,
                base = prior?.base,
                pending = prior?.pending ?: false,
                conflict = prior?.conflict,
                agentEdited = false,
                policy = newPolicy,
                policyBase = prior?.policyBase,
                policyPending = policyNowPending,
                policyConflict = null,
            )
        } else {
            edit(slug, normalizedBody, owner = ownerLocked, agentEdited = false, policy = newPolicy, policyPending = policyNowPending)
                .copy(policyConflict = null)
        }
        val edits = mutableMapOf(slug to updated)
        if (old != null && old.name != slug) {
            require(old.source == SkillSource.LEARNED) { "Built-in names are fixed" }
            edits[old.name] = edit(old.name, null, owner = true)
        }
        commit(edits)
        return slug
    }

    @Synchronized fun learn(name: String, text: String, expectedRevision: String? = null) {
        val slug = clean(name)
        problem(name, text, null, emptyList())?.let { error(it) }
        val old = local[slug]
        val isBuiltIn = slug in built
        val exists = isBuiltIn || old?.value?.text != null
        if (exists) {
            require(effectiveAllowAgent(slug)) { "Choose another name. This skill is protected." }
            require(old?.value?.text == null || name == slug) { "To update a learned skill use its exact name: $slug" }
            val currentRev = detail(slug)?.revision
            if (isBuiltIn) {
                require(expectedRevision != null && expectedRevision == currentRev) {
                    "Pass { expectedRevision } from guideInfo(\"$slug\") before updating this built-in guide."
                }
            } else if (expectedRevision != null) {
                require(expectedRevision == currentRev) { "Skill changed. Read guideInfo(\"$slug\") again." }
            }
        }
        commit(mapOf(slug to edit(slug, body(text), owner = false, agentEdited = true)))
    }

    @Synchronized fun remove(name: String, revision: String, reset: Boolean) {
        val old = checked(name, revision)
        require(old.source == (if (reset) SkillSource.CUSTOMIZED else SkillSource.LEARNED)) { "Cannot remove this skill" }
        val prior = local[old.name]
        val keepOwner = if (reset && prior?.policy != null) !prior.policy.allowAgentUpdate else true
        commit(mapOf(old.name to edit(old.name, null, owner = keepOwner, agentEdited = false, policy = if (reset) prior?.policy else null, policyPending = if (reset) prior?.policyPending else false)))
    }

    @Synchronized internal fun conflicts() = local.mapNotNull { (name, item) ->
        item.conflict?.let { SkillConflict(name, item.value, it) }
    }

    @Synchronized internal fun resolve(choice: SkillConflict, keepLocal: Boolean) {
        val item = local.getValue(choice.name)
        check(choice.remote == item.conflict && choice.local == item.value) { "Conflict changed. Review it again." }
        val next = if (keepLocal) item.copy(
            value = item.value.copy(at = maxOf(now(), item.value.at + 1, choice.remote.at + 1)),
            base = choice.remote.key,
            pending = true,
            conflict = null,
            agentEdited = false,
            policyConflict = null,
        ) else accepted(choice.name, choice.remote).copy(policyConflict = null)
        commit(mapOf(choice.name to next))
    }

    private fun accepted(name: String, v: SkillVersion): LocalSkill {
        val prior = local[name]
        val owner = prior?.policy?.let { !it.allowAgentUpdate } ?: true
        return LocalSkill(
            value = v,
            owner = owner,
            base = v.key,
            pending = false,
            conflict = null,
            agentEdited = false,
            policy = prior?.policy,
            policyBase = prior?.policyBase,
            policyPending = prior?.policyPending ?: false,
            policyConflict = prior?.policyConflict,
        )
    }

    /** Reconciles owner-written edit-permission records across synced devices. */
    @Synchronized internal fun reconcilePolicies(remote: Map<String, SkillPolicy>): Map<String, SkillPolicy> {
        val edits = mutableMapOf<String, LocalSkill>()
        for ((name, incoming) in remote) {
            if (!valid(name) || incoming.at !in 1 until Long.MAX_VALUE || !canConfigureAgentEdit(name)) continue
            val here = local[name]
            val next = when {
                here == null -> LocalSkill(
                    value = SkillVersion(null, 0L),
                    owner = !incoming.allowAgentUpdate,
                    base = null,
                    pending = false,
                    policy = incoming,
                    policyBase = incoming.key,
                    policyPending = false,
                )
                here.policy == null -> {
                    val lockedOfflineAgent = !incoming.allowAgentUpdate && here.pending && here.agentEdited
                    here.copy(
                        owner = !incoming.allowAgentUpdate,
                        pending = if (lockedOfflineAgent) false else here.pending,
                        conflict = if (lockedOfflineAgent && here.conflict == null) SkillVersion(null, incoming.at) else here.conflict,
                        policy = incoming,
                        policyBase = incoming.key,
                        policyPending = false,
                        policyConflict = null,
                    )
                }
                incoming == here.policy -> here.copy(
                    owner = !incoming.allowAgentUpdate,
                    policyBase = incoming.key,
                    policyPending = false,
                    policyConflict = null,
                )
                incoming.key == here.policyBase -> here.copy(policyConflict = null)
                incoming.allowAgentUpdate == here.policy.allowAgentUpdate -> {
                    if (incoming.at >= here.policy.at) here.copy(
                        owner = !incoming.allowAgentUpdate,
                        policy = incoming,
                        policyBase = incoming.key,
                        policyPending = false,
                        policyConflict = null,
                    ) else here.copy(policyBase = incoming.key, policyConflict = null)
                }
                !here.policyPending && incoming.at > here.policy.at -> {
                    val lockedOfflineAgent = !incoming.allowAgentUpdate && here.pending && here.agentEdited
                    here.copy(
                        owner = !incoming.allowAgentUpdate,
                        pending = if (lockedOfflineAgent) false else here.pending,
                        conflict = if (lockedOfflineAgent && here.conflict == null) SkillVersion(null, incoming.at) else here.conflict,
                        policy = incoming,
                        policyBase = incoming.key,
                        policyPending = false,
                        policyConflict = null,
                    )
                }
                else -> here.copy(policyConflict = incoming)
            }
            edits[name] = next
        }
        commit(edits)
        return local.filterValues { it.policyPending && it.policyConflict == null && it.policy != null }
            .mapValues { it.value.policy!! }
    }

    @Synchronized internal fun stillPendingPolicy(name: String, policy: SkillPolicy): Boolean {
        val item = local[name] ?: return false
        return item.policyPending && item.policyConflict == null && item.policy == policy
    }

    @Synchronized internal fun sentPolicy(name: String, sent: SkillPolicy) {
        val here = local.getValue(name)
        commit(mapOf(name to here.copy(policyBase = sent.key, policyPending = here.policy != sent)))
    }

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
                here == null || (here.value.text == null && here.value.at == 0L && !here.pending) -> accepted(name, incoming)
                here.base == LEGACY && incoming.at > here.value.at -> accepted(name, incoming)
                here.base == LEGACY && incoming.at < here.value.at -> here.copy(base = incoming.key)
                incoming == here.value -> here.copy(pending = false, base = incoming.key, conflict = null)
                incoming.key == here.base -> here.copy(conflict = null)
                incoming.text == here.value.text -> when {
                    incoming.at >= here.value.at -> here.copy(value = incoming, base = incoming.key, pending = false, conflict = null)
                    incoming.text == null -> here.copy(base = incoming.key, pending = false, conflict = null)
                    else -> here.copy(base = incoming.key, conflict = null)
                }
                !here.pending && incoming.at > here.value.at -> accepted(name, incoming)
                here.pending && incoming.text == null && (here.base == null || here.base.endsWith(":deleted")) ->
                    here.copy(value = here.value.copy(at = maxOf(here.value.at, incoming.at + 1)), base = incoming.key, conflict = null)
                else -> here.copy(conflict = incoming)
            }
        }
        commit(edits)
        return local.filter { (name, it) ->
            it.pending && it.conflict == null && !(it.agentEdited && !effectiveAllowAgent(name))
        }.mapValues { it.value.value }
    }

    @Synchronized internal fun stillPending(name: String, value: SkillVersion): Boolean {
        val item = local[name] ?: return false
        return item.pending && item.conflict == null && item.value == value && !(item.agentEdited && !effectiveAllowAgent(name))
    }

    /** A save made during Layer IO stays pending, based on the write that just landed. */
    @Synchronized internal fun sent(name: String, sent: SkillVersion) {
        val here = local.getValue(name)
        commit(mapOf(name to here.copy(base = sent.key, pending = here.value != sent)))
    }

    companion object {
        private const val LEGACY = "legacy"
        internal val EDITABLE_BUILT_INS = setOf("models")
        const val MAX = 12_000
        private val PHONE_SHELL_ONLY = setOf(
            "alarms-and-timers", "app-functions", "app-permissions-and-health", "battery",
            "calendar-and-people", "connectivity", "files-and-photos",
            "location-and-maps", "messages-and-calls", "notifications", "playing-things",
            "screen-time", "settings", "storage",
        )

        /** Built-in guides that cannot be used under [off], [authority], or [privateData]. */
        internal fun hiddenFor(
            off: Set<Tools.Group>,
            authority: TurnAuthority = TurnAuthority.Interactive,
            privateData: Boolean = false,
        ): Set<String> = buildSet {
            if (Tools.Group.PHONE in off || privateData) addAll(PHONE_SHELL_ONLY)
            if (Tools.Group.PHONE in off) add("using-apps")
            if (Tools.Group.PHONE in off && (Tools.Group.LINUX in off || privateData)) add("documents-and-spreadsheets")
            if (Tools.Group.LINUX in off || privateData) add("linux")
            if (Tools.Group.WEB in off || privateData) add("web")
            if (Tools.Group.PHONE in off && (Tools.Group.WEB in off || privateData)) add("signing-in-and-codes")
            if (privateData || (Tools.Group.PHONE in off && Tools.Group.WEB in off)) add("shopping")
            if (!authority.coordinator) add("subagents")
            if (!authority.coordinator || Tools.Group.CALLS in off || privateData) {
                add("calls")
                add("voice-phishing-drill")
            }
            if (!authority.manageAutomation) {
                add("scheduled-jobs")
                add("watches")
            }
        }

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
