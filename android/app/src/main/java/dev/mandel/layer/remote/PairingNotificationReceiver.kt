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
import dev.mandel.layer.R

/**
 * Pairing needs the 6-digit code from a Settings dialog that closes if you
 * leave it, so the code is typed into a notification reply: open the dialog,
 * pull down the shade, type the code. This receives the reply, pairs, and
 * turns the notification into the result.
 */
class PairingNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext
        val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_CODE)?.toString()?.trim().orEmpty()
        if (!CODE.matches(code)) {
            showPrompt(app, "That wasn't a 6-digit code. Type the one shown in the Wireless debugging dialog.")
            return
        }
        RemoteDoorController.init(app)
        // Replacing the notification also ends the reply field's sending spinner.
        show(app, "Pairing…", "Talking to Wireless debugging.")
        val pending = goAsync()
        RemoteDoorController.pairWithCode(app, code) { r ->
            try {
                r.onSuccess {
                    show(app, "Paired", "Leave Wireless debugging on and tap here to start the helper.")
                }.onFailure { e ->
                    showPrompt(app, "${e.message ?: "Pairing failed."} Get a new code and try again.", title = "Pairing failed")
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val CHANNEL = "remote_door_pairing"
        private const val KEY_CODE = "code"
        private const val ID = 42
        private val CODE = Regex("[0-9]{6}")
        private const val HOW =
            "In Wireless debugging, tap Pair device with pairing code. Keep that dialog open, pull down the shade and enter the code here."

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
            ).addRemoteInput(RemoteInput.Builder(KEY_CODE).setLabel("6-digit code").build()).build()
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
