package dev.mandel.layer.helm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale

class HelmFormatTest {
    private val utc = ZoneId.of("UTC")

    @Test
    fun clockTimeHonors12And24HourFormats() {
        val prev = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val onHour = Instant.parse("2026-12-26T19:00:00Z").toEpochMilli()
            val quarter = Instant.parse("2026-12-26T19:15:00Z").toEpochMilli()
            assertEquals("7 PM", formatClockTime(onHour, utc, is24Hour = false))
            assertEquals("7:15 PM", formatClockTime(quarter, utc, is24Hour = false))
            assertEquals("19:00", formatClockTime(onHour, utc, is24Hour = true))
            assertEquals("19:15", formatClockTime(quarter, utc, is24Hour = true))

            assertEquals("8 AM", formatLocalClock(LocalTime.of(8, 0), is24Hour = false))
            assertEquals("8:30 AM", formatLocalClock(LocalTime.of(8, 30), is24Hour = false))
            assertEquals("08:00", formatLocalClock(LocalTime.of(8, 0), is24Hour = true))
        } finally {
            Locale.setDefault(prev)
        }
    }

    @Test
    fun humanTimeUsesRelativeDayBucketsAndOmitsSecondsAndZone() {
        val prev = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val now = Instant.parse("2026-12-26T14:00:00Z").toEpochMilli()
            val today = Instant.parse("2026-12-26T19:15:33Z").toEpochMilli()
            val tomorrow = Instant.parse("2026-12-27T08:00:00Z").toEpochMilli()
            val yesterday = Instant.parse("2026-12-25T18:30:00Z").toEpochMilli()
            val withinWeek = Instant.parse("2026-12-29T09:00:00Z").toEpochMilli()
            val earlierSameYear = Instant.parse("2026-11-03T10:45:00Z").toEpochMilli()
            val nextYear = Instant.parse("2027-01-15T12:00:00Z").toEpochMilli()

            assertEquals("7:15 PM", formatHumanTime(today, now, utc, is24Hour = false))
            assertEquals("19:15", formatHumanTime(today, now, utc, is24Hour = true))
            assertEquals("Tomorrow · 8 AM", formatHumanTime(tomorrow, now, utc, is24Hour = false))
            assertEquals("Yesterday · 6:30 PM", formatHumanTime(yesterday, now, utc, is24Hour = false))
            assertEquals("Tue · 9 AM", formatHumanTime(withinWeek, now, utc, is24Hour = false))
            assertEquals("Nov 3 · 10:45 AM", formatHumanTime(earlierSameYear, now, utc, is24Hour = false))
            assertEquals("Jan 15, 2027 · 12 PM", formatHumanTime(nextYear, now, utc, is24Hour = false))
        } finally {
            Locale.setDefault(prev)
        }
    }

    @Test
    fun diagnosticTimeIncludesSecondsAndZone() {
        val prev = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val ts = Instant.parse("2026-12-26T19:15:03Z").toEpochMilli()
            assertEquals("Dec 26 · 7:15:03 PM UTC", formatDiagnosticTime(ts, utc, is24Hour = false))
            assertEquals("Dec 26 · 19:15:03 UTC", formatDiagnosticTime(ts, utc, is24Hour = true))
        } finally {
            Locale.setDefault(prev)
        }
    }

    @Test
    fun cadenceAndPluralizeFormatConsistently() {
        val prev = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val hourly = JobSpec.parse(JSONObject("""{"name":"Ride","when":{"everySeconds":3600},"ask":{"prompt":"Check"}}"""), source = "chat")
            val every3h = JobSpec.parse(JSONObject("""{"name":"Check","when":{"everySeconds":10800},"ask":{"prompt":"Check"}}"""), source = "chat")
            val daily = JobSpec.parse(JSONObject("""{"name":"Brief","when":{"daily":"08:00"},"ask":{"prompt":"Brief"}}"""), source = "chat")
            val weekdays = JobSpec.parse(JSONObject("""{"name":"Standup","when":{"weekdays":"09:30"},"ask":{"prompt":"Prep"}}"""), source = "chat")
            val once = JobSpec.parse(JSONObject("""{"name":"Remind","when":{"inSeconds":300},"ask":{"prompt":"Ping"}}"""), source = "chat")
            val notif = JobSpec.parse(JSONObject("""{"name":"Ship","trigger":{"notification":{"packageName":"com.example.shop"}},"ask":{"prompt":"Check"}}"""), source = "chat")

            assertEquals("Every hour", formatCadence(hourly))
            assertEquals("Hourly", formatCadence(hourly, compact = true))
            assertEquals("Every 3 hours", formatCadence(every3h))
            assertEquals("Every 3h", formatCadence(every3h, compact = true))
            assertEquals("Daily · 8 AM", formatCadence(daily, is24Hour = false))
            assertEquals("Daily · 08:00", formatCadence(daily, is24Hour = true))
            assertEquals("Daily", formatCadence(daily, compact = true))
            assertEquals("Weekdays · 9:30 AM", formatCadence(weekdays, is24Hour = false))
            assertEquals("Weekdays", formatCadence(weekdays, compact = true))
            assertEquals("Once", formatCadence(once))
            assertEquals("On com.example.shop notification", formatCadence(notif))
            assertEquals("On notification", formatCadence(notif, compact = true))

            assertEquals("1 run", pluralize(1, "run"))
            assertEquals("3 runs", pluralize(3, "run"))
            assertEquals("1 match", pluralize(1, "match", "matches"))
            assertEquals("0 matches", pluralize(0, "match", "matches"))
        } finally {
            Locale.setDefault(prev)
        }
    }

    @Test fun agesAndCountdownsUseTheirLargestUnits() {
        val now = 1_800_000_000_000L
        val min = 60_000L
        assertEquals("Just now", formatAgo(now - 30_000, now))
        assertEquals("12 min ago", formatAgo(now - 12 * min, now))
        assertEquals("3 h ago", formatAgo(now - 200 * min, now))
        assertEquals("1 day ago", formatAgo(now - 30 * 60 * min, now))
        assertEquals("Next run due now", nextRunIn(now - min, now))
        assertEquals("Next run in 1 min", nextRunIn(now + 5_000, now))
        assertEquals("Next run in 1 h", nextRunIn(now + 60 * min, now))
        assertEquals("Next run in 1 h 5 min", nextRunIn(now + 65 * min, now))
        assertEquals("Next run in 2 days", nextRunIn(now + 50 * 60 * min, now))
    }
}
