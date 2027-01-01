package dev.mandel.layer.helm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import dev.mandel.layer.helm.call.CallSummary
import dev.mandel.layer.helm.call.listenOnly
import dev.mandel.layer.helm.call.ongoing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Keeps Helm alive while it works, and shows what it's doing. */
class RunService : Service() {
    private val scope = MainScope()
    private var following = false
    private val resuming = MutableStateFlow(false)
    private val awake by lazy { getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "helm:run") }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val token = intent?.getStringExtra(TOKEN)
        val resume = intent?.action == RESUME
        if (resume) resuming.value = true
        try {
            manager(this)
            val initial = when {
                token != null -> Notification.Builder(this, WORKING)
                    .setSmallIcon(R.drawable.ic_helm_status).setContentTitle("Starting routine").setOngoing(true).build()
                resume -> Notification.Builder(this, WORKING)
                    .setSmallIcon(R.drawable.ic_helm_status).setContentTitle("Resuming work after update").setOngoing(true).build()
                else -> working()
            }
            startForeground(ID, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            running = true
            if (!following) awake.acquire(6 * 60 * 60_000L)
        } catch (e: Exception) {
            if (resume) resuming.value = false
            if (token != null) jobs.scope.launch { jobs.rejected(token, e) } else jobs.failed(e)
            stopSelfResult(startId)
            return START_NOT_STICKY
        } finally {
            JobReceiver.release(intent?.getStringExtra(HANDOFF))
        }
        if (intent?.action == HANGUP_CALL || intent?.action == TAKEOVER_CALL || intent?.action == DETACH_CALL) {
            val id = intent.identifier
            if (id != null && agent.calls.allCalls.value.any { it.id == id && it.ongoing }) {
                when (intent.action) {
                    HANGUP_CALL -> agent.callAction { hangup(id) }
                    DETACH_CALL -> agent.callAction { detach(id) }
                    else -> agent.callAction { takeOver(id) }
                }
            }
        }
        if (intent?.action == STOP_TASK) {
            val chat = intent.getStringExtra(CHAT)
            val id = intent.identifier
            if (chat != null && id != null) agent.stopTask(chat, id)
        }
        if (intent?.action == STOP_WATCH) {
            val id = intent.getStringExtra(CHAT)
            val watch = intent.getStringExtra(WATCH_TOKEN)
            if (id != null && watch != null) agent.stopWatching(id, watch)
        }
        if (intent?.action == STOP_ALL) {
            intent.getStringExtra(CHAT)?.let { root ->
                scope.launch(Dispatchers.IO) {
                    runCatching { agent.stopAllAgents(root) }.onFailure(jobs::failed)
                }
            }
        }
        if (intent?.action == STOP) {
            intent.getStringExtra(CHAT)?.let(agent::stop)
            intent.getStringExtra(JOB)?.let { job -> intent.identifier?.let { jobs.stopCurrentRun(job, it) } }
        }
        if (token != null) jobs.foreground.value[token]?.let { task ->
            scope.launch(Dispatchers.IO) { jobs.execute(task) }
        }
        if (resume) {
            scope.launch(Dispatchers.IO) {
                try {
                    withTimeoutOrNull(15_000) { runCatching { agent.awaitRecovered() } }
                } finally {
                    resuming.value = false
                }
            }
        }
        if (!following) {
            following = true
            scope.launch {
                val costs = launch {
                    agent.activeGroups.map { it.keys }.distinctUntilChanged().collectLatest { roots ->
                        if (roots.isEmpty()) usage.value = emptyMap()
                        else combine(roots.map { root -> agent.boardUsageFlow(root).map { root to it } }) {
                            it.toMap()
                        }.collect { usage.value = it }
                    }
                }
                while (true) {
                    manager(this@RunService).notify(ID, working())
                    val boards = combine(agent.activeGroups, usage, agent.list, agent.linuxTasks.all, agent.calls.allCalls) { _, _, _, _, _ -> Unit }
                    combine(agent.runs, jobs.foreground, resuming, agent.watches.foreground, boards) { _, _, _, _, _ ->
                        idle() || shown != text()
                    }.first { it }
                    delay(if (idle()) 400 else 700)
                    if (idle()) break
                }
                costs.cancel()
                running = false
                following = false
                if (awake.isHeld) awake.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun idle() = agent.calls.allCalls.value.none { it.ongoing } &&
        agent.linuxTasks.all.value.none { it.active } && !resuming.value && jobs.foreground.value.isEmpty() && agent.runs.value.isEmpty() && (agent.watches.foreground.value == null)

    override fun onDestroy() {
        if (running) agent.watches.serviceEnded()
        running = false
        additional.forEach { manager(this).cancel(it, WAITING) }
        scope.cancel()
        if (awake.isHeld) awake.release()
        super.onDestroy()
    }

    private var shown: Pair<Map<String, ScreenOwnership.Transfer?>, String>? = null

    private val usage = MutableStateFlow<Map<String, BoardUsage>>(emptyMap())

    private fun groupTitle(root: String) = agent.list.value?.find { it.id == root }?.title
        ?: agent.open.value[root]?.title ?: "Helm"

    private fun groupStatus(root: String, group: GroupSummary) =
        group.counts(activeOnly = true) + (usage.value[root]?.let { " · ${it.cost}" } ?: "")

    private fun text() = agent.runs.value.mapValues { it.value.transfer } to buildString {
        append(summary(ordinaryRuns()))
        for ((root, group) in agent.activeGroups.value) {
            append(root).append(groupTitle(root)).append(groupStatus(root, group))
        }
        for (call in agent.calls.allCalls.value) if (call.ongoing) append(call.id).append(call.state).append(call.control)
        for (task in agent.linuxTasks.all.value) if (task.active) append(task.id).append(task.title)
        append(agent.watches.foreground.value?.id)
    }

    private fun ordinaryRuns() = agent.runs.value.values.filter {
        it.chatId !in agent.activeGroups.value && agent.open.value[it.chatId]?.agent == null
    }.sortedBy { it.startedAt }

    private fun summary(runs: List<Run>): String =
        jobs.foreground.value.values.joinToString("") { it.plan.spec.name + "\n" } +
            runs.joinToString("\n") { "${title(it)}: ${statusOf(it)}" }

    private fun board(root: String, group: GroupSummary): Notification {
        val open = PendingIntent.getActivity(this, 0, MainActivity.intent(this, root)
            .setIdentifier("board/$root").putExtra(MainActivity.OPEN_BOARD, true), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, RunService::class.java)
            .setAction(STOP_ALL).setIdentifier(root).putExtra(CHAT, root), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, WORKING)
            .setSmallIcon(R.drawable.ic_helm_status).setOnlyAlertOnce(true).setOngoing(true)
            .setContentTitle(groupTitle(root)).setContentText(groupStatus(root, group))
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Open board", open).build())
            .addAction(Notification.Action.Builder(null, "Stop all", stop).build())
            .build()
    }

    private fun statusOf(r: Run) = r.ownerStatus

    private var additional = emptySet<String>()

    private fun waiting(run: Run): Notification {
        val b = Notification.Builder(this, WORKING)
            .setSmallIcon(R.drawable.ic_helm_status).setContentTitle(title(run))
            .setContentText(run.ownerStatus).setOnlyAlertOnce(true).setOngoing(true)
            .setContentIntent(open(this, run.chatId))
        val held = run.ownership as? ScreenOwnership.OnPhone
        if (held != null) {
            val intent = MainActivity.intent(this, null).setIdentifier(held.token)
                .putExtra("chatId", run.chatId).putExtra("handoffToken", held.token).putExtra("reclaim", true)
            val back = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, "Return to Helm", back).build())
        }
        val stop = PendingIntent.getService(this, 0,
            Intent(this, RunService::class.java).setAction(STOP).setIdentifier(run.chatId).putExtra(CHAT, run.chatId),
            PendingIntent.FLAG_IMMUTABLE)
        return b.addAction(Notification.Action.Builder(null, "Stop", stop).build()).build()
    }

    private fun title(r: Run) = agent.list.value?.firstOrNull { it.id == r.chatId }?.title ?: "Helm"

    private fun taskNotification(task: LinuxTask): Notification {
        val stop = PendingIntent.getService(this, 0, Intent(this, RunService::class.java)
            .setAction(STOP_TASK).setIdentifier(task.id).putExtra(CHAT, task.chatId), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, WORKING)
            .setSmallIcon(R.drawable.ic_helm_status).setOnlyAlertOnce(true).setOngoing(true)
            .setContentTitle(task.title).setContentText("Linux task · ${groupTitle(task.chatId)}")
            .setUsesChronometer(true).setWhen(task.started).setContentIntent(open(this, task.chatId))
            .addAction(Notification.Action.Builder(null, "Stop", stop).build()).build()
    }

    private fun working(): Notification {
        shown = text()
        val groups = agent.activeGroups.value
        val runs = ordinaryRuns()
        val primaryBoard = if (runs.isEmpty() && jobs.foreground.value.isEmpty() && (agent.watches.foreground.value == null))
            groups.keys.firstOrNull() else null
        val transfers = agent.runs.value.values.filter { it.transfer != null && agent.open.value[it.chatId]?.agent == null }
        val primary = runs.singleOrNull()?.takeIf { (agent.watches.foreground.value == null) && jobs.foreground.value.isEmpty() && it.transfer != null }
        val extra = transfers.filter { it != primary }.associateBy { it.chatId }
        val boards = groups.filterKeys { it != primaryBoard }.mapKeys { "board/${it.key}" }
        val scripts = agent.linuxTasks.all.value.filter { it.active }
        val primaryTask = scripts.firstOrNull()?.takeIf { runs.isEmpty() && groups.isEmpty() &&
            jobs.foreground.value.isEmpty() && agent.watches.foreground.value == null }
        val otherTasks = scripts.filter { it != primaryTask }.associateBy { "task/${it.id}" }
        val calls = agent.calls.allCalls.value.filter { it.ongoing }
        val primaryCall = calls.firstOrNull()?.takeIf { runs.isEmpty() && groups.isEmpty() && scripts.isEmpty() &&
            jobs.foreground.value.isEmpty() && agent.watches.foreground.value == null }
        val otherCalls = calls.filter { it != primaryCall }.associateBy { "call/${it.id}" }
        val tags = extra.keys + boards.keys + otherTasks.keys + otherCalls.keys
        (additional - tags).forEach { manager(this).cancel(it, WAITING) }
        extra.forEach { (id, run) -> manager(this).notify(id, WAITING, waiting(run)) }
        boards.forEach { (tag, group) -> manager(this).notify(tag, WAITING, board(tag.removePrefix("board/"), group)) }
        otherTasks.forEach { (tag, task) -> manager(this).notify(tag, WAITING, taskNotification(task)) }
        otherCalls.forEach { (tag, call) -> manager(this).notify(tag, WAITING, callNotification(this, call, agent.rootFor(call.chatId))) }
        additional = tags
        if (primaryCall != null) return callNotification(this, primaryCall, agent.rootFor(primaryCall.chatId))
        if (primaryTask != null) return taskNotification(primaryTask)
        if (primaryBoard != null) return board(primaryBoard, groups.getValue(primaryBoard))
        if (primary != null) return waiting(primary)
        val one = runs.singleOrNull()
        val b = Notification.Builder(this, WORKING)
            .setSmallIcon(R.drawable.ic_helm_status)
            .setContentTitle(one?.let(::title) ?: if (runs.isEmpty()) "Helm" else "Working on ${runs.size} things")
            .setContentText(one?.let(::statusOf) ?: summary(runs).lineSequence().firstOrNull())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open(this, one?.chatId))
        val tasks = jobs.foreground.value.values
        if (tasks.isNotEmpty()) {
            val task = tasks.first()
            val p = task.plan
            b.setContentTitle(if (tasks.size == 1) p.spec.name else "Working on ${tasks.size} routines")
                .setContentText(one?.status ?: "Routine running")
                .setContentIntent(openJob(this, p.id, task.lease?.id))
            if (tasks.size == 1) {
                val stop = PendingIntent.getService(this, task.id.hashCode(),
                    Intent(this, RunService::class.java).setAction(STOP).setIdentifier(task.id).putExtra(JOB, p.id),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                b.addAction(Notification.Action.Builder(null, "Stop run", stop).build())
            }
        } else if (one == null) {
            if (runs.isNotEmpty()) b.setStyle(Notification.BigTextStyle().bigText(summary(runs)))
        } else {
            b.setUsesChronometer(true).setWhen(one.startedAt)
            val stop = PendingIntent.getService(
                this, one.chatId.hashCode(), Intent(this, RunService::class.java).setAction(STOP).putExtra(CHAT, one.chatId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            b.addAction(Notification.Action.Builder(null, "Stop answer", stop).build())
        }
        agent.watches.foreground.value?.let { w ->
            val ready = w.pending > 0
            val summary = w.on.everySeconds?.let { "${w.purpose} · every ${it}s" } ?: w.on.tabName ?: w.app
            if (tasks.isEmpty()) {
                b.setContentTitle(when {
                    ready -> "Watch update ready"
                    runs.isEmpty() -> "Watching $summary"
                    else -> "Answering your question"
                }).setContentText(when {
                    ready -> "Will continue after this answer"
                    runs.isEmpty() -> w.purpose
                    else -> "Also watching $summary"
                }).setContentIntent(open(this, w.chatId))
            }
            val stop = PendingIntent.getService(this, 0, Intent(this, RunService::class.java)
                .setAction(STOP_WATCH).setIdentifier(w.id).putExtra(CHAT, w.chatId).putExtra(WATCH_TOKEN, w.id),
                PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, "Stop watching", stop).build())
        }
        return b.build()
    }

    companion object {
        @Volatile internal var running = false
            private set
        private const val HANGUP_CALL = "hangup_call"
        private const val TAKEOVER_CALL = "takeover_call"
        private const val DETACH_CALL = "detach_call"
        private const val STOP_TASK = "stop_task"
        private const val STOP_WATCH = "stop_watch"
        private const val WATCH_TOKEN = "watch_token"
        private const val ID = 1
        private const val WORKING = "working"
        private const val DONE = "done"
        private const val STOP_ALL = "stop_all"
        private const val STOP = "stop"
        private const val WAITING = 4
        private const val RESUME = "resume"
        private const val CHAT = "chat"

        private const val TOKEN = "scheduled"
        private const val HANDOFF = "handoff"
        const val JOB = "job"

        internal fun startResume(ctx: Context, key: String?) {
            checkNotNull(ctx.startForegroundService(Intent(ctx, RunService::class.java)
                .setAction(RESUME).putExtra(HANDOFF, key))) { "Run service unavailable" }
        }

        internal fun startJob(ctx: Context, token: String, key: String?) {
            checkNotNull(ctx.startForegroundService(Intent(ctx, RunService::class.java)
                .putExtra(TOKEN, token).putExtra(HANDOFF, key))) { "Run service unavailable" }
        }

        internal const val TRIGGER = "trigger-id"

        private fun openJob(ctx: Context, id: String, trigger: String? = null) = PendingIntent.getActivity(
            ctx, id.hashCode(), MainActivity.intent(ctx, null).setAction("open-job").setIdentifier("$id/$trigger")
                .putExtra(JOB, id).putExtra(TRIGGER, trigger),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        internal fun scheduled(ctx: Context, p: Plan, action: String) {
            if (ctx !is HelmApp) return
            val is24Hour = android.text.format.DateFormat.is24HourFormat(ctx)
            val cadence = formatCadence(p.spec, is24Hour = is24Hour)
            val title = when (action) {
                "add", "resume" -> "Routine scheduled"
                "pause" -> "Routine paused"
                "remove" -> "Routine deleted"
                "runNow" -> "Routine running"
                else -> return
            }
            val nextPart = if (p.active && p.next > 0 && action in setOf("add", "resume")) {
                val prefix = if (p.spec.time is Schedule.Interval) "Next ~" else "Next "
                " · $prefix${formatHumanTime(p.next, is24Hour = is24Hour)}"
            } else ""
            val text = "${p.spec.name} · $cadence$nextPart"
            runCatching {
                manager(ctx).notify(
                    p.id, 5,
                    Notification.Builder(ctx, DONE)
                        .setSmallIcon(R.drawable.ic_helm_status).setContentTitle(title).setContentText(text)
                        .setStyle(Notification.BigTextStyle().bigText(text)).setVisibility(Notification.VISIBILITY_PRIVATE)
                        .setAutoCancel(true).setContentIntent(if (action == "remove") open(ctx, p.source) else openJob(ctx, p.id)).build(),
                )
            }.onFailure(ctx.jobs::failed)
        }

        internal fun report(ctx: Context, p: Plan, outcome: Outcome, trigger: String? = null) {
            if (outcome.quiet || outcome.kind == ResultKind.Stopped) return
            if (outcome.kind == ResultKind.Success && outcome.notice == null && outcome.chat == null) return
            val paused = p.failures >= 3 && p.state == JobState.Paused
            val notice = if (p.notification != null) null else outcome.notice.takeIf { outcome.kind == ResultKind.Success }
            val title = when {
                outcome.kind == ResultKind.Failed || p.state == JobState.Failed -> "Failed · ${p.spec.name}"
                paused -> "Paused · ${p.spec.name}"
                else -> notice?.substringBefore('\n') ?: p.spec.name
            }
            val text = if (p.notification != null) outcome.kind.name else notice?.substringAfter('\n') ?: outcome.text.ifBlank { outcome.kind.name }
            runCatching {
                manager(ctx).notify(p.id, 3, Notification.Builder(ctx, DONE)
                    .setSmallIcon(R.drawable.ic_helm_status).setContentTitle(title).setContentText(text)
                    .setStyle(Notification.BigTextStyle().bigText(text)).setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setAutoCancel(true).setContentIntent(when {
                        trigger != null -> openJob(ctx, p.id, trigger)
                        outcome.chat != null -> open(ctx, outcome.chat)
                        else -> openJob(ctx, p.id)
                    }).build())
            }.onFailure(ctx.jobs::failed)
        }

        fun start(ctx: Context) {
            runCatching { ctx.startForegroundService(Intent(ctx, RunService::class.java)) }.onFailure(ctx.jobs::failed)
        }

        private fun manager(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).also {
            it.createNotificationChannel(NotificationChannel(WORKING, "Working", NotificationManager.IMPORTANCE_LOW))
            it.createNotificationChannel(NotificationChannel(DONE, "Finished", NotificationManager.IMPORTANCE_DEFAULT))
        }

        private fun open(ctx: Context, chat: String?) = PendingIntent.getActivity(
            ctx, chat.hashCode(), MainActivity.intent(ctx, chat)
                .putExtra(MainActivity.ROOT, chat?.let { (ctx.applicationContext as? HelmApp)?.agent?.rootFor(it) }), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        internal fun callNotification(ctx: Context, call: CallSummary, root: String): Notification {
            fun action(name: String, label: String): Notification.Action {
                val intent = Intent(ctx, RunService::class.java).setAction(name).setIdentifier(call.id)
                val pending = PendingIntent.getService(ctx, 0, intent, PendingIntent.FLAG_IMMUTABLE)
                return Notification.Action.Builder(null, label, pending).build()
            }
            // The identifier keeps this apart from the chat's own intent, since extras don't count.
            val live = PendingIntent.getActivity(ctx, 0, MainActivity.intent(ctx, call.chatId)
                .setIdentifier("call/${call.id}").putExtra(MainActivity.ROOT, root)
                .putExtra(MainActivity.EXTRA_CALL_ID, call.id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            return Notification.Builder(ctx, WORKING)
                .setSmallIcon(R.drawable.ic_helm_status).setOnlyAlertOnce(true).setOngoing(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setCategory(Notification.CATEGORY_CALL)
                .setContentTitle(call.displayLabel)
                .setContentText((if (call.listenOnly) "Listening on call · " else "Voice call · ") + call.state.name.lowercase())
                .setUsesChronometer(call.connectedAt != null).setShowWhen(call.connectedAt != null)
                .setWhen(call.connectedAt ?: 0).setContentIntent(live)
                .addAction(Notification.Action.Builder(null, "Live transcript", live).build())
                .addAction(action(HANGUP_CALL, "Hang up"))
                .addAction(if (call.listenOnly) action(DETACH_CALL, "Detach") else action(TAKEOVER_CALL, "Take over")).build()
        }

        private fun NotificationManager.acceptsNotices() = areNotificationsEnabled() &&
            getNotificationChannel(DONE)?.importance != NotificationManager.IMPORTANCE_NONE

        internal fun noticesEnabled(ctx: Context) = manager(ctx).acceptsNotices()

        internal fun notice(ctx: Context, chatId: String, title: String, body: String): Boolean = runCatching {
            val nm = manager(ctx)
            if (!nm.acceptsNotices()) return@runCatching false
            nm.postChat(ctx, chatId, title, body)
            true
        }.getOrDefault(false)

        /** Tells the owner how a run ended, unless they're looking at it. */
        fun finished(ctx: Context, chat: Chat?) {
            if (chat?.agent != null) return
            val last = chat?.path?.lastOrNull() ?: return
            if (MainActivity.showing == chat.id || last.text == Agent.STOPPED) return
            val text = chat.pendingQuestions()?.tool?.questions?.title ?: plain(last.text)
            manager(ctx).postChat(ctx, chat.id, chat.title, text)
        }

        private fun NotificationManager.postChat(ctx: Context, chatId: String, title: String, text: String) {
            notify(
                chatId, 2,
                Notification.Builder(ctx, DONE).setSmallIcon(R.drawable.ic_helm_status).setContentTitle(title)
                    .setVisibility(Notification.VISIBILITY_PRIVATE).setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
                    .setAutoCancel(true).setContentIntent(open(ctx, chatId)).build(),
            )
        }

        fun clear(ctx: Context, chat: String) = manager(ctx).cancel(chat, 2)

        fun clearJob(ctx: Context, job: String) {
            val nm = manager(ctx)
            nm.cancel(job, 3)
            nm.cancel(job, 5)
        }
    }
}
