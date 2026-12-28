package dev.mandel.layer.helm

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

internal fun reading(iso: String, zone: String = "America/Chicago") =
    ClockReading(Instant.parse(iso).toEpochMilli(), ZoneId.of(zone), 50_000, 7)

internal fun spec(whenJson: String, body: String = """ "js":{"code":"print(42)"} """, source: String = "origin") =
    JobSpec.parse(JSONObject("""{"name":"Test","when":$whenJson,$body}"""), source = source)

internal fun phasedSpec(source: String = "origin") = JobSpec.parse(JSONObject("""{
    "name":"Track","initialPhase":"waiting",
    "phases":{"waiting":{"notification":{"packageName":"org.example.shop"},"afterSeconds":30},
        "check":{"afterSeconds":120}},
    "ask":{"prompt":"Check status"}
}"""), source = source)

class ScheduleTest {
    @Test fun phasedDefinitionIsStrictAndRoundTrips() {
        val spec = phasedSpec()
        assertEquals(spec, JobSpec.parse(JSONObject(spec.json), source = "origin"))
        assertEquals(listOf("check", "waiting"), spec.phases.keys.toList())
        assertTrue(spec.recurring && spec.requiresExactAlarm)
        assertNull(spec.trigger)
        fun reject(edit: (JSONObject) -> Unit) {
            val raw = JSONObject(spec.json)
            edit(raw)
            assertTrue(raw.toString(), runCatching { JobSpec.parse(raw, source = "origin") }.isFailure)
        }
        reject { it.remove("initialPhase") }
        reject { it.put("initialPhase", "missing") }
        reject { it.put("when", JSONObject().put("inSeconds", 90)) }
        reject { it.getJSONObject("phases").put("constructor", JSONObject().put("afterSeconds", 30)) }
        reject { it.getJSONObject("phases").put("check", JSONObject()) }
        for (v in listOf(29, 2592001, 30.5, "30", JSONObject.NULL))
            reject { it.getJSONObject("phases").getJSONObject("check").put("afterSeconds", v) }
        reject { it.getJSONObject("phases").getJSONObject("check").put("when", 30) }
    }

    private fun next(whenJson: String, now: String) = Instant.ofEpochMilli(spec(whenJson).schedule.next(reading(now))).toString()

    @Test fun springGapSkipsTheDay() {
        assertEquals("2027-03-15T07:49:00Z", next("""{"daily":"02:49"}""", "2027-03-14T06:00:00Z"))
    }

    @Test fun repeatedHourChoosesTheEarlierInstantOnly() {
        val daily = """{"daily":"01:30"}"""
        assertEquals("2027-11-07T06:30:00Z", next(daily, "2027-11-07T05:00:00Z"))
        assertEquals("2027-11-08T07:30:00Z", next(daily, "2027-11-07T06:45:00Z"))
    }

    @Test fun weekdaysAndSelectedDays() {
        val friday = "2027-03-12T20:00:00Z"
        assertEquals("2027-03-15T12:00:00Z", next("""{"weekdays":"07:00"}""", friday))
        assertEquals("2027-03-14T12:00:00Z", next("""{"weekly":{"days":["SU","TU"],"time":"07:00"}}""", friday))
    }

    @Test fun absoluteAndRelative() {
        val start = reading("2027-03-14T06:00:00Z")
        assertEquals(start.now, spec("""{"at":"2027-03-14T00:00:00-06:00"}""").schedule.next(start))
        assertEquals(start.now, spec("""{"at":${start.now}}""").schedule.next(start))
        val p = Plan("a", "b", spec("""{"inSeconds":90}"""), 1, JobState.Active, 0).armed(start)
        val shifted = start.copy(now = start.now - 900_000, elapsed = start.elapsed + 20_000)
        assertEquals(shifted.now + 70_000, p.adjusted(shifted).next)
        assertEquals(start.now + 90_000, p.adjusted(shifted.copy(boot = 8)).next)
    }

    @Test fun travelRecomputesWallTimeWithoutRepeatingConsumedDates() {
        val t = reading("2027-03-14T06:00:00Z")
        val p = Plan("a", "b", spec("""{"daily":"09:00"}"""), 1, JobState.Active, 0).armed(t)
        val west = t.copy(zone = ZoneId.of("America/Los_Angeles"))
        assertEquals("2027-03-14T16:00:00Z", Instant.ofEpochMilli(p.adjusted(west).next).toString())
        val done = p.copy(consumed = t.date(p.next).toEpochDay())
        assertEquals("2027-03-15T16:00:00Z", Instant.ofEpochMilli(done.adjusted(west).next).toString())
    }

    @Test fun invalidTimesAndToolGroupsFailClosed() {
        for (time in listOf("""{"everySeconds":899}""", """{"inSeconds":0}""", """{"daily":"25:30"}""",
            """{"weekly":{"days":[],"time":"06:00"}}""", """{"at":"2027-03-12T20:00:00"}""",
            """{"at":3,"inSeconds":5}""")) assertTrue(time, runCatching { spec(time) }.isFailure)
        assertTrue(runCatching { spec("""{"everySeconds":900}""", """"ask":{"prompt":"a","off":["unknown"]}""") }.isFailure)
    }

    @Test
    fun envelopesAreCanonicalAndAlarmAccessIsExplicit() {
        val raw =
            JSONObject(
                """{"name":"Orders","threadMode":"NEW_CHAT","trigger":{"notification":{"packageName":"com.shop"}},"ask":{"prompt":"go"}}""")
        val routine = JobSpec.parse(raw)
        assertFalse(routine.requiresExactAlarm)
        assertEquals(ConversationMode.NEW_CHAT, routine.threadMode)
        assertEquals(routine, JobSpec.parse(JSONObject(routine.json)))
        assertTrue((routine.trigger as Trigger.Notification).filter.ignoreOngoing)
        for (key in listOf("lateSeconds", "chatId", "revision", "when", "hop", "token")) {
            assertTrue(runCatching { JobSpec.parse(JSONObject(raw.toString()).put(key, 1)) }.isFailure)
        }
        val old = spec("""{"daily":"06:00"}""")
        val json = JSONObject(old.json)
        assertEquals("ROUTINE", json.getString("kind"))
        assertTrue(old.requiresExactAlarm && json.getJSONObject("trigger").has("time"))
        assertFalse(json.has("when"))
        assertEquals(60, json.getInt("lateSeconds"))
    }

    @Test
    fun thisChatDerivesDestinationFromTrustedSourceOnly() {
        val raw = JSONObject("""{"name":"Ride","when":{"everySeconds":3600},"ask":{"prompt":"Check fares"}}""")
        assertTrue(runCatching { JobSpec.parse(raw) }.isFailure)
        assertTrue(runCatching { JobSpec.parse(raw, source = "") }.isFailure)
        val parsed = JobSpec.parse(raw, source = "personal-1")
        assertEquals(ConversationMode.THIS_CHAT, parsed.threadMode)
        assertEquals("personal-1", parsed.chatId)
        val persisted = JSONObject(parsed.json)
        assertEquals("THIS_CHAT", persisted.getString("threadMode"))
        assertFalse(persisted.has("chatId"))
        assertFalse(persisted.getJSONObject("ask").has("chatId"))
        assertEquals(parsed, JobSpec.parse(persisted, source = "personal-1"))
        val pureScript = JSONObject("""{"name":"Script","threadMode":"THIS_CHAT","when":{"everySeconds":3600},"js":{"code":"return Resolved(null)"}}""")
        assertNull(JobSpec.parse(pureScript).threadMode)
        assertTrue(runCatching { JobSpec.parse(raw.put("threadMode", "SHARED"), source = "personal-1") }.isFailure)
        val withExplicitChatId = JSONObject("""{"name":"Ride","when":{"everySeconds":3600},"ask":{"prompt":"Check","chatId":"other"}}""")
        assertTrue(runCatching { JobSpec.parse(withExplicitChatId, source = "personal-1") }.isFailure)
        val triageWithAgent = JSONObject("""{"name":"Ride","when":{"everySeconds":3600},"js":{"code":"return Agent(null)"},"agent":{"prompt":"Check"}}""")
        assertEquals("personal-1", JobSpec.parse(triageWithAgent, source = "personal-1").chatId)
    }

    @Test
    fun agentInstructionsAreSeparateAndRoundTrip() {
        val timing = """{"everySeconds":900}"""
        val body = """"js":{"code":"return Agent(triggerData)"},"agent":{"prompt":"Review","off":["WEB"],"maxSteps":3}"""
        val parsed = spec(timing, body)
        assertTrue(parsed.triage)
        assertEquals("Review", parsed.prompt)
        assertEquals(3, parsed.maxSteps)
        assertTrue(Tools.Group.WEB in parsed.off)
        assertEquals(parsed, JobSpec.parse(JSONObject(parsed.json), source = "origin"))
        assertTrue(runCatching { spec(timing, body.replace("Review", " ")) }.isFailure)
        assertTrue(runCatching { spec(timing, body.replace("code", "prompt")) }.isFailure)
        assertTrue(runCatching { spec(timing, body.replace("js", "ask")) }.isFailure)
    }
}
