package dev.mandel.layer.helm

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ChatListMetaTest {
    private val zone = ZoneId.of("UTC")
    private val now = Instant.parse("2026-12-26T22:00:00Z").toEpochMilli()

    @Test
    fun elapsedStartsAtAMinute() {
        assertNull(compactElapsed(now - 59_999, now))
        assertEquals("2m", compactElapsed(now - 2 * 60_000, now))
        assertEquals("1h 5m", compactElapsed(now - 65 * 60_000, now))
    }

    @Test
    fun timestampsSayNoMoreThanTheirGroupLeavesOpen() {
        fun at(ago: Long, group: String?) = compactTimestamp(now - ago, group, now, zone, is24Hour = true)
        assertEquals("21:00", at(HOUR, "Today"))
        assertEquals("22:00", at(24 * HOUR, "Yesterday"))
        assertEquals("Wed", at(3 * 24 * HOUR, "This week"))
        // A group that isn't a day, like Pinned, needs the date itself.
        assertEquals("21:00", at(HOUR, "Pinned"))
        assertEquals("Dec 23", at(3 * 24 * HOUR, "Pinned"))
        assertEquals("Dec ’25", at(365 * 24 * HOUR, "Earlier"))
    }

    @Test
    fun cadenceNamesOneRoutineAndCountsMore() {
        val spec = JobSpec.parse(JSONObject("""{"name":"Hourly ride","when":{"everySeconds":3600},"ask":{"prompt":"Check"}}"""), source = "c1")
        val plan = Plan("p1", "c1", spec, 1, JobState.Active, now + HOUR)
        assertEquals("Hourly", shortRoutineCadence(listOf(plan)))
        assertEquals("2 routines", shortRoutineCadence(listOf(plan, plan.copy(id = "p2"))))
    }
}
