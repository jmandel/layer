package dev.mandel.layer.helm

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class HomeBucketTest {
    private val zone = ZoneId.of("America/Chicago")
    private val today = LocalDate.of(2026, 12, 25)

    private fun ms(date: LocalDate, hour: Int = 12): Long =
        date.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun bucketsDatesRelativeToLocalToday() {
        assertEquals("Today", chatBucket(ms(today, 0), today, zone))
        assertEquals("Today", chatBucket(ms(today, 23), today, zone))
        assertEquals("Today", chatBucket(ms(today.plusDays(1), 1), today, zone))
        assertEquals("Yesterday", chatBucket(ms(today.minusDays(1), 23), today, zone))
        assertEquals("Yesterday", chatBucket(ms(today.minusDays(1), 0), today, zone))
        assertEquals("This week", chatBucket(ms(today.minusDays(2)), today, zone))
        assertEquals("This week", chatBucket(ms(today.minusDays(6)), today, zone))
        assertEquals("Earlier", chatBucket(ms(today.minusDays(7)), today, zone))
        assertEquals("Earlier", chatBucket(ms(today.minusDays(30)), today, zone))
    }

    private fun groups(heads: List<Head>, presence: Map<String, Presence> = emptyMap(), held: String? = null) =
        chatGroups(heads, { presence[it.id] ?: Presence.Idle }, held, today, zone).map { group -> group.title to group.chats.map { it.id } }

    @Test
    fun eachChatIsOnceInItsHighestGroup() {
        val now = ms(today)
        val heads = listOf("needs", "failed", "runs", "unread", "armed", "idle").map { Head(it, it, "", now) } + listOf(
            Head("needs-later", "", "", now + 1),
            Head("pin-runs", "", "", now + 1, pinnedAt = 1), Head("pin-new", "", "", now + 1, pinnedAt = 1),
            Head("pin-a", "", "", now, pinnedAt = 1), Head("pin-b", "", "", ms(today.minusDays(9)), pinnedAt = 2),
            Head("day", "", "", ms(today.minusDays(1))), Head("week", "", "", ms(today.minusDays(3))),
            Head("old", "", "", ms(today.minusDays(30))),
            Head("arch", "", "", now, archivedAt = 1), Head("arch-new", "", "", now, archivedAt = 2),
            Head("arch-call", "", "", now - 1, archivedAt = 3),
        )
        val presence = mapOf("needs" to Presence.NeedsYou, "needs-later" to Presence.NeedsYou, "failed" to Presence.Failed,
            "runs" to Presence.Running, "pin-runs" to Presence.Running, "unread" to Presence.Unread, "pin-new" to Presence.Unread,
            "armed" to Presence.Armed, "arch-new" to Presence.Unread, "arch-call" to Presence.NeedsYou)
        val result = groups(heads.shuffled(kotlin.random.Random(1)).sortedByDescending { it.updatedAt }, presence)
        assertEquals(listOf("Needs you", "Running", "Unread", "Pinned", "Today", "Yesterday", "This week", "Earlier", "Archived"),
            result.map { it.first })
        val by = result.toMap()
        assertEquals(listOf("needs-later", "needs", "arch-call", "failed"), by["Needs you"])
        assertEquals(listOf("pin-runs", "runs"), by["Running"])
        assertEquals(listOf("pin-new", "unread"), by["Unread"])
        assertEquals(listOf("pin-b", "pin-a"), by["Pinned"])
        assertEquals(setOf("armed", "idle"), by["Today"]!!.toSet())
        assertEquals(listOf("arch-new", "arch"), by["Archived"])
        assertEquals(heads.map { it.id }.toSet(), result.flatMap { it.second }.toSet())
        assertEquals(heads.size, result.sumOf { it.second.size })
    }

    @Test
    fun anUnreadChatStaysWhereItWasOpenedUntilTheOwnerGoesElsewhere() {
        val heads = listOf(Head("new", "", "", ms(today, 14)), Head("mine", "", "", ms(today, 12)), Head("other", "", "", ms(today, 10)))
        val before = groups(heads, mapOf("new" to Presence.Unread, "mine" to Presence.Unread))
        assertEquals(before, groups(heads, mapOf("new" to Presence.Unread), held = "mine"))
        assertEquals(listOf("Unread" to listOf("new"), "Today" to listOf("mine", "other")), groups(heads, mapOf("new" to Presence.Unread)))
        // What it's doing still counts for more.
        assertEquals("Running", groups(heads, mapOf("mine" to Presence.Running), held = "mine").first().first)
    }

    @Test
    fun tabsGoRoundTheCameraAndCollapseInANarrowRail() {
        val widths = listOf(62f, 98f, 60f)
        assertEquals(HeaderTabs.Row, headerTabs(336f, widths, 280f, null))
        assertEquals(HeaderTabs.Menu, headerTabs(299f, widths, 280f, null))
        assertEquals(HeaderTabs.Menu, headerTabs(336f, widths, 219f, null))
        assertEquals(HeaderTabs.AroundCamera, headerTabs(411f, widths, 176f, 120f))
        assertEquals(HeaderTabs.Menu, headerTabs(411f, widths, 150f, 120f))
        assertEquals(HeaderTabs.Menu, headerTabs(411f, widths, 176f, 40f))
    }
}
