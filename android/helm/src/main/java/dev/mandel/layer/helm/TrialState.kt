package dev.mandel.layer.helm

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal data class TrialNotice(val title: String, val body: String)

/**
 * In-memory simulated trigger lifecycle mirroring [TriggerLifecycle] and [JobStore.transition]/[JobStore.finishTrigger]
 * without writing any rows to scheduled.db.
 */
internal class TrialTrigger(private val now: () -> Long = System::currentTimeMillis) {
    var state: TriggerState = TriggerState.Triggered
        private set
    private val _events = ArrayList<TriggerEvent>()
    val events: List<TriggerEvent> get() = _events
    var lastData: String? = null
        private set
    var wouldFinish: Boolean = false
        private set

    fun seed(input: String?) {
        if (_events.isNotEmpty()) return
        _events += TriggerEvent(1, now(), "System", "Triggered", input, null, "")
    }

    fun transition(action: TriggerAction, actor: String, json: String?, enforcePayload: Boolean, done: Boolean = false) {
        require(!done || action in setOf(TriggerAction.Resolve, TriggerAction.ScriptResolve)) {
            "done is only valid on resolve"
        }
        if (state == action.to && (state.closed || state == TriggerState.NeedsOwner)) {
            check(wouldFinish == done) { "Conflicting terminal resolve options" }
            return
        }
        check(state == action.from) { "Invalid trigger transition ${action.name} from ${state.name}" }
        if (action == TriggerAction.Update) {
            check(_events.count { it.kind == "Update" } < 64) { "Progress limit reached" }
        }
        if (enforcePayload && action != TriggerAction.Triage) {
            triggerPayload(requireNotNull(json) { "Expected trigger payload" })
        } else if (json != null) {
            require(json.toByteArray().size <= 400_000 && ScratchStore.valid(json)) { "Invalid trigger JSON" }
        }
        state = action.to
        if (json != null) lastData = json
        if (done) wouldFinish = true
        _events += TriggerEvent(_events.size + 1, now(), actor, action.event, json, null)
    }

    fun finishAgentWithoutDisposition(errorText: String? = null) {
        if (state.closed || state.attention) return
        val next = if (errorText != null) TriggerState.Failed else TriggerState.Unresolved
        val reason = errorText?.take(500) ?: "Finished without a disposition"
        val payload = JSONObject().put("reason", reason).toString()
        state = next
        lastData = payload
        _events += TriggerEvent(_events.size + 1, now(), "System", next.name, payload, null)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("state", state.name)
        if (wouldFinish) put("wouldFinish", true)
        val summary = _events.lastOrNull()?.summary.orEmpty()
        if (summary.isNotEmpty()) put("summary", summary)
        lastData?.let { raw ->
            put("data", runCatching { JSONTokener(raw).nextValue() }.getOrDefault(raw))
        }
        put(
            "events",
            JSONArray(
                _events.map { e ->
                    JSONObject()
                        .put("seq", e.seq)
                        .put("actor", e.actor)
                        .put("kind", e.kind)
                        .put("summary", e.summary)
                },
            ),
        )
    }
}

/**
 * Private in-memory copy of a routine's workspace and routine-scoped scratch.
 * Reuses [RoutineWorkspace] and [ScratchStore]'s [scoped] validation and quotas verbatim
 * so trial scripts and agents behave identically to production without touching scheduled.db or scratch.db.
 */
internal class TrialState private constructor(
    val plan: Plan,
    val linuxFolder: String,
    private val db: SQLiteDatabase,
    private val initialScratch: Map<String, String>,
    private val initialWorkspace: WorkspaceSnapshot,
    private val initialFiles: Map<String, String>,
    private val now: () -> Long,
) : AutoCloseable {
    val trigger = TrialTrigger(now)
    private val _notices = ArrayList<TrialNotice>()
    val notices: List<TrialNotice> get() = _notices
    var wouldDisableTriageNote: String? = null

    @Synchronized
    fun scratch(args: JSONObject): String = db.transact {
        db.scoped("routine_values", "job", plan.id, args)
    }

    @Synchronized
    fun scratchKeys(): List<String> =
        db.all("SELECT k FROM routine_values WHERE job=? ORDER BY k", plan.id) { getString(0) }

    @Synchronized
    fun workspace(args: JSONObject, actor: String): String {
        val action = args.text("action")
        if (action == "info") {
            return JSONObject()
                .put("dir", "/work/$linuxFolder")
                .put("folder", linuxFolder)
                .toString()
        }
        return db.transact {
            RoutineWorkspace.callJson(db, plan.id, plan.spec, args, actor, now())
        }
    }

    @Synchronized
    fun snapshot(): WorkspaceSnapshot = RoutineWorkspace.snapshot(db, plan.id)

    @Synchronized
    fun files(): List<RoutineFile> = RoutineWorkspace.readAllFiles(db, plan.id)

    @Synchronized
    fun file(path: String): RoutineFile? = RoutineWorkspace.readFile(db, plan.id, path)

    @Synchronized
    fun disableTriage(note: String, actor: String = "System") {
        wouldDisableTriageNote = note
        db.transact { RoutineWorkspace.disableTriage(db, plan.id, note, actor, now()) }
    }

    @Synchronized
    fun recordNotice(title: String, body: String) {
        _notices += TrialNotice(title.take(120), body.take(2000))
    }

    @Synchronized
    fun effectiveScript(): EffectiveScript? {
        if (plan.spec.code != null) {
            return EffectiveScript(code = plan.spec.code, triage = plan.spec.triage, workspaceEntry = null)
        }
        if (!plan.spec.recurring) return null
        val entry = snapshot().triage ?: return null
        return EffectiveScript(
            code = "return await routine.run(${JSONObject.quote(entry)}, triggerData);",
            triage = true,
            workspaceEntry = entry,
        )
    }

    @Synchronized
    fun scratchChangesJson(): JSONArray {
        val current = db.all("SELECT k, value FROM routine_values WHERE job=? ORDER BY k", plan.id) {
            getString(0) to getString(1)
        }.toMap()
        val allKeys = (initialScratch.keys + current.keys).sorted()
        val arr = JSONArray()
        for (k in allKeys) {
            val before = initialScratch[k]
            val after = current[k]
            if (before == after) continue
            arr.put(
                JSONObject()
                    .put("key", k)
                    .put("before", before?.let(::decodeJsonOrRaw) ?: JSONObject.NULL)
                    .put("after", after?.let(::decodeJsonOrRaw) ?: JSONObject.NULL),
            )
        }
        return arr
    }

    @Synchronized
    fun workspaceChangesJson(): JSONArray {
        val snap = snapshot()
        val currentFiles = files().associate { it.path to it.body }
        val arr = JSONArray()
        if (snap.playbook != initialWorkspace.playbook) {
            arr.put(
                JSONObject()
                    .put("path", "playbook")
                    .put("operation", if (initialWorkspace.playbook.isEmpty()) "created" else "modified")
                    .put("bytes", snap.playbook.toByteArray(Charsets.UTF_8).size),
            )
        }
        if (snap.triage != initialWorkspace.triage) {
            arr.put(
                JSONObject()
                    .put("path", "triage")
                    .put("before", initialWorkspace.triage ?: JSONObject.NULL)
                    .put("after", snap.triage ?: JSONObject.NULL),
            )
        }
        for (path in (initialFiles.keys + currentFiles.keys).sorted()) {
            val before = initialFiles[path]
            val after = currentFiles[path]
            if (before == after) continue
            val op = when {
                before == null -> "created"
                after == null -> "deleted"
                else -> "modified"
            }
            arr.put(
                JSONObject()
                    .put("path", path)
                    .put("operation", op)
                    .put("bytes", after?.toByteArray(Charsets.UTF_8)?.size ?: 0),
            )
        }
        return arr
    }

    @Synchronized
    fun notificationsJson(): JSONArray = JSONArray(
        _notices.map { n -> JSONObject().put("title", n.title).put("body", n.body) },
    )

    override fun close() {
        runCatching { db.close() }
    }

    companion object {
        private fun decodeJsonOrRaw(raw: String): Any =
            runCatching { JSONTokener(raw).nextValue() }.getOrDefault(raw)

        fun create(
            plan: Plan,
            trialId: String,
            workspace: WorkspaceSnapshot,
            files: List<RoutineFile>,
            scratchEntries: List<Pair<String, String>>,
            now: () -> Long = System::currentTimeMillis,
        ): TrialState {
            val db = SQLiteDatabase.create(null)
            try {
                db.transact {
                    RoutineWorkspace.createTables(db)
                    db.execSQL("CREATE TABLE routine_values(job TEXT, k TEXT, value TEXT, PRIMARY KEY(job, k))")
                    RoutineWorkspace.seed(db, workspace, files)
                    for ((k, v) in scratchEntries) {
                        db.execSQL("INSERT INTO routine_values(job, k, value) VALUES(?,?,?)", arrayOf(plan.id, k, v))
                    }
                }
            } catch (t: Throwable) {
                runCatching { db.close() }
                throw t
            }
            return TrialState(
                plan = plan,
                linuxFolder = "trial-$trialId",
                db = db,
                initialScratch = scratchEntries.toMap(),
                initialWorkspace = workspace,
                initialFiles = files.associate { it.path to it.body },
                now = now,
            )
        }
    }
}
