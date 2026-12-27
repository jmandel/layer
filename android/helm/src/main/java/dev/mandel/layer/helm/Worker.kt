package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.FinishReason
import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.ToolUse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What a chat works with: a model, and the tools it calls. */
interface World {
    /** Gets ready for a chat's work. */
    suspend fun arrive(id: String)
    /** Tells the model if it's time to make room in the chat. */
    fun prepare(id: String)
    /** One request to the model, for the chat as it now is. */
    fun ask(id: String, nudge: String?): Flow<InferenceEvent>
    /** Does a call. It gives the result, or throws. */
    suspend fun perform(id: String, call: Entry): String
    /** Stops the commands a chat has running. */
    suspend fun kill(id: String)
    /** Closes the session of a call that was cut off, and says how far it got. */
    suspend fun cut(id: String): String
    /** The work is over: its screen goes, and [leaf] is where the chat ended. */
    suspend fun leave(id: String, leaf: String?)
    fun online(): Boolean
}

/** The owner said something that goes before a program's next step. It ends the program, not only the call. */
class Halt : Exception()

/**
 * Works through chats: has the model answer, does what it calls for, and goes
 * on until it's done talking. A run is all of that, and keeps its screen
 * throughout; a turn is one answer with its calls, which the owner can cut
 * short without ending the run.
 */
class Worker(
    private val scope: CoroutineScope,
    private val store: Store,
    private val drafts: Drafts,
    private val unread: Unread,
    private val world: World,
    private val clock: () -> Long,
    private val delete: (Attached) -> Unit,
    private val began: () -> Unit = {},
    private val ended: (String) -> Unit = {},
    private val active: ActiveRuns? = null,
    private val appUpdateTime: Long = 0L,
) {
    /** Held for anything that decides who reads a message: it's always in one place, and a run can't end unaware of one. */
    internal var checkingAdmission: (Execution) -> Unit = {}
    internal var admitting: (Execution,String) -> Unit = { _,_ -> }
    internal var linked: (Execution,String) -> Unit = { _,_ -> }
    internal var promoted: (String) -> Unit = {}
    internal var personalAdmissionWaitMs: Long = 90_000L
    private val lock = Any()
    private val busy = HashMap<String, Busy>()
    private val deferred = mutableMapOf<String,List<Ask>>()
    @Volatile internal var foreground = true
    internal fun forgetQueued(id: String) { synchronized(lock) { deferred.remove(id) } }

    internal fun resumeQueued() = synchronized(lock) {
        if (!foreground) return@synchronized
        for ((id,asks) in deferred.toMap()) {
            if (id in busy) continue
            deferred.remove(id)
            if (read(id,listOf(asks.first()))) start(id,asks.drop(1))
        }
    }

    init { store.wrote = unread::saved }

    private class Busy(val execution: Execution? = null, val resumable: Boolean = true) {
        val scheduled get() = execution?.spec
        var remaining = scheduled?.maxSteps
        var outcome: Outcome? = null
        lateinit var job: Job
        var turn: Turn? = null
        /** Said to be read this moment, while the turn it cut short winds up. */
        var now: List<Ask> = emptyList()
        var killer: Job? = null
        var stopped = false
        var armed = false
    }

    private class Turn(val id: String = newId()) {
        lateinit var job: Job
        /** Null while the model is still answering. */
        var calls: List<Entry>? = null
        /** The one being done. */
        var running: String? = null
        /** The owner said something, so the rest aren't begun. */
        var skip = false
        var failure: Exception? = null
    }

    // ---- what the owner says ----

    /** Starts [id] on [ask], or if it's working has it wait its turn. [make] makes the chat if there's none. */
    fun say(id: String, ask: Ask, seen: String, at: Int?, make: () -> Unit): Unit = synchronized(lock) {
        val b = busy[id]
        promote(id)
        val earlier = if (b == null) deferred.remove(id) else null
        if (earlier != null) {
            if (read(id,listOf(earlier.first()))) start(id,earlier.drop(1) + ask)
            return@synchronized
        }
        when {
            b == null -> { make(); if (read(id, listOf(ask), seen)) start(id) }
            b.scheduled != null -> queue(id) { it.put(ask.copy(how = How.AFTER)) }
            ask.how == How.NOW -> interrupt(id, b, ask)
            else -> queue(id) { it.put(ask, at) }
        }
    }

    internal fun answerQuestions(id: String, leaf: String, entry: String, answers: List<Selection>): Boolean = synchronized(lock) {
        if (id in busy || id in deferred) return false
        val chat = store.open.value[id] ?: return false
        if (chat.leaf != leaf) return false
        val question = chat.pendingQuestions()?.takeIf { it.id == entry } ?: return false
        val text = question.tool?.questions?.reply(answers) ?: return false
        promote(id)
        if (!read(id, listOf(Ask(newId(), text, emptyList(), How.NEXT)))) return false
        start(id)
        true
    }

    private fun promote(id: String) {
        val chat = store.open.value[id] ?: return
        if (chat.originRoutineId == null || chat.promotedAt != null) return
        store.edit(id) { it.copy(promotedAt = System.currentTimeMillis()) }
        promoted(id)
    }

    internal fun armed(id: String) = synchronized(lock) {
        busy[id]?.armed = true
    }

    fun edit(id: String, ask: String, text: String, files: List<Attached>) {
        val old = synchronized(lock) {
            val a = waiting(id, ask) ?: return
            queue(id) { q -> q.map { if (it.id == ask) it.copy(text = text, files = files) else it } }
            a
        }
        (old.files - files.toSet()).forEach(delete)
    }

    fun remove(id: String, ask: String): Ask? = synchronized(lock) { waiting(id, ask)?.also { a -> queue(id) { it - a } } }

    /** To the draft, and only once that's on disk out of here. */
    fun take(id: String, ask: String): Ask? = synchronized(lock) {
        val at = store.run(id)?.queued.orEmpty().indexOfFirst { it.id == ask }
        waiting(id, ask)?.also { a ->
            drafts.edit(id, a, at)
            drafts.save()
            queue(id) { it - a }
        }
    }

    fun move(id: String, ask: String, to: Int) = synchronized(lock) { queue(id) { it.move(ask, to) } }

    fun hasten(id: String, ask: String, how: How): Unit = synchronized(lock) {
        if (busy[id]?.scheduled != null) return
        if (how != How.NOW) return queue(id) { it.hasten(ask, how) }
        val a = waiting(id, ask) ?: return
        store.change(id) { it.copy(queued = it.queued - a) }
        interrupt(id, busy.getValue(id), a.copy(how = how))
    }

    /** Whether something is to be read before [id]'s next step. */
    fun wanted(id: String) = wanted(store.run(id))
    private fun wanted(r: Run?) = r?.queued?.any { it.how == How.NEXT } == true

    /** Ends the program that's running if the owner has said something. For before each of its steps. */
    fun check(id: String) = synchronized(lock) {
        if (busy[id]?.armed == true || wanted(id)) { busy[id]?.turn?.skip = true; throw Halt() }
    }

    /** Waits [ms], or until the owner says something. */
    suspend fun nap(id: String, ms: Long) {
        withTimeoutOrNull(ms) { store.runs.first { wanted(it[id]) } }
        check(id)
    }

    private fun waiting(id: String, ask: String) = store.run(id)?.queued?.firstOrNull { it.id == ask }

    private fun queue(id: String, f: (List<Ask>) -> List<Ask>) {
        store.change(id) { it.copy(queued = f(it.queued)) }
        keep(id)
    }

    private fun keep(id: String) = unread.hold(id, busy[id]?.now.orEmpty() + store.run(id)?.queued.orEmpty())

    /**
     * Puts messages in the chat. Until it's on disk they're in [unread] too, and by
     * their ids are never read twice. Without the chat (it's gone, or can't be read)
     * they're the owner's again, on Home. Then this is false.
     */
    private fun read(id: String, asks: List<Ask>, seen: String = ""): Boolean {
        unread.read(id, asks)
        store.edit(id) { c -> asks.fold(c) { to, a -> to.with(Entry(a.id, to.leaf, Entry.Kind.OWNER, a.text.trim(), files = a.files, seen = seen)) } }
        if (store.open.value[id] != null) return true
        for (a in asks) drafts.add(null, a.text, a.files, a.id)
        drafts.save()
        unread.forget(id)
        return false
    }

    /** Reads what has waited long enough, one at a time of what's for when the work is [done]. False if there was nothing. */
    private fun readNext(id: String, done: Boolean = false): Boolean = synchronized(lock) {
        val b = busy.getValue(id)
        if (b.stopped) return false
        val q = store.run(id)?.queued.orEmpty()
        val asks = (b.now + q.filter { it.how == How.NEXT }).ifEmpty { if (done) q.take(1) else emptyList() }
        if (asks.isEmpty()) return false
        read(id, asks)
        b.now = emptyList()
        queue(id) { it - asks.toSet() }
        true
    }

    /** Whatever waits goes back to the owner's draft, unread. It's on disk there before it's gone from here, as in [take]. */
    private fun giveBack(id: String, b: Busy) {
        val asks = b.now + store.run(id)?.queued.orEmpty()
        if (asks.isEmpty()) return
        for (a in asks) drafts.add(id, a.text, a.files, a.id)
        drafts.save()
        b.now = emptyList()
        queue(id) { emptyList() }
    }

    /**
     * Recovers state after Helm restarts.
     * When [resumeActive] is true (e.g. after an app update killed Helm mid-run), any eligible
     * owner run recorded in [active] is reconciled (marking interrupted tool steps honestly so
     * they aren't blindly replayed, keeping its queued messages) and automatically resumed.
     * Unmatched messages for non-resumed chats go back to the owner's drafts.
     */
    fun recover(resumeActive: Boolean = false, nowMs: Long = System.currentTimeMillis()) {
        val pendingRuns = active?.left.orEmpty()
        val resumed = HashSet<String>()
        if (resumeActive && pendingRuns.isNotEmpty()) {
            for ((id, run) in pendingRuns) {
                if (!ActiveRuns.eligible(run, nowMs, appUpdateTime)) continue
                synchronized(lock) {
                    if (id in busy) return@synchronized
                    val c = store.chat(id) ?: return@synchronized
                    val rawAsks = unread.left[id].orEmpty().filter { c.entry(it.id) == null && !drafts.has(it.id) }
                    // Normalize NOW ahead of NEXT so urgent instructions always run before the next turn,
                    // keeping NEXT in order and AFTER one-at-a-time on completion.
                    val orderedAsks = rawAsks.filter { it.how == How.NOW }.map { it.copy(how = How.NEXT) } +
                        rawAsks.filter { it.how == How.NEXT } +
                        rawAsks.filter { it.how == How.AFTER }
                    val reconciled = reconcileInterruptedTools(id, c)
                    val leaf = reconciled.path.lastOrNull() ?: return@synchronized
                    val finished = leaf.kind == Entry.Kind.SAY || leaf.kind == Entry.Kind.PROBLEM || reconciled.pendingQuestions() != null
                    if (orderedAsks.isEmpty() && (finished || leaf.kind !in setOf(Entry.Kind.OWNER, Entry.Kind.TOOL))) return@synchronized
                    val queued = if (finished) {
                        val first = orderedAsks.first()
                        if (!read(id, listOf(first))) return@synchronized
                        orderedAsks.drop(1)
                    } else {
                        orderedAsks
                    }
                    launchRun(
                        id,
                        queued,
                        null,
                        resumable = true,
                        startedAt = run.startedAt.takeIf { it > 0L } ?: nowMs,
                        resumeCount = run.resumeCount + 1,
                    ) { work(id) }
                    resumed += id
                }
            }
        }
        for ((id, asks) in unread.left) {
            if (id in resumed) continue
            val c = store.chat(id)
            if (asks.isNotEmpty()) promote(id)
            for (a in asks) if (c?.entry(a.id) == null && !drafts.has(a.id)) drafts.add(if (c == null) null else id, a.text, a.files, a.id)
        }
        drafts.save()
        unread.recovered()
        active?.consumed()
    }

    /**
     * If Helm was killed after saving tool calls in a turn and before all of them finished,
     * `ChatDb` reads unfinished `FORMING`/`RUNNING` calls back as `FAILED` with empty output.
     * Mark them `STOPPED` conservatively so the model inspects state rather than blindly replaying
     * side-effecting steps.
     */
    private fun reconcileInterruptedTools(id: String, chat: Chat): Chat {
        val last = chat.path.lastOrNull() ?: return chat
        if (last.kind != Entry.Kind.TOOL || last.turn.isEmpty()) return chat
        val turnTools = chat.path.filter { it.turn == last.turn && it.kind == Entry.Kind.TOOL }
        val unfinished = turnTools.filter { it.tool != null && it.tool.state == ToolRun.State.FAILED && it.tool.output.isEmpty() }
        if (unfinished.isEmpty()) return chat
        store.edit(id, save = true) { c ->
            unfinished.fold(c) { acc, entry ->
                val msg = "Stopped here: Helm was updated while this turn was in progress. Earlier actions may have taken effect; check current state before retrying."
                acc.update(entry.id) { e -> e.copy(tool = e.tool?.copy(output = msg, state = ToolRun.State.STOPPED)) }
            }
        }
        runCatching { store.flush() }
        return store.chat(id) ?: chat
    }

    /** The owner asks something again in other words, as [e]. */
    fun rewrite(id: String, e: Entry) = idle(id, go = true) {
        promote(id)
        unread.read(id, listOf(Ask(e.id, e.text, e.files, How.NEXT)))
        store.edit(id) { it.with(e) }
    }

    // ---- runs ----

    fun working(id: String) = synchronized(lock) { id in busy }

    /** Changes a chat nothing is working in, and with [go] answers it. */
    fun idle(id: String, go: Boolean, f: () -> Unit): Unit = synchronized(lock) {
        if (id in busy) return
        f()
        if (go) start(id)
    }

    suspend fun join(id: String) = synchronized(lock) { busy[id]?.job }?.join()

    fun stop(id: String): Unit = synchronized(lock) {
        val b = busy[id] ?: return
        store.transition(id) { ScreenOwnership.Stopped }
        b.stopped = true
        active?.clear(id)
        giveBack(id, b)
        b.job.cancel()
        kill(id, b, b.turn?.job)
    }

    /** Has [ask] read now. The step it cuts short is wound up first, which the run does as soon as it has let go. */
    private fun interrupt(id: String, b: Busy, ask: Ask) {
        b.now += ask
        keep(id)
        val t = b.turn ?: return
        // A committed question has already ended the turn. finish() reads this message next.
        if (t.job.isCompleted || t.job.isCancelled || (b.armed && t.running == null)) return
        store.phase(id, "Interrupting", clock())
        t.job.cancel()
        if (t.running != null) kill(id, b, t.job)
    }

    /** Stops commands until [job] has let go of them: it may have been about to start one. What comes next waits for this. */
    private fun kill(id: String, b: Busy, job: Job?) {
        val before = b.killer
        b.killer = scope.launch {
            before?.join()
            do world.kill(id) while (job != null && withTimeoutOrNull(500) { job.join() } == null)
            if (job != null) world.kill(id)
        }
    }

    internal fun execution(id: String) = synchronized(lock) { busy[id]?.execution }
    internal fun scheduledSpec(id: String) = synchronized(lock) { busy[id]?.scheduled }

    /** A check-in may have to wait through several owner runs. Retry admission after each,
     * joining outside the lock so cancellation never stops someone else's turn. */
    private sealed interface Admission {
        data class Admitted(val busy: Busy) : Admission
        data object Gone : Admission
        data class Skipped(val reason: String) : Admission
    }

    private suspend fun admit(id: String, run: Execution, prompt: String): Admission {
        val spec = run.spec
        val context = currentCoroutineContext()
        val boundedPersonal = run.personalTarget && run.reply == null
        val waitUntil = if (boundedPersonal) System.currentTimeMillis() + personalAdmissionWaitMs else Long.MAX_VALUE
        while (true) {
            if ((spec.chatId != null || run.reply != null && run.targetChatId != null) && store.chat(id) == null) return Admission.Gone
            checkingAdmission(run)
            var skipped: String? = null
            val other = synchronized(lock) {
                context.ensureActive()
                val active = busy[id]
                if (active == null) {
                    val existing = store.open.value[id]
                    if (run.reply != null && run.targetChatId != null && existing == null) return Admission.Gone
                    if (run.personalTarget) {
                        if (id != run.source || id != spec.chatId || existing?.head?.personal != true) return Admission.Gone
                        if (boundedPersonal && id in deferred) {
                            skipped = "Skipped while owner message is queued"
                            return@synchronized null
                        }
                        if (boundedPersonal && existing.pendingQuestions() != null) {
                            skipped = "Skipped while waiting for owner answer"
                            return@synchronized null
                        }
                    }
                    if (run.reply == null && run.shared && run.targetChatId != null && (existing?.originRoutineId != run.jobId || existing.promotedAt != null)) return Admission.Gone
                    if (spec.waitHop > 0 && existing == null) return Admission.Gone
                    admitting(run,id)
                    if (existing == null) store.add(Chat(id,spec.name,model = spec.model,off = spec.off,
                        originRoutineId = run.jobId,originRunId = run.lease?.id ?: run.claimId))
                    if (run.reply != null && !run.personalTarget) promote(id)
                    store.edit(id) { chat -> chat.with(Entry(parent = chat.leaf,kind = Entry.Kind.OWNER,text = prompt,
                        files = run.reply?.files.orEmpty(), routineRunId = run.claimId.takeIf { spec.waitHop == 0 },model = if (spec.waitHop == 0) spec.name else "")) }
                    val budget = context[ProgramBudget]
                    return Admission.Admitted(launchRun(id, emptyList(), run) {
                        if (budget == null) work(id) else withContext(budget) { work(id) }
                    })
                }
                check(spec.waitHop > 0 || run.personalTarget) { "The scheduled chat is busy" }
                active.job
            }
            skipped?.let { return Admission.Skipped(it) }
            if (boundedPersonal) {
                val remaining = waitUntil - System.currentTimeMillis()
                if (remaining <= 0 || withTimeoutOrNull(remaining) { other!!.join() } == null) {
                    return Admission.Skipped("Skipped because linked chat was busy")
                }
            } else {
                other!!.join()
            }
        }
    }

    internal suspend fun scheduled(id: String, spec: JobSpec, prompt: String) = scheduled(id,Execution(spec),prompt)

    internal suspend fun scheduled(id: String, execution: Execution, prompt: String): Outcome {
        val spec = execution.spec
        val run = when (val admission = admit(id, execution, prompt)) {
            is Admission.Admitted -> admission.busy
            Admission.Gone -> return Outcome(
                if (spec.waitHop > 0) ResultKind.Stopped else ResultKind.Failed, "The scheduled chat is gone")
            is Admission.Skipped -> return Outcome(ResultKind.Stopped, admission.reason, neutral = true)
        }
        store.sort()
        try {
            if (execution.shared && execution.reply == null) {
                store.flush()
                if (store.open.value[id]?.promotedAt == null) linked(execution,id)
            }
            run.job.join()
        } catch (e: CancellationException) {
            synchronized(lock) { if (busy[id] === run) stop(id) }
            withContext(NonCancellable) { run.job.join() }
            throw e
        }
        return checkNotNull(run.outcome).copy(chat = id)
    }

    /** [doing] stands in for a model of Helm's own. Only for a chat nothing is working in. */
    fun start(id: String, queued: List<Ask> = emptyList(), resumable: Boolean = true, doing: suspend () -> Unit = { work(id) }): Unit = synchronized(lock) {
        launchRun(id, queued, null, resumable = resumable, doing = doing)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun launchRun(
        id: String,
        queued: List<Ask>,
        spec: Execution?,
        resumable: Boolean = spec == null,
        startedAt: Long = System.currentTimeMillis(),
        resumeCount: Int = 0,
        doing: suspend () -> Unit,
    ): Busy {
        val b = Busy(spec, resumable = spec == null && resumable)
        busy[id] = b
        store.begin(Run(id, startedAt, "Starting", statusAt = clock(), queued = queued))
        if (b.resumable) active?.mark(id, startedAt, appUpdateTime, resumeCount)
        keep(id)
        if (spec == null) began()
        // Even one stopped at once has to run its ending.
        b.job = scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                currentCoroutineContext().ensureActive()
                val work = runCatching { doing() }
                if (work.exceptionOrNull() !is CancellationException) store.finishWork(id)
                work.getOrThrow()
                if (spec != null) b.outcome = Outcome(ResultKind.Success, store.chat(id)?.summary.orEmpty())
            } catch (e: CancellationException) {
                b.outcome = Outcome(ResultKind.Stopped, STOPPED)
                withContext(NonCancellable) { over(id, b, STOPPED) }
                throw e
            } catch (e: Exception) {
                val why = e.message ?: "Something went wrong"
                b.outcome = Outcome(ResultKind.Failed, why)
                over(id, b, why)
            } finally {
                withContext(NonCancellable) { finish(id, b) }
            }
        }
        return b
    }

    private fun over(id: String, b: Busy, why: String) = synchronized(lock) {
        if (!b.stopped) giveBack(id, b) // what came after a stop is for a new run
        store.edit(id) { it.with(Entry(parent = it.leaf, kind = Entry.Kind.PROBLEM, text = why)) }
    }

    private suspend fun finish(id: String, b: Busy) {
        synchronized(lock) { b.killer }?.join()
        runCatching { world.leave(id, store.chat(id)?.leaf) }
        if (b.resumable) runCatching { store.flush() }
        synchronized(lock) {
            val left = b.now.map { it.copy(how = How.NEXT) } + store.run(id)?.queued.orEmpty()
            busy.remove(id)
            // Messages can arrive during leave(). Start with a Next step even behind a When done.
            if (left.isNotEmpty()) {
                if (b.execution?.background == true && !foreground) {
                    // Unread already holds these messages durably. No FGS launch from a JobService.
                    deferred[id] = left
                    store.end(id)
                    return
                }
                val first = left.firstOrNull { it.how == How.NEXT } ?: left.first()
                val rest = left - first
                if (read(id, listOf(first))) return start(id, rest)
                if (rest.isNotEmpty()) read(id, rest)
            }
            store.end(id)
            unread.hold(id, emptyList())
            if (b.resumable) active?.clear(id)
        }
        if (b.scheduled == null) ended(id)
    }

    private suspend fun work(id: String) {
        world.arrive(id)
        var lastDid = ""
        var repeats = 0
        var nudge: String? = null
        while (true) {
            store.awaitHelm(id)
            readNext(id)
            store.phase(id, "Preparing history", clock())
            world.prepare(id)
            val told = nudge
            nudge = null
            val calls = turn(id) { t ->
                store.change(id) { it.copy(turnId = t.id) }
                store.awaitHelm(id)
                answer(id, t, told)
                steps(id, t)
            } ?: continue
            store.awaitHelm(id)
            if (synchronized(lock) { busy[id]?.armed == true }) return
            if (calls.isEmpty()) {
                if (scheduledSpec(id) != null || !readNext(id, done = true)) return
                continue
            }
            // The same calls giving the same results (ignoring live clocks/counters), over and over: say so once, then give up.
            val did = calls.joinToString("\n") { c ->
                store.chat(id)?.entry(c.id)?.tool.let { t ->
                    val code = t?.let(Tools::body).orEmpty().ifEmpty { t?.args.orEmpty() }
                    val steadyOut = t?.output.orEmpty().replace(DIGITS, "0")
                    "${t?.name}\u0000$code\u0000$steadyOut"
                }
            }
            repeats = if (did == lastDid) repeats + 1 else 0
            lastDid = did
            if (repeats == 2) nudge = "That has now given the same result three times. If the screen already has the answer, stop calling tools and answer the owner now; otherwise take a different route."
            if (repeats >= 5) throw IllegalStateException("Stuck: the same step kept giving the same result.")
        }
    }

    /** Does [calls], which were made elsewhere, in a run [start]ed for that, and reads whatever waits. Gives what the owner said. */
    suspend fun serve(id: String, calls: List<Entry>): String {
        turn(id, calls) { steps(id, it) }
        return synchronized(lock) {
            val asks = busy.getValue(id).now + store.run(id)?.queued.orEmpty()
            while (readNext(id, done = true)) { /* all of it: nobody knows when a guest is done */ }
            asks.joinToString("\n") { it.text }
        }
    }

    /**
     * One turn. Null if the owner cut it short: then every call it made has a
     * result that says what became of it, and an answer that wasn't whole has none.
     */
    private suspend fun turn(id: String, made: List<Entry>? = null, work: suspend (Turn) -> Unit): List<Entry>? = coroutineScope {
        val b = synchronized(lock) { busy.getValue(id) }
        val t = Turn().apply { calls = made }
        t.job = launch(start = CoroutineStart.LAZY) {
            try { work(t) } catch (e: CancellationException) { throw e } catch (e: Exception) { t.failure = e }
        }
        synchronized(lock) {
            b.turn = t
            if (b.now.isNotEmpty()) t.job.cancel()
        }
        try {
            t.job.join()
        } finally {
            withContext(NonCancellable) {
                t.job.join()
                synchronized(lock) { b.turn = null; b.killer }?.join()
                if (t.job.isCancelled || t.failure != null) windUp(id, t, if (b.stopped) "the owner stopped it" else SPOKE)
            }
        }
        t.failure?.let { throw it }
        if (!t.job.isCancelled) return@coroutineScope t.calls.orEmpty()
        currentCoroutineContext().ensureActive()
        if (synchronized(lock) { b.now.isEmpty() }) throw IllegalStateException("The step was cut off.")
        null
    }

    private suspend fun windUp(id: String, t: Turn, why: String) {
        val calls = t.calls ?: return store.edit(id) { it.withoutCalls(t.id) }
        for (e in calls) {
            if (e.id == t.running) runCatching { world.cut(id) }.getOrDefault("").let { far -> stopped(id, e.id, "${Told.cut(why)}$far") }
            else if (store.chat(id)?.entry(e.id)?.tool?.state == ToolRun.State.FORMING) stopped(id, e.id, Told.skipped(why))
        }
    }

    private fun stopped(id: String, entry: String, output: String) = store.tool(id, entry, save = true) { it.copy(output = output, state = ToolRun.State.STOPPED) }

    /** Does one turn's calls, each with its result written into the chat. */
    private suspend fun steps(id: String, t: Turn) {
        val calls = t.calls!!
        val mixed = calls.size > 1 && calls.any { it.tool?.name == Questions.NAME }
        for (e in calls) {
            store.awaitHelm(id)
            val go = synchronized(lock) {
                t.job.ensureActive()
                if (busy[id]?.armed == true || wanted(id)) t.skip = true
                if (!t.skip && !mixed) t.running = e.id
                !t.skip
            }
            if (!go) {
                stopped(id, e.id, Told.skipped(SPOKE))
                store.trace(TurnTrace(id, t.id, 1, "tool", e.id, System.currentTimeMillis(), null, "skipped"))
                continue
            }
            if (mixed) {
                store.tool(id, e.id, save = true) {
                    it.copy(state = ToolRun.State.FAILED, output = "error: ask_user must be the only tool call in a turn. No calls in this turn ran. Finish any necessary work first, then ask separately.")
                }
                store.trace(TurnTrace(id, t.id, 1, "tool", e.id, System.currentTimeMillis(), 0L, "failed"))
                continue
            }
            val toolWallStart = System.currentTimeMillis()
            val toolMonoStart = clock()
            store.phase(id, Tools.title(e.tool!!), toolMonoStart)
            store.tool(id, e.id) { it.copy(state = ToolRun.State.RUNNING) }
            // Whatever goes wrong becomes the result, for the model to deal with.
            store.awaitHelm(id)
            var presented: ToolRun? = null
            var toolOutcome = "cancelled"
            val said = try {
                if (e.tool.name == Questions.NAME) {
                    val done = e.tool.copy(output = Questions.RECEIPT, state = ToolRun.State.DONE)
                    val questions = checkNotNull(done.questionResult).getOrThrow()
                    require(!questions.repeats(store.chat(id)!!.path, t.id)) {
                        "Address what the owner said before asking the same questions again."
                    }
                    presented = done
                }
                world.perform(id, e)
            } catch (x: CancellationException) {
                store.trace(TurnTrace(id, t.id, 1, "tool", e.id, toolWallStart, (clock() - toolMonoStart).coerceAtLeast(0L), "cancelled"))
                throw x
            } catch (x: Exception) {
                "error: ${x.message ?: x}"
            }
            val toolDurationMs = (clock() - toolMonoStart).coerceAtLeast(0L)
            store.awaitHelm(id)
            if (presented != null && !said.startsWith("error")) {
                toolOutcome = "done"
                synchronized(lock) {
                    t.job.ensureActive()
                    val text = checkNotNull(presented.questions).fallback
                    store.edit(id) { c -> c.update(e.id) { it.copy(text = text, tool = presented) } }
                    busy.getValue(id).armed = true
                    t.running = null
                }
            } else {
                val nextState = if (said.startsWith("error")) ToolRun.State.FAILED else if (synchronized(lock) { t.skip }) ToolRun.State.STOPPED else ToolRun.State.DONE
                toolOutcome = nextState.name.lowercase()
                store.tool(id, e.id, save = true) {
                    it.copy(output = said, state = nextState)
                }
                synchronized(lock) { t.running = null }
            }
            store.trace(TurnTrace(id, t.id, 1, "tool", e.id, toolWallStart, toolDurationMs, toolOutcome))
        }
    }

    /** One turn of the model, written into the chat as it arrives. */
    private suspend fun answer(id: String, t: Turn, nudge: String?) {
        var tries = 0
        var attempt = 0
        var failingSince = 0L
        val scheduled = synchronized(lock) { busy[id]?.takeIf { it.scheduled != null } }
        scheduled?.remaining?.let {
            check(it > 0) { "Reached the scheduled step limit" }
            scheduled.remaining = it - 1
        }
        var offlineSince = 0L
        while (true) {
            attempt++
            val before = store.chat(id) ?: throw CancellationException("deleted")
            val open = LinkedHashMap<String, String>() // call id → entry id
            val finalized = HashSet<String>()
            var talking: String? = null
            var talkingAs: Entry.Kind? = null
            var carry: String? = null
            val chosen = scheduled?.scheduled?.model ?: before.model
            var name = chosen.label
            var routeProvider: String? = null
            var routeModelId: String? = chosen.modelId
            var failure: InferenceEvent.Failed? = null
            var completed: InferenceEvent.Completed? = null
            var remoteCancelled = false
            val attemptWallStart = System.currentTimeMillis()
            val attemptMonoStart = clock()
            var recordedTrace = false
            fun recordModelTrace(outcome: String) {
                if (recordedTrace) return
                recordedTrace = true
                val usage = completed?.usage ?: failure?.usage
                store.trace(
                    TurnTrace.model(
                        chatId = id,
                        turnId = t.id,
                        attempt = attempt,
                        startedAt = attemptWallStart,
                        durationMs = (clock() - attemptMonoStart).coerceAtLeast(0L),
                        outcome = outcome,
                        provider = routeProvider,
                        modelId = routeModelId,
                        finishReason = completed?.finishReason?.wire,
                        usage = usage,
                    ),
                )
            }

            fun say(kind: Entry.Kind, text: String) {
                val at = talking
                if (at != null && talkingAs == kind) {
                    store.edit(id, save = false) { c -> c.update(at) { it.copy(text = it.text + text) } }
                } else if (text.isNotBlank()) {
                    val e = Entry(parent = store.chat(id)?.leaf, kind = kind, text = text.trimStart(), turn = t.id, model = name)
                    store.edit(id, save = false) { it.with(e) }
                    talking = e.id
                    talkingAs = kind
                    store.phase(id, if (kind == Entry.Kind.SAY) "Answering" else "Thinking", clock())
                }
            }
            fun call(u: ToolUse, more: Boolean) {
                talking = null
                talkingAs = null
                val at = open[u.id]
                if (at == null) {
                    val e = Entry(parent = store.chat(id)?.leaf, kind = Entry.Kind.TOOL, turn = t.id, model = name, tool = ToolRun(u.id, u.name, u.arguments))
                    open[u.id] = e.id
                    store.edit(id, save = false) { it.with(e) }
                    if (more) store.phase(id, "Preparing a step", clock())
                } else store.tool(id, at) { it.copy(name = u.name.ifEmpty { it.name }, args = if (more) it.args + u.arguments else u.arguments) }
            }

            store.phase(id, "Waiting for the model", clock())
            store.awaitHelm(id)
            try {
                world.ask(id, nudge).collect { ev ->
                    store.awaitHelm(id)
                    currentCoroutineContext().ensureActive()
                    when (ev) {
                        is InferenceEvent.Started -> {
                            name = ev.route.displayName.substringBefore(" · ").substringAfter(": ")
                            routeProvider = ev.route.provider.wire
                            routeModelId = ev.route.modelId
                        }
                        is InferenceEvent.Queued -> if (ev.ahead > 0) store.phase(id, "Waiting for the model (${ev.ahead} ahead)", clock())
                        is InferenceEvent.Delta -> say(Entry.Kind.SAY, ev.text)
                        is InferenceEvent.Thinking -> say(Entry.Kind.THINKING, ev.text)
                        is InferenceEvent.ToolDelta -> call(ToolUse(ev.id, ev.name, ev.arguments), more = true)
                        is InferenceEvent.ToolCall -> {
                            finalized += ev.call.id
                            call(ev.call, more = false)
                        }
                        is InferenceEvent.Carry -> carry = ev.json
                        is InferenceEvent.Failed -> failure = ev
                        is InferenceEvent.Completed -> {
                            completed = ev
                            store.edit(id, save = false) {
                                it.copy(spent = it.spent + (ev.usage.costMicrosUsd ?: 0), tokensIn = it.tokensIn + (ev.usage.inputTokens ?: 0), tokensOut = it.tokensOut + (ev.usage.outputTokens ?: 0))
                            }
                        }
                        is InferenceEvent.Progress -> {}
                        is InferenceEvent.Cancelled -> remoteCancelled = true
                    }
                }
            } catch (ce: CancellationException) {
                recordModelTrace("cancelled")
                throw ce
            } catch (e: Throwable) {
                recordModelTrace("error")
                throw e
            }
            // A stream that was cut off can end without saying so. From here to its calls nothing can cut in.
            currentCoroutineContext().ensureActive()

            val done = completed
            val incompleteTool = open.isNotEmpty() && open.keys.any { it !in finalized }
            if (failure == null && !remoteCancelled && done != null && open.isNotEmpty() && done.finishReason == FinishReason.LENGTH) {
                recordModelTrace("length")
                throw IllegalStateException("$name hit its output limit before finishing a step.")
            }
            val f = failure ?: when {
                remoteCancelled -> InferenceEvent.Failed(InferenceError(InferenceErrorCode.INTERRUPTED, "Inference was interrupted."))
                done == null -> InferenceEvent.Failed(InferenceError(InferenceErrorCode.INTERRUPTED, "The model connection ended early."))
                incompleteTool -> InferenceEvent.Failed(InferenceError(InferenceErrorCode.INTERRUPTED, "A step was cut off before it finished."))
                done.finishReason == FinishReason.ERROR || done.finishReason == FinishReason.CANCELLED ->
                    InferenceEvent.Failed(InferenceError(InferenceErrorCode.INTERRUPTED, "Inference ended before completion."))
                else -> null
            }
            if (f == null) {
                val made = store.chat(id)?.path.orEmpty().filter { it.turn == t.id }
                if (made.isEmpty()) {
                    recordModelTrace("empty")
                    throw IllegalStateException("$name sent an empty answer.")
                }
                recordModelTrace("ok")
                carry?.let { j -> store.edit(id, save = false) { c -> c.update(made.first().id) { it.copy(carry = j) } } }
                store.save(id)
                val calls = store.chat(id)?.path.orEmpty().filter { it.turn == t.id && it.kind == Entry.Kind.TOOL }
                if (calls.isNotEmpty()) runCatching { store.flush() }
                t.calls = calls
                return
            }
            recordModelTrace(if (remoteCancelled) "cancelled" else f.error.code.wire)
            val at = clock()
            if (tries++ == 0) failingSince = at
            val offline = f.error.code == InferenceErrorCode.NETWORK && !world.online()
            if (offline && offlineSince == 0L) offlineSince = at
            val offlineLimit = if (scheduled == null) OFFLINE_MS else 30_000L
            val expired = if (offline) at - offlineSince >= offlineLimit else at - failingSince > FAILING_MS
            if (!isRetryable(f.error) || expired) throw IllegalStateException(f.error.message)
            // Start the turn over; what arrived of it is dropped.
            store.edit(id, save = false) { c -> c.copy(entries = c.entries.filter { it.turn != t.id }, leaf = before.leaf) }
            store.phase(id, if (offline) "Waiting for a connection" else if (tries <= 1) "Trying again" else "Trying again (attempt $tries)", clock())
            if (offline) {
                withTimeoutOrNull(30_000) { while (!world.online()) delay(1_000) }
                tries = 0
            } else delay(minOf(30_000L, 1_000L shl minOf(tries, 5)))
        }
    }

    companion object {
        const val STOPPED = "Stopped"
        private const val SPOKE = "the owner sent a message"
        private const val OFFLINE_MS = 30 * 60_000L // how long to wait for a connection to come back
        private const val FAILING_MS = 2 * 60_000L // and for a model that can't be reached though there is one
        private val DIGITS = Regex("\\d+")
        private val RETRY = setOf(
            InferenceErrorCode.NETWORK, InferenceErrorCode.RATE_LIMITED, InferenceErrorCode.INTERRUPTED, InferenceErrorCode.BUSY,
        )
        private val TRANSIENT_HTTP = Regex("\\bHTTP\\s+(?:408|429|500|502|503|504|52\\d)\\b", RegexOption.IGNORE_CASE)
        private val TRANSIENT_PHRASES = listOf(
            "temporarily unavailable",
            "service unavailable",
            "overloaded",
            "try again later",
            "try again shortly",
            "bad gateway",
            "gateway timeout",
            "empty response",
            "couldn't reach",
        )

        internal fun isRetryable(error: InferenceError): Boolean {
            if (error.code in RETRY) return true
            if (error.code != InferenceErrorCode.PROVIDER_ERROR) return false
            val lower = error.message.lowercase()
            if ("grown too long" in lower) return false
            return TRANSIENT_HTTP.containsMatchIn(error.message) || TRANSIENT_PHRASES.any { it in lower }
        }
    }
}

/**
 * What stays of an answer that was cut short: its words. A call may be half
 * written, and a provider can refuse calls sent back without the data that
 * goes with a whole turn.
 */
internal fun Chat.withoutCalls(turn: String): Chat {
    val made = path.filter { it.turn == turn }
    if (made.none { it.kind == Entry.Kind.TOOL }) return this
    var at = made.first().parent
    val kept = made.filter { it.kind != Entry.Kind.TOOL }.map { e -> e.copy(parent = at).also { at = e.id } }
    return copy(entries = entries.filter { it.turn != turn } + kept, leaf = at)
}
