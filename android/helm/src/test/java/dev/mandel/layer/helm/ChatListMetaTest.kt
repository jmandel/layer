package dev.mandel.layer.helm

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ChatListMetaTest {
    @Test
    fun compactTokensScalesCleanlyAndStripsTrailingZeros() {
        assertEquals("", compactTokens(0))
        assertEquals("842 tok", compactTokens(842))
        assertEquals("1k tok", compactTokens(1_000))
        assertEquals("3.2k tok", compactTokens(3_240))
        assertEquals("18k tok", compactTokens(18_400))
        assertEquals("284k tok", compactTokens(284_100))
        assertEquals("1.4M tok", compactTokens(1_440_000))
        assertEquals("43M tok", compactTokens(43_029_374))
    }

    @Test
    fun compactActivityAndAgeAndModelFormatting() {
        assertEquals("59 tools", compactActivity(turns = 12, tools = 59))
        assertEquals("1 tool", compactActivity(turns = 1, tools = 1))
        assertEquals("1 turn", compactActivity(turns = 1, tools = 0))
        assertEquals("284 turns", compactActivity(turns = 284, tools = 120))
        assertNull(compactActivity(0, 0))

        val now = 1_800_000_000_000L
        assertNull(compactAge(now - 59 * 60_000L, now))
        assertEquals("3h old", compactAge(now - 3 * 3_600_000L, now))
        assertEquals("2d old", compactAge(now - 2 * 86_400_000L, now))
        assertEquals("3w old", compactAge(now - 21 * 86_400_000L, now))
        assertEquals("4mo old", compactAge(now - 120 * 86_400_000L, now))

        assertEquals("Astra", shortModelName("GPT-6.3-Astra · ChatGPT plan", "gpt-6.3-astra", false))
        assertEquals("E4B", shortModelName("Gemma 4 E4B · On this phone", "gemma-4-e4b", true))
        assertEquals("Local", shortModelName("Auto", null, true))
        assertNull(shortModelName("Auto", null, false))
    }

    @Test
    fun statusCuePriorityAndSegmentDropping() {
        val now = Instant.parse("2026-12-26T22:00:00Z").toEpochMilli()
        val zone = ZoneId.of("UTC")
        val chatId = "c1"
        val rideSpec = JobSpec.parse(
            JSONObject("""{"name":"Hourly ride","threadMode":"THIS_CHAT","when":{"everySeconds":3600},"ask":{"prompt":"Check"}}"""),
            source = chatId,
        )
        val ridePlan = Plan("p1", chatId, rideSpec, 1, JobState.Active, now + 3_600_000L)
        val waitPlan = Plan("w1", chatId, waitSpec(chatId).copy(until = now + 7_200_000L), 1, JobState.Active, now + 1_800_000L)
        val head = Head(chatId, "Ride", "Updated.", now, createdAt = now - 3 * 3_600_000L, tokensIn = 280_000, tokensOut = 4_000, modelLabel = "GPT-6.3-Astra", turns = 10, tools = 59)

        // Routine attached
        val routineCue = chatStatusCue(head, JobList(plans = listOf(ridePlan)), now, zone, is24Hour = true)
        assertEquals(ChatStatusCue("Hourly", urgent = false), routineCue)

        // Wait beats routine
        val waitCue = chatStatusCue(head, JobList(plans = listOf(ridePlan, waitPlan)), now, zone, is24Hour = true)
        assertEquals(ChatStatusCue("Waiting · 22:30", urgent = false), waitCue)

        // Pending question beats wait and routine (unless summary already carries "Question · ")
        val qCue = chatStatusCue(head.copy(hasPendingQuestion = true), JobList(plans = listOf(ridePlan, waitPlan)), now, zone, is24Hour = true)
        assertEquals(ChatStatusCue("Needs you", urgent = true), qCue)
        val qSuppressed = chatStatusCue(
            head.copy(summary = "Question · Pick one", hasPendingQuestion = true),
            JobList(plans = listOf(ridePlan, waitPlan)),
            now,
            zone,
            is24Hour = true,
        )
        assertNull(qSuppressed)

        // Segment dropping preserves tokens & cue before activity/age/model
        val segs = chatMetaSegments(head, routineCue, now)
        assertEquals(listOf("284k tok", "59 tools", "3h old", "Hourly"), segs.map { it.text })
        val narrow = fitMetaSegments(segs) { it.joinToString(" · ") { s -> s.text }.length <= 20 }
        assertEquals(listOf("284k tok", "Hourly"), narrow.map { it.text })

        // Section summary
        assertEquals("2 chats · 43M tok", sectionSummary(listOf(head, head.copy(id = "c2", tokensIn = 42_700_000, tokensOut = 0))))
        assertEquals("1 chat · 284k tok", sectionSummary(listOf(head)))
    }
}
