package com.dingdong.data

import android.app.NotificationManager
import android.content.Context

/**
 * Whether the phone is in Do Not Disturb, and whether a matched rule may
 * still alert. Pixel Bedtime mode, Flip to Shhh and scheduled modes all work
 * by turning Do Not Disturb on, so one check covers them; Android doesn't
 * tell other apps which mode did it.
 */
object Quiet {
  /** Why the phone is quiet, from the interruption filter; null when anything may sound. */
  fun reasonFor(interruptionFilter: Int): String? = when (interruptionFilter) {
    NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "Do Not Disturb on (priority only)"
    NotificationManager.INTERRUPTION_FILTER_ALARMS -> "Do Not Disturb on (alarms only)"
    NotificationManager.INTERRUPTION_FILTER_NONE -> "Do Not Disturb on (total silence)"
    else -> null
  }

  /** Reads the current state; needs no permission. */
  fun current(context: Context): String? =
    reasonFor(context.getSystemService(NotificationManager::class.java)?.currentInterruptionFilter
      ?: NotificationManager.INTERRUPTION_FILTER_UNKNOWN)

  data class Decision(val alert: Boolean, val details: String)

  /** Whether [rule] (null: nothing matched) alerts now, given the phone's [quiet] reason. */
  fun decide(policy: Policy, rule: Policy.Rule?, quiet: String?): Decision = when {
    rule == null -> Decision(false, "No match")
    quiet == null || !policy.quietDuringDnd -> Decision(true, "Rule: ${rule.name}")
    rule.evenDuringDnd -> Decision(true, "Rule: ${rule.name} · alerted despite quiet: $quiet")
    else -> Decision(false, "Rule: ${rule.name} · quiet: $quiet, alert held")
  }
}
