package dev.mandel.layer.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.util.Log
import dev.mandel.layer.R

/**
 * Pairing needs the 6-digit code from a Settings dialog that closes if you
 * leave it, so the code is typed into a notification reply: open the dialog,
 * pull down the shade, type the code (optionally followed by space/colon and
 * port). This receives the reply, pairs, and turns the notification into the
 * result — always replacing the notification immediately so Android's inline
 * reply spinner never hangs.
 */
class PairingNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext
        val raw = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_CODE)?.toString().orEmpty()
        val parsed = parseReply(raw)
        if (parsed == null) {
            runCatching {
                showPrompt(app, "Enter the 6-digit code (or \"code port\", e.g. 794712 36949).")
            }
            return
        }
        val (code, portOverride) = parsed
        // Replacing the notification right away ends Android's inline-reply spinner even if anything below fails.
        runCatching {
            show(
                app,
                "Pairing…",
                if (portOverride != null) "Connecting on port $portOverride." else "Talking to Wireless debugging.",
            )
        }
        val pending = goAsync()
        try {
            RemoteDoorController.init(app)
            val pairGen = HelperSupervisor.currentGeneration()
            RemoteDoorController.pairWithCode(app, code, portOverride, autoStartAfterPair = false) { r ->
                try {
                    r.onSuccess {
                        show(app, "Paired", "Starting the local helper automatically…")
                        // Enqueue durable Wi-Fi reconciliation before finishing the broadcast, then attempt immediate silent start.
                        HelperSupervisor.scheduleWifiReconcile(app)
                        HelperSupervisor.requestSilentStart(
                            ctx = app,
                            reason = "post_pair_notif",
                            bypassCooldown = true,
                            expectedGeneration = pairGen,
                        ) { startRes ->
                            if (startRes.isSuccess) {
                                show(app, "Helper ready", "Layer is paired and the local helper is running.")
                            } else if (HelperSupervisor.currentGeneration() == pairGen) {
                                show(app, "Paired", "Leave Wireless debugging on and tap here to start the helper.")
                            }
                        }
                    }.onFailure { e ->
                        showPrompt(
                            app,
                            "${DoorStateMachine.pairingFailureNotice(e.message)} Get a new code and try again.",
                            title = "Pairing failed",
                        )
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed updating pairing result notification", t)
                    runCatching {
                        showPrompt(app, "Pairing failed. Get a new code and try again.", title = "Pairing failed")
                    }
                } finally {
                    pending.finish()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unexpected error starting pairing from notification", t)
            runCatching {
                showPrompt(app, "${DoorStateMachine.pairingFailureNotice(t.message)} Try again.", title = "Pairing failed")
            }
            pending.finish()
        }
    }

    companion object {
        private const val TAG = "LayerPairNotify"
        private const val CHANNEL = "remote_door_pairing"
        private const val KEY_CODE = "code"
        private const val ID = 42
        private val REPLY = Regex("""^\s*(\d{6})(?:[\s:]+(\d{1,5}))?\s*$""")
        private const val HOW =
            "In Wireless debugging, tap Pair device with pairing code. Keep that dialog open, pull down the shade and enter the code here (optional: add port after a space)."

        /** Parses `"794712"`, `"794712 36949"`, or `"794712:36949"`. Null if invalid. */
        fun parseReply(raw: String): Pair<String, Int?>? {
            val m = REPLY.matchEntire(raw) ?: return null
            val code = m.groupValues[1]
            val portStr = m.groupValues[2]
            if (portStr.isEmpty()) return code to null
            val port = portStr.toIntOrNull() ?: return null
            if (port !in 1..65535) return null
            return code to port
        }

        /** Ask for the code. False if notifications are off, so nothing would be seen. */
        fun showPrompt(ctx: Context, text: String = HOW, title: String = "Pair Layer with Wireless debugging"): Boolean {
            val nm = manager(ctx)
            if (!nm.areNotificationsEnabled() ||
                nm.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
            ) return false
            // Mutable because the system writes the typed code into it; the target is explicit.
            val reply = PendingIntent.getBroadcast(
                ctx, 0, Intent(ctx, PairingNotificationReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            val action = Notification.Action.Builder(
                Icon.createWithResource(ctx, R.drawable.pl_door_wireless), "Enter pairing code", reply,
            ).addRemoteInput(RemoteInput.Builder(KEY_CODE).setLabel("6-digit code (or code port)").build()).build()
            nm.notify(ID, builder(ctx, title, text).addAction(action).build())
            return true
        }

        fun cancel(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).cancel(ID)

        private fun show(ctx: Context, title: String, text: String) {
            manager(ctx).notify(ID, builder(ctx, title, text).setAutoCancel(true).build())
        }

        private fun manager(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).also {
            it.createNotificationChannel(
                NotificationChannel(CHANNEL, "Remote access pairing", NotificationManager.IMPORTANCE_HIGH),
            )
        }

        private fun builder(ctx: Context, title: String, text: String) = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_qs_remote_door)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    ctx, 0, RemoteDoorActivity.intent(ctx),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
    }
}
