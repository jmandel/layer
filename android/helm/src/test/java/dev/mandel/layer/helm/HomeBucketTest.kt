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
}
