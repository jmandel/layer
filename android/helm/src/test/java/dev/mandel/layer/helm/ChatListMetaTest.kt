package dev.mandel.layer.helm

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class ChatListMetaTest {
    private val now = Instant.parse("2026-12-26T22:00:00Z").toEpochMilli()

    @Test
    fun elapsedStartsAtAMinute() {
        assertNull(compactElapsed(now - 59_999, now))
        assertEquals("2m", compactElapsed(now - 2 * 60_000, now))
        assertEquals("1h 5m", compactElapsed(now - 65 * 60_000, now))
    }

    @Test
    fun timestampsUseBriefRelativeAnnotations() {
        fun at(ago: Long) = compactTimestamp(now - ago, now)
        assertEquals("now", at(30_000L))
        assertEquals("now", at(-10_000L))
        assertEquals("5m", at(5 * 60_000L))
        assertEquals("1h", at(HOUR))
        assertEquals("1d", at(24 * HOUR))
        assertEquals("4d", at(4 * 24 * HOUR))
        assertEquals("2mo", at(65 * 24 * HOUR))
        assertEquals("11mo", at(364 * 24 * HOUR))
        assertEquals("1y", at(365 * 24 * HOUR))
        assertEquals("just now", compactTimestampSpoken(now - 30_000L, now))
        assertEquals("5 minutes ago", compactTimestampSpoken(now - 5 * 60_000L, now))
        assertEquals("4 days ago", compactTimestampSpoken(now - 4 * 24 * HOUR, now))
    }

    @Test
    fun cadenceNamesOneRoutineAndCountsMore() {
        val spec = JobSpec.parse(JSONObject("""{"name":"Hourly ride","when":{"everySeconds":3600},"ask":{"prompt":"Check"}}"""), source = "c1")
        val plan = Plan("p1", "c1", spec, 1, JobState.Active, now + HOUR)
        assertEquals("Hourly", shortRoutineCadence(listOf(plan)))
        assertEquals("2 routines", shortRoutineCadence(listOf(plan, plan.copy(id = "p2"))))
    }
}
