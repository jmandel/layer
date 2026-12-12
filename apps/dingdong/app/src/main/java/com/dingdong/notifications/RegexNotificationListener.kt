package com.dingdong.notifications

import android.app.Notification
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.dingdong.data.PolicyStore
import com.dingdong.data.Quiet
import com.dingdong.media.AlertOrchestrator
import com.dingdong.data.EventLogger

class RegexNotificationListener : NotificationListenerService() {

  override fun onCreate() {
    super.onCreate()
    PolicyStore.init(applicationContext)
  }

  override fun onNotificationPosted(sbn: StatusBarNotification) {
    val n: Notification = sbn.notification ?: return
    // Ongoing notifications (media playback, downloads) update constantly and
    // were flooding the event log; they're never alerts anyway.
    if (sbn.isOngoing) return
    val extras = n.extras
    // Paused media players aren't ongoing but still repost on every change.
    if (extras?.containsKey(Notification.EXTRA_MEDIA_SESSION) == true) return
    // Group summaries ("Most recent from: Carrie") repeat the message they
    // summarize; matching them too would sound a second alert.
    if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
    val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
    val text  = extras?.getCharSequence(Notification.EXTRA_TEXT )?.toString().orEmpty()
    val big   = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
    val content = sequenceOf(title, text, big).filter { it.isNotBlank() }.joinToString(" • ")

    val appDisplayName = getAppDisplayName(sbn.packageName)

    val rule = if (content.isBlank()) null
      else PolicyStore.matchingRule(sbn.packageName, appDisplayName, title, content)
    // Held back in Do Not Disturb, the notification is left to the system as usual.
    val decision = Quiet.decide(PolicyStore.policy, rule, if (rule != null) Quiet.current(this) else null)

    if (content.isNotBlank()) {
      EventLogger.logEvent(
        context = this,
        type = "notification",
        source = appDisplayName ?: sbn.packageName,
        content = content,
        matched = rule != null,
        triggered = decision.alert,
        matchDetails = decision.details
      )
    }

    if (decision.alert) {
      AlertOrchestrator.trigger(applicationContext, reason = "NOTIFICATION",
        label = "${appDisplayName ?: sbn.packageName}: $title")
    }
  }

  private fun getAppDisplayName(packageName: String): String? {
    return try {
      val pm = packageManager
      val appInfo = pm.getApplicationInfo(packageName, 0)
      pm.getApplicationLabel(appInfo).toString()
    } catch (e: PackageManager.NameNotFoundException) {
      null
    }
  }
}