package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.InferenceError
import dev.mandel.layer.client.inference.InferenceErrorCode
import dev.mandel.layer.client.inference.InferenceEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal sealed class Wake(val chatId: String) {
    class Screen(val event: WatchWake) : Wake(event.chatId)
    class Messages(chatId: String, val quiescent: Boolean = false, val calls: List<Entry> = emptyList()) : Wake(chatId)
}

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
    fun endedCallTurn(id: String, calls: List<Entry>): Boolean = false
    /** Stops the commands a chat has running. */
    suspend fun kill(id: String)
    /** Closes the session of a call that was cut off, and says how far it got. */
    suspend fun cut(id: String): String
    /** The work is over: its screen goes, and [leaf] is where the chat ended. */
    suspend fun leave(id: String, leaf: String?)
    fun online(): Boolean
    fun linuxState(): Linux.State = Linux.State.NONE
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
    private val ended: (String, Boolean) -> Unit = { _, _ -> },
    private val notice: (String, String, String) -> Boolean = { _, _, _ -> false },
    private val active: ActiveRuns? = null,
    private val appUpdateTime: Long = 0L,
    private val freezeCharts: (Chat, Entry) -> List<Attached> = { _, _ -> emptyList() },
) {
    /** Held for anything that decides who reads a message: it's always in one place, and a run can't end unaware of one. */
    internal var checkingAdmission: (Execution) -> Unit = {}
    internal var admitting: (Execution,String) -> Unit = { _,_ -> }
    internal var originAdmissionWaitMs: Long = 90_000L
    internal val lock = Any()
    internal var attachScreen: (Run) -> Run = { it }
    internal var retireWatch: (String) -> Unit = {}
    internal var ready: (WatchWake) -> Boolean = { false }
    internal var delivered: (WatchWake) -> Unit = {}
    internal val agents = AgentRuntime(store, this, world::linuxState)
    private val screens = mutableMapOf<String, Wake.Screen>()
    private val messages = mutableMapOf<String, Wake.Messages>()

    internal var ownerTurn: (String) -> Unit = {}
    internal var idleWatch: (String) -> Unit = {}
    private val owners = mutableMapOf<String, Job>()
    private val recoveredRoots = mutableSetOf<String>()

    private fun own(root: String, job: Job) {
        owners[root] = job
        job.invokeOnCompletion { synchronized(lock) { owners.remove(root, job) } }
    }

    // On a cold background start, attach recovered child work and subsequent
    // coordinator replies to the JobService before admitting the first child.
    internal suspend fun resumeBackground() = kotlinx.coroutines.supervisorScope {
        val owner = currentCoroutineContext().job
        synchronized(lock) {
            owner.ensureActive()
            val roots = recoveredRoots.filter { it !in owners }
            recoveredRoots.removeAll(roots.toSet())
            for (root in roots) own(root, owner)
            if (roots.isNotEmpty()) {
                agents.restoreQueued(store.swarm.queuedDeliveries().filter { it.first in roots })
                roots.forEach(agents::maybeWakeQuiescent)
            }
        }
    }

    internal fun authority(id: String) = synchronized(lock) { busy[id]?.authority ?: TurnAuthority.Interactive }
    internal fun markAppPrivate(id: String) {
        val limits = synchronized(lock) {
            val run = busy[id] ?: return
            Restrictions(run.limits?.off.orEmpty(), true).also { run.limits = it }
        }
        store.swarm.restrict(id, limits)
    }

    internal fun restrictions(id: String) = synchronized(lock) { busy[id]?.limits }

    // The caller pins and loads a cold chat before taking this lock. The durable
    // claim stays unadmitted if a question or an owner turn won the race.
    internal suspend fun admitWatch(event: WatchWake, background: Boolean, admit: () -> Boolean): Boolean =
        kotlinx.coroutines.supervisorScope {
            val id = event.chatId
            val owner = currentCoroutineContext().job
            val run = synchronized(lock) {
                owner.ensureActive()
                val chat = store.open.value[id]
                if (chat == null || chat.agent != null || chat.pendingQuestions() != null ||
                    id in busy || id in deferred || id in screens || id in owners || !admit()) null
                else {
                    if (background) own(id, owner)
                    launchRun(id, emptyList(), null, resumable = false, wake = event, automatic = true) { work(id) }
                }
            } ?: return@supervisorScope false
            run.job.join()
            true
        }

    internal fun needsBackgroundDispatch() = synchronized(lock) { recoveredRoots.isNotEmpty() }

    internal fun watchWake(id: String) = synchronized(lock) { busy[id]?.wake }
    internal fun cancelWake(id: String, token: String) = synchronized(lock) {
        if (screens[id]?.event?.id == token) screens.remove(id)
    }

    internal fun cancelWakes(id: String) = synchronized(lock) {
        screens.remove(id)
        messages.remove(id)
        retireWatch(id)
    }

    internal fun wakeCall(id: String, text: String): Unit = synchronized(lock) {
        val chat = store.chat(id) ?: return@synchronized
        if (chat.archivedAt != null || Tools.Group.CALLS in chat.off || busy[id]?.stopped == true) return@synchronized
        val entry = Entry(parent = null, kind = Entry.Kind.MESSAGE, sender = "Helm", channel = "call", text = text)
        wake(Wake.Messages(id, calls = listOf(entry)))
        Unit
    }

    private fun drainMessages(id: String, pending: Wake.Messages): Boolean {
        val appended = agents.drain(id, pending.quiescent)
        if (pending.calls.isEmpty()) return appended
        store.appendMessages(id, pending.calls, emptyList())
        messages[id] = Wake.Messages(id)
        return true
    }

    internal fun wake(event: WatchWake) = wake(Wake.Screen(event))

    internal fun wake(wake: Wake): Boolean = synchronized(lock) {
        val id = wake.chatId
        when (wake) {
            is Wake.Screen -> {
                if (!ready(wake.event) || id in screens || store.open.value[id] == null) return false
                screens[id] = wake
            }
            is Wake.Messages -> {
                val prior = messages[id]
                messages[id] = if (prior == null) wake else Wake.Messages(id,
                    prior.quiescent || wake.quiescent, prior.calls + wake.calls)
                busy[id]?.signal?.trySend(Unit)
            }
        }
        deliver(id)
        true
    }

    internal fun checkAssignment(root: String, fromOwner: Boolean = false) {
        val run = busy[root] ?: return
        if (run.scheduled != null) check(!fromOwner && !run.closing) {
            "A scheduled routine owns this team. Try again when it finishes."
        }
    }

    // AgentRuntime holds lock. A completion can change liveness without posting anything.
    internal fun swarmChanged(root: String, delegated: Boolean = false) {
        val run = busy[root]?.takeIf { it.scheduled != null } ?: return
        if (delegated) run.delegated = true
        run.signal?.trySend(Unit)
    }

    private fun deliver(id: String, notified: Boolean = false): Boolean {
        if (id in busy || id in deferred || (id !in screens && id !in messages)) return false
        val chat = store.chat(id) ?: return false
        chat.agent?.let { link ->
            if (store.swarm.groupSummary(link.rootId).value.allocated.none { it.chatId == id }) {
                messages.remove(id)
                return false
            }
        }
        if (chat.pendingQuestions() != null) return false
        // Commit an idle notice under the same lock as admission. A stale hint
        // alone must never launch a run. Ordinary messages can still ride a watch.
        val pending = messages[id]
        val hasMessages = if (pending?.quiescent == true) {
            val appended = drainMessages(id, pending)
            messages.remove(id)
            appended
        } else pending != null
        val event = screens.remove(id)?.event?.takeIf(ready)
        if (event == null && !hasMessages) return false
        launchRun(id, emptyList(), null, resumable = false, wake = event, automatic = true,
            notified = notified) { work(id) }
        return true
    }

    private fun readMessages(id: String, starting: Boolean = false): Boolean = synchronized(lock) {
        val run = busy.getValue(id)
        if (run.stopped || run.armed || (id in screens && run.scheduled == null) || id !in messages) return false
        // An unattended reply must enter its own restricted turn.
        if (run.authority == TurnAuthority.Interactive && store.swarm.restricted(id)) return false
        if (!starting && agents.hasRequest(id)) return false
        val pending = messages.getValue(id)
        val appended = drainMessages(id, pending)
        if (!agents.hasRequest(id) || store.swarm.pendingDeliveries(id).isEmpty()) messages.remove(id)
        if (appended && run.scheduled != null && agents.idle(id)) run.delegated = false
        appended
    }

    private val busy = HashMap<String, Busy>()
    private val deferred = mutableMapOf<String,List<Ask>>()
    @Volatile internal var foreground = true
    internal fun forgetQueued(id: String) { synchronized(lock) { retireWatch(id); deferred.remove(id) } }

    internal fun resumeQueued() = synchronized(lock) {
        if (!foreground) return@synchronized
        for ((id,asks) in deferred.toMap()) {
            if (id in busy) continue
            deferred.remove(id)
            if (read(id,listOf(asks.first()))) start(id,asks.drop(1))
        }
    }

    init { store.wrote = unread::saved }

    internal enum class YieldReason { TriggerDisposition, Questions, AgentWait }

    private class Busy(
        val child: AgentLink?, val authority: TurnAuthority, @Volatile var limits: Restrictions?,
        val background: Boolean, val execution: Execution?, val resumable: Boolean,
        val wake: WatchWake?, val budget: ProgramBudget?,
    ) {
        var pendingNotice: Pair<String, String>? = null
        var notified = false
        var posted = false
        var reason: YieldReason? = null
        val scheduled get() = execution?.spec
        val signal = execution?.let { Channel<Unit>(Channel.CONFLATED) }
        var delegated = false
        var closing = false
        var remaining = scheduled?.let { it.maxSteps ?: 20 }
        var outcome: Outcome? = null
        lateinit var job: Job
        var turn: Turn? = null
        /** Said to be read this moment, while the turn it cut short winds up. */
        var now: List<Ask> = emptyList()
        var killer: Job? = null
        var stopped = false
        val armed get() = reason != null
        /** The end of the chat when this began. What's after it is this run's. */
        var beforeLeaf: String? = null
        /** A routine that found nothing worth telling. Its report stays quiet too. */
        val quiet get() = execution != null && execution.reply == null && execution.effects.notice == null &&
            execution.effects.disposition?.action == TriggerAction.Resolve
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
        child(id)?.let { checkAssignment(it.rootId, fromOwner = true) }
        val earlier = if (b == null) deferred.remove(id) else null
        if (earlier != null) {
            if (read(id,listOf(earlier.first()))) start(id,earlier.drop(1) + ask)
            return@synchronized
        }
        when {
            b == null -> { make(); if (read(id, listOf(ask), seen)) start(id) }
            b.authority.unattendedCoordinator -> queue(id) { it.put(ask.copy(how = How.AFTER)) }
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
        if (!read(id, listOf(Ask(newId(), text, emptyList(), How.NEXT)))) return false
        start(id)
        true
    }

    // Keep worker admission, the durable transition and the tool fence in one critical section.
    internal fun disposed(id: String, disposition: Disposition, record: () -> Unit = {}) = synchronized(lock) {
        val run = busy.getValue(id)
        val execution = requireNotNull(run.execution)
        if (disposition.action == TriggerAction.Resolve) {
            val active = agents.activeWorkers(id)
            check(active.isEmpty()) {
                "Cannot resolve while workers are still active (${active.joinToString { it.name }}). " +
                    "Quiet the swarm first (stop them or let them finish), then call trigger.resolve() again."
            }
        }
        record()
        execution.effects.disposition = disposition
        run.reason = YieldReason.TriggerDisposition
        closeAssignment(id, run)
    }

    internal fun yieldAgentWait(id: String): Boolean = synchronized(lock) {
        val run = busy[id] ?: return false
        run.reason = YieldReason.AgentWait
        run.child != null && messages.remove(id) != null
    }

    internal fun boardPosted(id: String) = synchronized(lock) { busy[id]?.posted = true }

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
        if (busy[id]?.authority?.unattendedCoordinator == true) return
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
        check(id)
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
        ownerTurn(id)
        unread.read(id, asks)
        store.edit(id) { c -> asks.fold(c) { to, a -> to.with(Entry(a.id, to.leaf, Entry.Kind.OWNER, a.text.trim(), files = a.files, seen = seen)) } }
        if (store.open.value[id] != null) return true
        for (a in asks) drafts.add(null, a.text, a.files, a.id)
        drafts.save()
        unread.forget(id)
        return false
    }

    internal fun queueNotice(id: String, title: String, body: String) = synchronized(lock) {
        val run = busy.getValue(id)
        check(!run.stopped && Tools.canNotify(run.authority, store.chat(id)?.off.orEmpty(), run.limits?.privateData == true))
        run.pendingNotice = title to body
    }

    /** Reads what has waited long enough, one at a time of what's for when the work is [done]. False if there was nothing. */
    private fun readNext(id: String, done: Boolean = false): Boolean = synchronized(lock) {
        val b = busy.getValue(id)
        if (b.stopped || b.authority.unattendedCoordinator) return false
        val q = store.run(id)?.queued.orEmpty()
        val asks = (b.now + q.filter { it.how == How.NEXT }).ifEmpty { if (done) q.take(1) else emptyList() }
        if (asks.isEmpty()) return false
        read(id, asks)
        b.notified = false
        b.pendingNotice = null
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
        synchronized(lock) {
            for ((root, claim) in store.swarm.assignments()) {
                if (root in busy) continue
                store.chat(root)?.let { reconcileInterruptedTools(root, it) }
                for (member in store.swarm.groupSummary(root).value.allocated) {
                    if (member.state == MemberState.Working)
                        store.chat(member.chatId)?.let { reconcileInterruptedTools(member.chatId, it) }
                }
                store.swarm.endAssignment(root, claim)
            }
            val queued = store.swarm.queuedDeliveries()
            for ((root, id) in store.swarm.working()) if (id !in busy) {
                store.chat(id)?.let { reconcileInterruptedTools(id, it) }
                store.swarm.setMemberState(root, id, MemberState.Stopped)
            }
            if (foreground) agents.restoreQueued(queued)
            else recoveredRoots += queued.map { it.first }
        }
        val pendingRuns = active?.left.orEmpty()
        val resumed = HashSet<String>()
        if (resumeActive && pendingRuns.isNotEmpty()) {
            for ((id, run) in pendingRuns) {
                if (!ActiveRuns.eligible(run, nowMs, appUpdateTime)) continue
                synchronized(lock) {
                    if (id in busy) return@synchronized
                    val c = store.chat(id) ?: return@synchronized
                    if (c.agent != null) return@synchronized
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
            for (a in asks) if (c?.entry(a.id) == null && !drafts.has(a.id)) drafts.add(if (c == null) null else id, a.text, a.files, a.id)
        }
        drafts.save()
        unread.recovered()
        active?.consumed()
        synchronized(lock) {
            val roots = store.swarm.unreportedRoots()
            if (foreground) roots.forEach(agents::maybeWakeQuiescent) else recoveredRoots += roots
        }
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
        retireWatch(id)
        unread.read(id, listOf(Ask(e.id, e.text, e.files, How.NEXT)))
        store.edit(id) { it.with(e) }
    }

    // ---- runs ----

    internal fun finishedNormally(id: String) = synchronized(lock) {
        busy[id]?.let { !it.stopped && !it.job.isCancelled && it.outcome == null && it.wake == null } == true
    }

    fun working(id: String) = synchronized(lock) { id in busy }

    /** Changes a chat nothing is working in, and with [go] answers it. */
    fun idle(id: String, go: Boolean, f: () -> Unit): Unit = synchronized(lock) {
        if (id in busy) return
        f()
        if (go) start(id)
    }

    suspend fun join(id: String) = synchronized(lock) { busy[id]?.job }?.join()

    fun stop(id: String): Unit = synchronized(lock) {
        agents.cancelRequest(id)
        val b = busy[id] ?: return
        store.transition(id) { ScreenOwnership.Stopped }
        b.stopped = true
        if (b.scheduled != null) closeAssignment(id, b)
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

    internal fun elapsedSince(at: Long) = (clock() - at).coerceAtLeast(0L)

    internal fun child(id: String) = synchronized(lock) { busy[id]?.child ?: store.open.value[id]?.agent }

    internal fun execution(id: String) = synchronized(lock) { busy[id]?.execution }
    internal fun scheduledSpec(id: String) = synchronized(lock) { busy[id]?.scheduled }

    /** An originating chat may be busy. Retry admission after each,
     * joining outside the lock so cancellation never stops someone else's turn. */
    private sealed interface Admission {
        data class Admitted(val busy: Busy) : Admission
        data object Gone : Admission
        data class Skipped(val reason: String) : Admission
    }

    private suspend fun admit(id: String, run: Execution, prompt: String): Admission {
        val spec = run.spec
        val context = currentCoroutineContext()
        val boundedOrigin = run.targetsOrigin && run.reply == null
        val waitUntil = if (boundedOrigin) System.currentTimeMillis() + originAdmissionWaitMs else Long.MAX_VALUE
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
                    if (run.targetsOrigin) {
                        if (id != run.source || id != spec.chatId || id != run.targetChatId || existing == null) return Admission.Gone
                        if (boundedOrigin && id in deferred) {
                            skipped = "Skipped while owner message is queued"
                            return@synchronized null
                        }
                        if (boundedOrigin && existing.pendingQuestions() != null) {
                            skipped = "Skipped while waiting for owner answer"
                            return@synchronized null
                        }
                    }
                    if (spec.threadMode == ConversationMode.NEW_CHAT && run.reply == null) {
                        check(run.targetChatId == null && existing == null) { "Expected a fresh chat" }
                    }
                    if (existing != null) {
                        check(existing.agent == null) { "A worker cannot coordinate a routine" }
                        val child = busy.values.firstOrNull { it.child?.rootId == id }
                        if (child != null) return@synchronized child.job
                        owners[id]?.let { return@synchronized it }
                        if (id in messages || id in screens || id in recoveredRoots || !agents.idle(id) ||
                            store.swarm.pendingDeliveries(id).isNotEmpty() || store.swarm.hasUnreported(id)) {
                            skipped = "Skipped while the chat has pending swarm or watch work"
                            return@synchronized null
                        }
                    }
                    admitting(run,id)
                    if (existing == null) store.add(Chat(id,spec.name,model = spec.model,off = spec.off,
                        originRoutineId = run.jobId,originRunId = run.lease?.id ?: run.claimId))
                    store.edit(id) { chat -> chat.with(Entry(parent = chat.leaf,kind = Entry.Kind.OWNER,text = prompt,
                        files = run.reply?.files.orEmpty(), routineRunId = run.claimId, model = spec.name)) }
                    return Admission.Admitted(launchRun(id, emptyList(), run, budget = context[ProgramBudget]) { work(id) })
                }
                check(run.targetsOrigin) { "The scheduled chat is busy" }
                active.job
            }
            skipped?.let { return Admission.Skipped(it) }
            if (boundedOrigin) {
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
            Admission.Gone -> {
                if (execution.targetsOrigin && id == execution.source && spec.chatId == id && store.missing(id)) {
                    return Outcome(ResultKind.Failed, "Linked chat deleted", originMissing = true)
                }
                return Outcome(ResultKind.Failed, "The scheduled chat is unavailable")
            }
            is Admission.Skipped -> return Outcome(ResultKind.Stopped, admission.reason, neutral = true)
        }
        store.sort()
        try {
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
        wake: WatchWake? = null,
        automatic: Boolean = false,
        budget: ProgramBudget? = null,
        notified: Boolean = false,
        doing: suspend () -> Unit,
    ): Busy {
        val chat = store.chat(id)
        val child = chat?.agent
        val authority = when {
            child != null -> TurnAuthority.Child
            spec != null -> TurnAuthority.Routine
            automatic -> TurnAuthority.Resumption
            else -> TurnAuthority.Interactive
        }
        val owner = if (automatic) owners[child?.rootId ?: id] else null
        val off = store.open.value[id]?.off.orEmpty()
        if (wake != null) store.swarm.restrict(id, Restrictions(wake.off + off, wake.privateData))
        if (spec != null) {
            store.swarm.restrict(id, Restrictions(spec.off + off, spec.hasPrivateTriggerData))
            store.swarm.beginAssignment(id, spec.claimId)
        }
        val limits = if (authority.unattendedCoordinator) store.swarm.limits(id) else null
        val b = Busy(child, authority, limits, owner != null || spec?.background == true, spec,
            resumable = child == null && spec == null && resumable, wake = wake,
            budget = budget ?: child?.let { busy[it.rootId]?.budget })
        b.notified = notified
        busy[id] = b
        val run = Run(id, startedAt, "Starting", statusAt = clock(), queued = queued, routineModel = spec?.spec?.model,
            rootId = child?.rootId ?: id, claimId = spec?.claimId, routineId = spec?.jobId, chatModel = chat?.model?.label)
        store.begin(if (spec == null && child == null) attachScreen(run) else run)
        if (wake != null && ready(wake)) delivered(wake)
        if (b.resumable) active?.mark(id, startedAt, appUpdateTime, resumeCount)
        keep(id)
        if (spec == null && owner == null) began()
        // Even one stopped at once has to run its ending.
        val beforeLeaf = chat?.leaf
        b.beforeLeaf = beforeLeaf
        val parent: kotlin.coroutines.CoroutineContext = owner ?: kotlin.coroutines.EmptyCoroutineContext
        b.job = scope.launch(b.budget?.let { parent + it } ?: parent, start = CoroutineStart.ATOMIC) {
            try {
                val context = currentCoroutineContext()
                context.ensureActive()
                if (spec != null) synchronized(lock) { own(id, context.job) }
                val work = runCatching { if (automatic) kotlinx.coroutines.withTimeout(300000L) { doing() } else doing() }
                if (work.exceptionOrNull() !is CancellationException) store.finishWork(id)
                work.getOrThrow()
                if (spec != null) {
                    val path = store.chat(id)?.path.orEmpty()
                    val start = beforeLeaf?.let { leaf ->
                        val idx = path.indexOfLast { it.id == leaf }
                        if (idx >= 0) idx + 1 else 0
                    } ?: 0
                    val added = if (start in 0..path.size) path.subList(start, path.size) else path
                    val said = plain(added.lastOrNull { it.kind == Entry.Kind.SAY || it.kind == Entry.Kind.PROBLEM }?.text.orEmpty())
                        .lineSequence().firstOrNull().orEmpty()
                    b.outcome = if (spec.lease != null && spec.effects.disposition == null)
                        Outcome(ResultKind.Failed, "Finished without a disposition")
                    else Outcome(ResultKind.Success, said)
                }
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
        if (!b.stopped && b.authority != TurnAuthority.Resumption) giveBack(id, b) // what came after a stop is for a new run
        store.edit(id) { it.with(Entry(parent = it.leaf, kind = Entry.Kind.PROBLEM, text = why)) }
    }

    // Fence delivery before cancelling. Child finish() also takes lock, so join outside it.
    private fun closeAssignment(root: String, run: Busy) {
        if (run.closing) return
        run.closing = true
        agents.forgetQueued(root)
        messages.remove(root)
        for ((id, child) in busy.filterValues { it.child?.rootId == root }) {
            messages.remove(id)
            if (!child.stopped) stop(id)
        }
    }

    // A chained wake bypasses ended(). Post before admission and carry only
    // suppression of the ordinary completion through the automatic chain.
    private fun postNotice(id: String, run: Busy): Boolean {
        if (run.stopped || run.outcome != null || run.reason == YieldReason.Questions) return false
        val (title, body) = run.pendingNotice ?: return run.notified
        if (run.job.isCancelled) return false
        return notice(id, title, body) || run.notified
    }

    private suspend fun finish(id: String, b: Busy) {
        if (b.scheduled != null) synchronized(lock) {
            closeAssignment(id, b)
            busy.values.filter { it.child?.rootId == id }.map { it.job }
        }.joinAll()
        synchronized(lock) { b.killer }?.join()
        runCatching { world.leave(id, store.chat(id)?.leaf) }
        if (b.resumable) runCatching { store.flush() }
        synchronized(lock) {
            // One the owner stopped has nothing new for them.
            if (b.child == null && !b.stopped && !b.quiet && store.chat(id)?.saidSince(b.beforeLeaf) == true) store.answered(id)
            val left = b.now.map { it.copy(how = How.NEXT) } + store.run(id)?.queued.orEmpty()
            b.execution?.let {
                store.swarm.endAssignment(id, it.claimId)
                messages.remove(id)
                owners.remove(id)
            }
            b.notified = postNotice(id, b)
            busy.remove(id)
            val retiring = b.child?.let { link ->
                busy[link.rootId]?.closing == true ||
                    store.swarm.groupSummary(link.rootId).value.allocated.none { it.chatId == id }
            } == true
            if (retiring) {
                messages.remove(id)
                store.end(id)
                unread.hold(id, emptyList())
                return
            }
            // Messages can arrive during leave(). Start with a Next step even behind a When done.
            if (left.isNotEmpty()) {
                if (b.background && !foreground) {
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
            if (b.resumable) active?.clear(id)
            val caller = b.child != null && agents.requestDelivered(id)
            if (caller) {
                if (b.outcome?.kind == ResultKind.Failed) runCatching { agents.fail(id, b.outcome?.text.orEmpty()) }
                else agents.childStopped(id)
            }
            if (deliver(id, b.notified)) return
            b.child?.let { link ->
                if (b.reason != YieldReason.AgentWait)
                    runCatching { store.swarm.setMemberState(link.rootId, id, MemberState.Stopped) }
            }
            store.end(id)
            idleWatch(id)
            unread.hold(id, emptyList())
            b.child?.let { agents.resumeQueued(it.rootId) }
            if (!caller && b.child != null && !b.stopped && b.outcome?.kind == ResultKind.Failed) {
                runCatching { agents.fail(id, b.outcome?.text.orEmpty()) }
            }
            b.child?.let { agents.maybeWakeQuiescent(it.rootId) }
        }
        if (b.scheduled == null && b.child == null) ended(id, b.notified)
    }

    private suspend fun awaitAssignment(id: String): Boolean {
        while (true) {
            val signal = synchronized(lock) {
                val run = busy.getValue(id)
                if (run.stopped || run.armed) return false
                if (readMessages(id)) return true
                if (agents.idle(id)) {
                    if (!run.delegated) return false
                    run.delegated = false
                    store.edit(id) { it.with(Entry(parent = it.leaf, kind = Entry.Kind.MESSAGE,
                        sender = "Helm", channel = "board", text = "Workers finished without further findings. Synthesize now.")) }
                    return true
                }
                check((run.remaining ?: 0) > 0) { "Reached the scheduled step limit" }
                store.phase(id, "Waiting for workers", clock())
                requireNotNull(run.signal)
            }
            signal.receive()
        }
    }

    private fun canYieldCallTurn(id: String): Boolean = synchronized(lock) {
        val run = busy[id] ?: return false
        if (run.authority != TurnAuthority.Resumption) return false
        if (run.child != null || run.scheduled != null || run.stopped || run.armed) return false
        val trigger = store.chat(id)?.path?.lastOrNull {
            it.kind == Entry.Kind.MESSAGE || it.kind == Entry.Kind.OWNER
        }
        trigger?.kind == Entry.Kind.MESSAGE && trigger.channel == "call"
    }

    private suspend fun work(id: String) {
        val child = store.chat(id)?.agent
        var turns = 0
        // Bind a private request before startup can fail. Later requests wait for a fresh run.
        if (child?.kind == AgentKind.DIRECT) readMessages(id, starting = true)
        world.arrive(id)
        var lastDid = ""
        var repeats = 0
        var nudge: String? = null
        while (true) {
            store.awaitHelm(id)
            if (child != null) check(++turns <= AgentPolicy.MAX_TURNS) { "Reached the child turn limit" }
            if (authority(id) == TurnAuthority.Resumption) check(++turns <= 20) { "Reached automatic turn limit" }
            readNext(id)
            readMessages(id)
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
            val reason = synchronized(lock) { busy[id]?.reason }
            if (reason == YieldReason.TriggerDisposition) {
                turn(id) { finalTurn ->
                    store.change(id) { it.copy(turnId = finalTurn.id) }
                    answer(id, finalTurn, null)
                }
            }
            if (reason != null) return
            if (calls.isNotEmpty() && world.endedCallTurn(id, calls) && canYieldCallTurn(id)) {
                if (readNext(id, done = true)) continue
                return
            }
            if (calls.isEmpty()) {
                if (child != null) synchronized(lock) {
                    val turn = store.run(id)?.turnId
                    val reply = store.chat(id)?.path.orEmpty().filter { it.turn == turn && it.kind == Entry.Kind.SAY }
                        .joinToString("\n") { it.text }
                    val run = busy.getValue(id)
                    if (!run.stopped && !run.posted) agents.complete(id, reply)
                    run.posted = false
                }
                if (scheduledSpec(id) != null) {
                    if (!awaitAssignment(id)) return
                } else if (!readNext(id, done = true) && !readMessages(id)) return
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
                val why = if (execution(id)?.effects?.disposition != null) "the routine result was already recorded" else SPOKE
                stopped(id, e.id, Told.skipped(why))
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
                    busy.getValue(id).reason = YieldReason.Questions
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
        val scheduled = synchronized(lock) { busy[id]?.takeIf { it.scheduled != null } }
        val disposition = scheduled?.execution?.effects?.disposition
        if (disposition == null) scheduled?.remaining?.let {
            check(it > 0) { "Reached the scheduled step limit" }
            scheduled.remaining = it - 1
        }
        val before = store.chat(id) ?: throw CancellationException("deleted")
        val chosen = scheduled?.scheduled?.model ?: before.model
        val sink = object : TurnSink {
            override fun currentChat(): Chat? = store.chat(id)
            override fun addEntry(entry: Entry) = store.edit(id, save = false) { it.with(entry) }
            override fun updateEntry(entryId: String, transform: (Entry) -> Entry) =
                store.edit(id, save = false) { c -> c.update(entryId, transform) }
            override fun updateTool(entryId: String, transform: (ToolRun) -> ToolRun) =
                store.tool(id, entryId, save = false, transform)
            override fun rollbackTurn(turnId: String, beforeLeaf: String?) =
                store.edit(id, save = false) { c -> c.copy(entries = c.entries.filter { it.turn != turnId }, leaf = beforeLeaf) }
            override fun recordUsage(costMicrosUsd: Long, inputTokens: Long, outputTokens: Long) =
                store.edit(id, save = false) {
                    it.copy(
                        spent = it.spent + costMicrosUsd,
                        tokensIn = it.tokensIn + inputTokens,
                        tokensOut = it.tokensOut + outputTokens,
                    )
                }
            override fun phase(status: String, at: Long, attempt: Int) = store.phase(id, status, at, attempt)
            override suspend fun awaitReady() { store.awaitHelm(id) }
            override fun recordTrace(
                attempt: Int,
                startedAt: Long,
                durationMs: Long,
                outcome: String,
                provider: String?,
                modelId: String?,
                finishReason: String?,
                usage: dev.mandel.layer.client.inference.Usage?,
                offerId: String?,
                upstream: String?,
                servedTier: String?,
            ) {
                store.trace(
                    TurnTrace.model(
                        chatId = id,
                        turnId = t.id,
                        attempt = attempt,
                        startedAt = startedAt,
                        durationMs = durationMs,
                        outcome = outcome,
                        provider = provider,
                        modelId = modelId,
                        finishReason = finishReason,
                        usage = usage,
                        offerId = offerId,
                        upstream = upstream,
                        servedTier = servedTier,
                    ),
                )
            }
            override fun commitTurn(turnId: String, carry: String?): List<Entry> {
                val chat = store.chat(id) ?: throw CancellationException("deleted")
                val made = chat.path.filter { it.turn == turnId }
                for (entry in made) if (entry.kind == Entry.Kind.SAY) {
                    val files = freezeCharts(chat, entry)
                    if (files.isNotEmpty()) store.edit(id, save = false) { c ->
                        c.update(entry.id) { it.copy(files = it.files + files) }
                    }
                }
                carry?.let { j ->
                    made.firstOrNull()?.let { first ->
                        store.edit(id, save = false) { c -> c.update(first.id) { it.copy(carry = j) } }
                    }
                }
                store.save(id)
                val calls = store.chat(id)?.path.orEmpty().filter { it.turn == turnId && it.kind == Entry.Kind.TOOL }
                if (calls.isNotEmpty()) runCatching { store.flush() }
                return calls
            }
        }
        val result = ModelTurn.run(
            turnId = t.id,
            chosen = chosen,
            sink = sink,
            clock = clock,
            online = world::online,
            ask = { world.ask(id, nudge) },
            offlineLimitMs = if (scheduled == null && currentCoroutineContext()[ProgramBudget] == null) OFFLINE_MS else 5 * 60_000L,
            failingLimitMs = FAILING_MS,
            disposition = disposition,
        )
        t.calls = result.calls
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
            "stream ended unexpectedly",
            "ended unexpectedly before completion",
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
