package com.dingdong.data

import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class QuietTest {
  private val base = """
    {"version": 1,
     "rules": [{"name": "Carrie", "app": "signal", "from": ["carrie"]},
               {"name": "School", "call": "6085551234", "evenDuringDnd": true}],
     "sound": "koto", "repeat": 1, "alertVolumePercent": 24,
     "restoreVolume": true, "restoreDelay": 5, "wakeDuration": 10,
     "vibrate": false, "logging": true, "logRetentionHours": 12%s}
  """.trimIndent()

  private fun policy(extra: String = "") = Policy.parse(base.format(extra))

  @Test fun oldPolicyWithoutQuietFieldsGetsDefaults() {
    val p = Policy.parse(base.format("").replace(", \"evenDuringDnd\": true", ""))
    assertTrue(p.quietDuringDnd)
    assertFalse(p.rules.any { it.evenDuringDnd })
  }

  @Test fun parsesQuietFields() {
    val p = policy(", \"quietDuringDnd\": false")
    assertFalse(p.quietDuringDnd)
    assertFalse(p.rules[0].evenDuringDnd)
    assertTrue(p.rules[1].evenDuringDnd)
  }

  @Test fun roundTrips() {
    val p = policy(", \"quietDuringDnd\": false")
    assertEquals(p, Policy.parse(p.toJsonString()))
    val json = p.toJson()
    assertEquals(false, json.get("quietDuringDnd"))
    // The per-rule exception is written only when set.
    assertFalse(json.getJSONArray("rules").getJSONObject(0).has("evenDuringDnd"))
    assertTrue(json.getJSONArray("rules").getJSONObject(1).getBoolean("evenDuringDnd"))
  }

  @Test fun rejectsNonBooleans() {
    for (bad in listOf(", \"quietDuringDnd\": \"yes\"", ", \"quietDuringDnd\": 1")) {
      try { policy(bad); fail("accepted $bad") } catch (e: IllegalArgumentException) {
        assertEquals("\"quietDuringDnd\" must be true or false", e.message)
      }
    }
    try { Policy.parse(base.format("").replace("\"evenDuringDnd\": true", "\"evenDuringDnd\": \"always\"")); fail() }
    catch (e: IllegalArgumentException) { assertEquals("\"evenDuringDnd\" must be true or false", e.message) }
  }

  @Test fun describesAndListsChanges() {
    val p = policy()
    assertEquals("calls from numbers containing 6085551234, even during Do Not Disturb", p.rules[1].describe())
    val next = p.copy(quietDuringDnd = false, rules = p.rules.map { it.copy(evenDuringDnd = !it.evenDuringDnd) })
    val changes = p.changesTo(next)
    assertTrue(changes.toString(), "Stay quiet during Do Not Disturb: on → off" in changes)
    assertTrue(changes.toString(), changes.any { it.startsWith("Changes “Carrie”") && it.endsWith("even during Do Not Disturb") })
  }

  @Test fun quietReasonFromInterruptionFilter() {
    assertNull(Quiet.reasonFor(NotificationManager.INTERRUPTION_FILTER_ALL))
    assertNull(Quiet.reasonFor(NotificationManager.INTERRUPTION_FILTER_UNKNOWN))
    assertEquals("Do Not Disturb on (priority only)", Quiet.reasonFor(NotificationManager.INTERRUPTION_FILTER_PRIORITY))
    assertEquals("Do Not Disturb on (alarms only)", Quiet.reasonFor(NotificationManager.INTERRUPTION_FILTER_ALARMS))
    assertEquals("Do Not Disturb on (total silence)", Quiet.reasonFor(NotificationManager.INTERRUPTION_FILTER_NONE))
  }

  @Test fun decide() {
    val p = policy()
    val carrie = p.rules[0]
    val school = p.rules[1]
    val dnd = "Do Not Disturb on (priority only)"

    assertEquals(Quiet.Decision(false, "No match"), Quiet.decide(p, null, null))
    assertEquals(Quiet.Decision(false, "No match"), Quiet.decide(p, null, dnd))
    assertEquals(Quiet.Decision(true, "Rule: Carrie"), Quiet.decide(p, carrie, null))
    assertEquals(Quiet.Decision(false, "Rule: Carrie · quiet: $dnd, alert held"), Quiet.decide(p, carrie, dnd))
    assertEquals(Quiet.Decision(true, "Rule: School · alerted despite quiet: $dnd"), Quiet.decide(p, school, dnd))
    // Turned off, Do Not Disturb doesn't hold anything back.
    val off = p.copy(quietDuringDnd = false)
    assertEquals(Quiet.Decision(true, "Rule: Carrie"), Quiet.decide(off, carrie, dnd))
  }
}
