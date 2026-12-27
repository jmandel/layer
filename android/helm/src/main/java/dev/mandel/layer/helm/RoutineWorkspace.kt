package dev.mandel.layer.helm

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

internal data class RoutineFileMeta(
    val path: String,
    val bytes: Int,
    val revision: Int,
    val updatedAt: Long,
    val updatedBy: String?,
)

internal data class RoutineFile(
    val path: String,
    val body: String,
    val bytes: Int,
    val revision: Int,
    val updatedAt: Long,
    val updatedBy: String?,
)

internal data class WorkspaceSnapshot(
    val job: String,
    val playbook: String = "",
    val triage: String? = null,
    val triageNote: String? = null,
    val revision: Long = 0L,
    val updatedAt: Long = 0L,
    val updatedBy: String? = null,
    val files: List<RoutineFileMeta> = emptyList(),
) {
    val isEmpty: Boolean
        get() = playbook.isBlank() && files.isEmpty() && triage == null && triageNote.isNullOrBlank()

    fun summaryLabel(): String {
        val parts = buildList {
            if (files.isNotEmpty()) add(pluralize(files.size, "file"))
            else if (playbook.isNotBlank()) add("Playbook")
            if (triage != null) add("Auto")
            else if (!triageNote.isNullOrBlank()) add("Auto paused")
        }
        return if (parts.isEmpty()) "Empty" else parts.joinToString(" · ")
    }
}

internal data class CleanupItem(val job: String, val folder: String)

/**
 * Routine-owned persistent workspace: Markdown playbook, reusable UTF-8 files (JS helpers,
 * Python/shell scripts, JSON configs), and optional learned zero-LLM triage entry point.
 * Stored inside [JobStore]'s WAL-backed scheduled.db without cascading deletes from jobs.
 */
internal object RoutineWorkspace {
    const val MAX_PLAYBOOK_BYTES = 8 * 1024
    const val MAX_FILE_BYTES = 256 * 1024
    const val MAX_TOTAL_BYTES = 2 * 1024 * 1024
    const val MAX_FILES = 64

    private const val MAX_PLAYBOOK_CHARS_CLOUD = 4_000
    private const val MAX_MANIFEST_CHARS_CLOUD = 1_200
    private const val MAX_SCRATCH_CHARS_CLOUD = 400
    private const val MAX_PLAYBOOK_CHARS_LOCAL = 1_400
    private const val MAX_MANIFEST_CHARS_LOCAL = 500
    private const val MAX_SCRATCH_CHARS_LOCAL = 200

    fun createTables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS routine_workspace(
                job TEXT PRIMARY KEY,
                playbook TEXT NOT NULL DEFAULT '',
                triage TEXT,
                triageNote TEXT,
                revision INTEGER NOT NULL DEFAULT 0,
                updatedAt INTEGER NOT NULL DEFAULT 0,
                updatedBy TEXT
            )""",
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS routine_files(
                job TEXT NOT NULL,
                path TEXT NOT NULL,
                body TEXT NOT NULL,
                bytes INTEGER NOT NULL,
                revision INTEGER NOT NULL DEFAULT 1,
                updatedAt INTEGER NOT NULL DEFAULT 0,
                updatedBy TEXT,
                PRIMARY KEY(job, path)
            )""",
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS routine_cleanup(
                job TEXT PRIMARY KEY,
                folder TEXT NOT NULL
            )""",
        )
    }

    fun seed(db: SQLiteDatabase, snapshot: WorkspaceSnapshot, files: List<RoutineFile>) {
        if (!snapshot.isEmpty || snapshot.revision > 0L) {
            db.execSQL(
                """INSERT OR REPLACE INTO routine_workspace(job, playbook, triage, triageNote, revision, updatedAt, updatedBy)
                   VALUES(?,?,?,?,?,?,?)""",
                arrayOf<Any?>(
                    snapshot.job,
                    snapshot.playbook,
                    snapshot.triage,
                    snapshot.triageNote,
                    snapshot.revision,
                    snapshot.updatedAt,
                    snapshot.updatedBy,
                ),
            )
        }
        for (f in files) {
            db.execSQL(
                """INSERT OR REPLACE INTO routine_files(job, path, body, bytes, revision, updatedAt, updatedBy)
                   VALUES(?,?,?,?,?,?,?)""",
                arrayOf<Any?>(snapshot.job, f.path, f.body, f.bytes, f.revision, f.updatedAt, f.updatedBy),
            )
        }
    }

    fun linuxFolderName(jobId: String): String {
        require(jobId.isNotBlank() && jobId.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
            "Invalid routine identifier"
        }
        return "routine-$jobId"
    }

    fun linuxDir(jobId: String): String = "/work/${linuxFolderName(jobId)}"

    fun normalizePath(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= 240) { "Expected a relative file path" }
        require('\\' !in trimmed && trimmed.none { it.isISOControl() }) { "Invalid characters in file path" }
        var s = trimmed
        while (s.startsWith("./")) s = s.removePrefix("./")
        s = s.removePrefix("/")
        require(s.isNotEmpty() && !s.endsWith("/")) { "Expected a relative file path" }
        val parts = s.split('/')
        require(parts.size <= 8) { "Path nested too deeply" }
        for (p in parts) {
            require(p.isNotEmpty() && p != "." && p != ".." && p.length <= 100 && !p.startsWith(".helm")) {
                "Invalid path segment: $p"
            }
        }
        return parts.joinToString("/")
    }

    private fun validateText(text: String, maxBytes: Int, label: String): Int {
        require('\u0000' !in text) { "$label cannot contain NUL bytes" }
        val size = text.toByteArray(Charsets.UTF_8).size
        require(size <= maxBytes) { "$label exceeds ${requestSize(maxBytes)}" }
        return size
    }

    fun snapshot(db: SQLiteDatabase, jobId: String): WorkspaceSnapshot {
        val meta = db.all(
            "SELECT playbook, triage, triageNote, revision, updatedAt, updatedBy FROM routine_workspace WHERE job=?",
            jobId,
        ) {
            WorkspaceSnapshot(
                job = jobId,
                playbook = getString(0).orEmpty(),
                triage = getString(1)?.takeIf { it.isNotBlank() },
                triageNote = getString(2)?.takeIf { it.isNotBlank() },
                revision = getLong(3),
                updatedAt = getLong(4),
                updatedBy = getString(5),
            )
        }.singleOrNull() ?: WorkspaceSnapshot(job = jobId)
        val files = db.all(
            "SELECT path, bytes, revision, updatedAt, updatedBy FROM routine_files WHERE job=? ORDER BY path ASC",
            jobId,
        ) {
            RoutineFileMeta(getString(0), getInt(1), getInt(2), getLong(3), getString(4))
        }
        return meta.copy(files = files)
    }

    fun readFile(db: SQLiteDatabase, jobId: String, rawPath: String): RoutineFile? {
        val path = normalizePath(rawPath)
        return db.all(
            "SELECT path, body, bytes, revision, updatedAt, updatedBy FROM routine_files WHERE job=? AND path=?",
            jobId,
            path,
        ) {
            RoutineFile(getString(0), getString(1), getInt(2), getInt(3), getLong(4), getString(5))
        }.singleOrNull()
    }

    fun readAllFiles(db: SQLiteDatabase, jobId: String): List<RoutineFile> =
        db.all(
            "SELECT path, body, bytes, revision, updatedAt, updatedBy FROM routine_files WHERE job=? ORDER BY path ASC",
            jobId,
        ) {
            RoutineFile(getString(0), getString(1), getInt(2), getInt(3), getLong(4), getString(5))
        }

    fun setPlaybook(
        db: SQLiteDatabase,
        jobId: String,
        text: String,
        actor: String,
        now: Long,
        expectedRevision: Long? = null,
    ): WorkspaceSnapshot {
        val clean = text.trimEnd()
        validateText(clean, MAX_PLAYBOOK_BYTES, "Playbook")
        val current = snapshot(db, jobId)
        if (expectedRevision != null) {
            check(current.revision == expectedRevision) { "Playbook changed while editing. Reload or overwrite." }
        }
        val nextRev = current.revision + 1
        db.execSQL(
            """INSERT INTO routine_workspace(job, playbook, triage, triageNote, revision, updatedAt, updatedBy)
               VALUES(?,?,?,?,?,?,?)
               ON CONFLICT(job) DO UPDATE SET playbook=excluded.playbook, revision=excluded.revision,
               updatedAt=excluded.updatedAt, updatedBy=excluded.updatedBy""",
            arrayOf<Any?>(jobId, clean, current.triage, current.triageNote, nextRev, now, actor),
        )
        return snapshot(db, jobId)
    }

    fun writeFile(
        db: SQLiteDatabase,
        jobId: String,
        rawPath: String,
        body: String,
        actor: String,
        now: Long,
        expectedRevision: Int? = null,
    ): RoutineFile {
        val path = normalizePath(rawPath)
        val bytes = validateText(body, MAX_FILE_BYTES, "File $path")
        val existing = readFile(db, jobId, path)
        if (expectedRevision != null) {
            check((existing?.revision ?: 0) == expectedRevision) { "File changed while editing. Reload or overwrite." }
        }
        val existingCount = db.count("SELECT count(*) FROM routine_files WHERE job=?", jobId).toInt()
        val existingTotal = db.all("SELECT coalesce(sum(bytes), 0) FROM routine_files WHERE job=?", jobId) { getLong(0) }.single()
        val nextCount = existingCount + if (existing == null) 1 else 0
        val nextTotal = existingTotal - (existing?.bytes ?: 0) + bytes
        require(nextCount <= MAX_FILES) { "Workspace exceeds $MAX_FILES files" }
        require(nextTotal <= MAX_TOTAL_BYTES) { "Workspace exceeds ${requestSize(MAX_TOTAL_BYTES)} total" }
        val fileRev = (existing?.revision ?: 0) + 1
        db.execSQL(
            """INSERT INTO routine_files(job, path, body, bytes, revision, updatedAt, updatedBy)
               VALUES(?,?,?,?,?,?,?)
               ON CONFLICT(job, path) DO UPDATE SET body=excluded.body, bytes=excluded.bytes,
               revision=excluded.revision, updatedAt=excluded.updatedAt, updatedBy=excluded.updatedBy""",
            arrayOf<Any?>(jobId, path, body, bytes, fileRev, now, actor),
        )
        bumpWorkspace(db, jobId, actor, now)
        return RoutineFile(path, body, bytes, fileRev, now, actor)
    }

    fun removeFile(db: SQLiteDatabase, jobId: String, rawPath: String, actor: String, now: Long): Boolean {
        val path = normalizePath(rawPath)
        val removed = db.delete("routine_files", "job=? AND path=?", arrayOf(jobId, path)) > 0
        if (!removed) return false
        val current = snapshot(db, jobId)
        val nextRev = current.revision + 1
        val nextTriage = if (current.triage == path) null else current.triage
        val nextNote = if (current.triage == path) "Disabled because $path was deleted" else current.triageNote
        db.execSQL(
            """INSERT INTO routine_workspace(job, playbook, triage, triageNote, revision, updatedAt, updatedBy)
               VALUES(?,?,?,?,?,?,?)
               ON CONFLICT(job) DO UPDATE SET triage=excluded.triage, triageNote=excluded.triageNote,
               revision=excluded.revision, updatedAt=excluded.updatedAt, updatedBy=excluded.updatedBy""",
            arrayOf<Any?>(jobId, current.playbook, nextTriage, nextNote, nextRev, now, actor),
        )
        return true
    }

    fun setTriage(
        db: SQLiteDatabase,
        jobId: String,
        rawPath: String?,
        actor: String,
        now: Long,
        note: String? = null,
    ): WorkspaceSnapshot {
        val normalized = rawPath?.takeIf { it.isNotBlank() }?.let(::normalizePath)
        if (normalized != null) {
            require(normalized.endsWith(".js")) { "Automatic check must be a .js workspace file" }
            require(readFile(db, jobId, normalized) != null) { "No routine file: $normalized" }
        }
        val current = snapshot(db, jobId)
        val nextRev = current.revision + 1
        val nextNote = if (normalized != null) note else note?.take(400)
        db.execSQL(
            """INSERT INTO routine_workspace(job, playbook, triage, triageNote, revision, updatedAt, updatedBy)
               VALUES(?,?,?,?,?,?,?)
               ON CONFLICT(job) DO UPDATE SET triage=excluded.triage, triageNote=excluded.triageNote,
               revision=excluded.revision, updatedAt=excluded.updatedAt, updatedBy=excluded.updatedBy""",
            arrayOf<Any?>(jobId, current.playbook, normalized, nextNote, nextRev, now, actor),
        )
        return snapshot(db, jobId)
    }

    fun disableTriage(db: SQLiteDatabase, jobId: String, note: String?, actor: String, now: Long): Boolean {
        val current = snapshot(db, jobId)
        if (current.triage == null && (note == null || current.triageNote == note)) return false
        setTriage(db, jobId, null, actor, now, note)
        return true
    }

    fun clear(db: SQLiteDatabase, jobId: String, queueLinuxCleanup: Boolean = true) {
        db.delete("routine_files", "job=?", arrayOf(jobId))
        db.delete("routine_workspace", "job=?", arrayOf(jobId))
        if (queueLinuxCleanup) queueCleanup(db, jobId)
    }

    fun queueCleanup(db: SQLiteDatabase, jobId: String) {
        val folder = runCatching { linuxFolderName(jobId) }.getOrNull() ?: return
        db.execSQL("INSERT OR REPLACE INTO routine_cleanup(job, folder) VALUES(?,?)", arrayOf(jobId, folder))
    }

    fun sweepOrphans(db: SQLiteDatabase, liveJobs: Set<String>): List<String> {
        val stale = (
            db.all("SELECT job FROM routine_workspace") { getString(0) } +
                db.all("SELECT DISTINCT job FROM routine_files") { getString(0) }
            ).distinct().filter { it !in liveJobs }
        for (job in stale) clear(db, job, queueLinuxCleanup = true)
        return stale
    }

    fun pendingCleanups(db: SQLiteDatabase): List<CleanupItem> =
        db.all("SELECT job, folder FROM routine_cleanup ORDER BY job ASC") {
            CleanupItem(getString(0), getString(1))
        }

    fun clearCleanup(db: SQLiteDatabase, jobId: String) {
        db.delete("routine_cleanup", "job=?", arrayOf(jobId))
    }

    private fun bumpWorkspace(db: SQLiteDatabase, jobId: String, actor: String, now: Long) {
        val current = snapshot(db, jobId)
        val nextRev = current.revision + 1
        db.execSQL(
            """INSERT INTO routine_workspace(job, playbook, triage, triageNote, revision, updatedAt, updatedBy)
               VALUES(?,?,?,?,?,?,?)
               ON CONFLICT(job) DO UPDATE SET revision=excluded.revision,
               updatedAt=excluded.updatedAt, updatedBy=excluded.updatedBy""",
            arrayOf<Any?>(jobId, current.playbook, current.triage, current.triageNote, nextRev, now, actor),
        )
    }

    fun summaryJson(snap: WorkspaceSnapshot): JSONObject =
        JSONObject()
            .put("revision", snap.revision)
            .put("playbookBytes", snap.playbook.toByteArray(Charsets.UTF_8).size)
            .put("triage", snap.triage)
            .put("triageNote", snap.triageNote)
            .put(
                "files",
                JSONArray(
                    snap.files.map { f ->
                        JSONObject()
                            .put("path", f.path)
                            .put("bytes", f.bytes)
                            .put("updatedAt", f.updatedAt)
                    },
                ),
            )

    fun callJson(
        db: SQLiteDatabase,
        jobId: String,
        spec: JobSpec,
        args: JSONObject,
        actor: String,
        now: Long,
    ): String {
        val action = args.text("action")
        return when (action) {
            "info" -> JSONObject().put("dir", linuxDir(jobId)).put("folder", linuxFolderName(jobId)).toString()
            "getPlaybook" -> JSONObject().put("text", snapshot(db, jobId).playbook).toString()
            "setPlaybook" -> {
                val text = args.opt("text") as? String ?: error("Expected playbook text")
                val snap = setPlaybook(db, jobId, text, actor, now)
                JSONObject().put("revision", snap.revision).toString()
            }
            "list" -> {
                val snap = snapshot(db, jobId)
                JSONArray(
                    snap.files.map { f ->
                        JSONObject()
                            .put("path", f.path)
                            .put("bytes", f.bytes)
                            .put("updatedAt", f.updatedAt)
                    },
                ).toString()
            }
            "read" -> {
                val file = readFile(db, jobId, args.text("path"))
                JSONObject().put("found", file != null).put("text", file?.body).toString()
            }
            "write" -> {
                val path = args.text("path")
                val text = args.opt("text") as? String ?: error("Expected text")
                val written = writeFile(db, jobId, path, text, actor, now)
                JSONObject()
                    .put("path", written.path)
                    .put("bytes", written.bytes)
                    .put("revision", written.revision)
                    .toString()
            }
            "remove" -> {
                val removed = removeFile(db, jobId, args.text("path"), actor, now)
                JSONObject().put("removed", removed).toString()
            }
            "getTriage" -> {
                val snap = snapshot(db, jobId)
                JSONObject().put("path", snap.triage).put("note", snap.triageNote).toString()
            }
            "setTriage" -> {
                val rawPath = if (args.isNull("path")) null else args.opt("path") as? String
                if (rawPath != null && spec.code != null) {
                    error("Explicit js already controls this routine; call routine.run(\"$rawPath\", triggerData) from your js script instead.")
                }
                val snap = setTriage(db, jobId, rawPath, actor, now)
                JSONObject().put("path", snap.triage).put("revision", snap.revision).toString()
            }
            else -> error("Unknown routine workspace operation: $action")
        }
    }

    fun renderPromptBlock(
        snapshot: WorkspaceSnapshot,
        scratchKeys: List<String>,
        hasExplicitJs: Boolean,
        onPhone: Boolean,
    ): String {
        val maxPlaybook = if (onPhone) MAX_PLAYBOOK_CHARS_LOCAL else MAX_PLAYBOOK_CHARS_CLOUD
        val maxManifest = if (onPhone) MAX_MANIFEST_CHARS_LOCAL else MAX_MANIFEST_CHARS_CLOUD
        val maxScratch = if (onPhone) MAX_SCRATCH_CHARS_LOCAL else MAX_SCRATCH_CHARS_CLOUD
        return buildString {
            append("Recurring routine workspace\n")
            if (onPhone) {
                append("Reuse saved helpers first. Save repeatable steps in routine files or routine.playbook; keep state in routine.scratch.")
            } else {
                append(
                    "This routine keeps persistent tools and notes across runs. " +
                        "Reuse working helpers first. When a procedure stabilizes, save it as a helper file or short playbook note. " +
                        "Keep changing state in routine.scratch. " +
                        (if (hasExplicitJs) "Call saved helpers from your js script with routine.run(...). "
                        else "When a reliable check can decide whether model work is needed, set routine.triage to skip future model calls on uneventful runs. ") +
                        "Update the workspace only when useful.",
                )
            }
            append("\nIn a phased routine, triage can read phase and triggerData and return Resolved(data, {phase: name}) or Resolved(data, {done:true}).")
            if (snapshot.playbook.isNotBlank()) {
                append("\n\nPlaybook\n")
                if (snapshot.playbook.length <= maxPlaybook) {
                    append(snapshot.playbook)
                } else {
                    append(snapshot.playbook.take(maxPlaybook).trimEnd())
                    append("\n… (truncated; read routine.playbook for full text)")
                }
            }
            if (snapshot.files.isNotEmpty()) {
                append("\n\nFiles\n")
                val manifest = StringBuilder()
                var shown = 0
                for (f in snapshot.files) {
                    val line = "${f.path} (${requestSize(f.bytes)})\n"
                    if (manifest.length + line.length > maxManifest) break
                    manifest.append(line)
                    shown++
                }
                append(manifest.toString().trimEnd())
                val omitted = snapshot.files.size - shown
                if (omitted > 0) append("\n… +$omitted more (call routine.list())")
            }
            if (scratchKeys.isNotEmpty()) {
                append("\n\nScratch keys: ")
                val joined = scratchKeys.joinToString(", ")
                if (joined.length <= maxScratch) {
                    append(joined)
                } else {
                    append(joined.take(maxScratch).trimEnd(',', ' '))
                    append(" … (call routine.scratch.keys())")
                }
            }
            if (snapshot.triage != null) {
                append("\nAutomatic check: ${snapshot.triage}")
            } else if (!snapshot.triageNote.isNullOrBlank()) {
                append("\nAutomatic check disabled: ${snapshot.triageNote}")
            }
        }
    }
}
