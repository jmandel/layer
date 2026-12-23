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
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Keeps Helm alive while it works, and shows what it's doing. */
class RunService : Service() {
    private val scope = MainScope()
    private var following = false
    private val awake by lazy { getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "helm:run") }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) intent.getStringExtra(CHAT)?.let(agent::stop)
        manager(this) // makes the channels, which a new install hasn't got
        startForeground(ID, working(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (!following) {
            following = true
            awake.acquire(6 * 60 * 60_000L)
            scope.launch {
                // A run may start just as the last one ends; give it a moment.
                while (true) {
                    agent.runs.first { it.isEmpty() || shown != text() }
                    if (agent.runs.value.isEmpty()) {
                        delay(400)
                        if (agent.runs.value.isEmpty()) break
                    }
                    manager(this@RunService).notify(ID, working())
                    delay(700)
                }
                following = false
                if (awake.isHeld) awake.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        if (awake.isHeld) awake.release()
        super.onDestroy()
    }

    private var shown = ""

    private fun text(): String = agent.runs.value.values.sortedBy { it.startedAt }.joinToString("\n") { r ->
        "${title(r)}: ${r.status}"
    }

    private fun title(r: Run) = agent.list.value?.firstOrNull { it.id == r.chatId }?.title ?: "Helm"

    private fun working(): Notification {
        shown = text()
        val runs = agent.runs.value.values.sortedBy { it.startedAt }
        val one = runs.singleOrNull()
        val b = Notification.Builder(this, WORKING)
            .setSmallIcon(R.drawable.ic_helm_status)
            .setContentTitle(one?.let(::title) ?: if (runs.isEmpty()) "Helm" else "Working on ${runs.size} things")
            .setContentText(one?.status ?: shown.lineSequence().firstOrNull())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open(this, one?.chatId))
        if (one == null) b.setStyle(Notification.BigTextStyle().bigText(shown))
        else {
            b.setUsesChronometer(true).setWhen(one.startedAt)
            val stop = PendingIntent.getService(
                this, one.chatId.hashCode(), Intent(this, RunService::class.java).setAction(STOP).putExtra(CHAT, one.chatId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            b.addAction(Notification.Action.Builder(null, "Stop", stop).build())
        }
        return b.build()
    }

    companion object {
        private const val ID = 1
        private const val WORKING = "working"
        private const val DONE = "done"
        private const val STOP = "stop"
        private const val CHAT = "chat"

        fun start(ctx: Context) {
            runCatching { ctx.startForegroundService(Intent(ctx, RunService::class.java)) }
        }

        private fun manager(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).also {
            it.createNotificationChannel(NotificationChannel(WORKING, "Working", NotificationManager.IMPORTANCE_LOW))
            it.createNotificationChannel(NotificationChannel(DONE, "Finished", NotificationManager.IMPORTANCE_DEFAULT))
        }

        private fun open(ctx: Context, chat: String?) = PendingIntent.getActivity(
            ctx, chat.hashCode(), MainActivity.intent(ctx, chat), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /** Tells the owner how a run ended, unless they're looking at it. */
        fun finished(ctx: Context, chat: Chat?) {
            val last = chat?.path?.lastOrNull() ?: return
            if (MainActivity.showing == chat.id || last.text == Agent.STOPPED) return
            val text = plain(last.text)
            manager(ctx).notify(
                chat.id, 2,
                Notification.Builder(ctx, DONE).setSmallIcon(R.drawable.ic_helm_status).setContentTitle(chat.title)
                    .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
                    .setAutoCancel(true).setContentIntent(open(ctx, chat.id)).build(),
            )
        }

        fun clear(ctx: Context, chat: String) = manager(ctx).cancel(chat, 2)
    }
}
