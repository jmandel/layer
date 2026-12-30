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
    fun tabsStayTogetherOrCollapseInANarrowRail() {
        val widths = listOf(62f, 98f, 60f)
        assertEquals(HeaderTabs.Row, headerTabs(336f, widths, 280f))
        assertEquals(HeaderTabs.Menu, headerTabs(299f, widths, 280f))
        assertEquals(HeaderTabs.Menu, headerTabs(336f, widths, 219f))
    }

    /** A finger gone [degrees] from level, toward the start unless [toEnd]. */
    private fun intent(degrees: Double, distance: Float = 40f, open: Boolean = false, toEnd: Boolean = false): SwipeIntent {
        val angle = Math.toRadians(degrees)
        val across = (distance * Math.cos(angle)).toFloat()
        return classifySwipeIntent(if (toEnd) across else -across, (distance * Math.sin(angle)).toFloat(), touchSlop = 18f, open = open)
    }

    @Test
    fun onlyAClearlySidewaysDragPeeksAtARow() {
        assertEquals(SwipeIntent.Swipe, intent(0.0))
        assertEquals(SwipeIntent.Swipe, intent(15.0))
        for (degrees in listOf(30.0, 45.0, 60.0, 90.0)) for (open in listOf(false, true)) for (way in listOf(1, -1)) {
            assertEquals("$degrees", SwipeIntent.Yield, intent(degrees * way, open = open))
            assertEquals("$degrees", SwipeIntent.Yield, intent(degrees * way, open = open, toEnd = true))
        }
        assertEquals("Not yet past the slop", SwipeIntent.Undecided, intent(0.0, distance = 17f))
        assertEquals(SwipeIntent.Undecided, intent(90.0, distance = 17f))
    }

    @Test
    fun aClosedRowLeavesDragsTowardTheEndToTheList() {
        assertEquals(SwipeIntent.Yield, intent(0.0, toEnd = true))
        assertEquals(SwipeIntent.Swipe, intent(0.0, toEnd = true, open = true))
        assertEquals(SwipeIntent.Swipe, intent(0.0, open = true))
    }

    @Test
    fun chatSwipeRevealsTwoActionsOrArmsFullArchive() {
        val reveal = 116f
        val full = fullSwipeThresholdPx(rowWidthPx = 412f, revealPx = reveal)
        val fling = 800f
        // Threshold stays clearly past the two-button reveal width on both cover screens and split rails.
        assertEquals(185.4f, full, 0.1f)
        assertEquals(183f, fullSwipeThresholdPx(rowWidthPx = 300f, revealPx = reveal), 4f)

        // Small drag snaps back closed; partial drag reveals both Edit and Archive.
        assertEquals(SwipeOutcome.Closed, settleChatSwipe(30f, 0f, reveal, full, fling, wasRevealed = false, armed = false))
        assertEquals(SwipeOutcome.Revealed, settleChatSwipe(72f, 0f, reveal, full, fling, wasRevealed = false, armed = false))
        assertEquals(SwipeOutcome.Revealed, settleChatSwipe(130f, 0f, reveal, full, fling, wasRevealed = false, armed = false))

        // Quick short flick opens the two-button tray instead of jumping straight to full archive.
        assertEquals(SwipeOutcome.Revealed, settleChatSwipe(60f, 1000f, reveal, full, fling, wasRevealed = false, armed = false))

        // Nudging an already-open row back toward the trailing edge closes it.
        assertEquals(SwipeOutcome.Closed, settleChatSwipe(70f, 0f, reveal, full, fling, wasRevealed = true, armed = false))
        assertEquals(SwipeOutcome.Closed, settleChatSwipe(110f, -500f, reveal, full, fling, wasRevealed = true, armed = false))

        // Crossing full threshold arms Archive with hysteresis and settles to FullArchive.
        assertEquals(false, isFullSwipeArmed(full - 1f, armed = false, fullThresholdPx = full))
        assertEquals(true, isFullSwipeArmed(full, armed = false, fullThresholdPx = full))
        assertEquals(true, isFullSwipeArmed(full * 0.94f, armed = true, fullThresholdPx = full))
        assertEquals(false, isFullSwipeArmed(full * 0.90f, armed = true, fullThresholdPx = full))
        assertEquals(SwipeOutcome.FullArchive, settleChatSwipe(full, 0f, reveal, full, fling, wasRevealed = false, armed = true))
        assertEquals(SwipeOutcome.FullArchive, settleChatSwipe(160f, 1100f, reveal, full, fling, wasRevealed = false, armed = false))
    }

    @Test
    fun flickingBackNeverArchives() {
        val reveal = 116f
        val full = fullSwipeThresholdPx(rowWidthPx = 412f, revealPx = reveal)
        val fling = 800f
        fun settle(drag: Float, velocity: Float) =
            settleChatSwipe(drag, velocity, reveal, full, fling, wasRevealed = false, armed = true)
        // Still armed by the hysteresis, and still past the whole threshold.
        for (drag in listOf(full * 0.94f, full, full + 80f)) {
            assertEquals(SwipeOutcome.Closed, settle(drag, -900f))
            assertEquals(SwipeOutcome.Closed, settle(drag, -400f))
            // Too slow to be a flick.
            assertEquals(SwipeOutcome.FullArchive, settle(drag, -399f))
        }
    }

    @Test
    fun aRevealSettlesShortOfArchiveAtEveryWidth() {
        val reveal = 116f
        for (width in listOf(0f, 240f, 300f, 412f, 673f)) {
            val full = fullSwipeThresholdPx(width, reveal)
            val limit = revealLimitPx(60f, reveal, full)
            assertEquals(true, limit > reveal && limit < full * 0.92f)
        }
    }
}
