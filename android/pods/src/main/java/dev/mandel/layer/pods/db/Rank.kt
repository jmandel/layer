package dev.mandel.layer.pods.db

import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.NowPick
import dev.mandel.layer.pods.model.NowPickReason
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * 168-bucket hour-of-week decayed histogram (matching `android/totp/Rank.kt`)
 * stored per device in Layer as `pods.usage/<feedId>~<deviceTag>`.
 */
data class UsageRecord(
    val feedId: String,
    val deviceTag: String,
    val last: Long,
    val at: Long,
    val hist: DoubleArray,
) {
    val recordId: String get() = "$feedId~$deviceTag"

    fun toJson(): JSONObject = JSONObject()
        .put("last", last)
        .put("at", at)
        .put("hist", JSONArray().apply { hist.forEach { put(Math.round(it * 1000) / 1000.0) } })

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is UsageRecord) return false
        return feedId == other.feedId && deviceTag == other.deviceTag &&
            last == other.last && at == other.at && hist.contentEquals(other.hist)
    }

    override fun hashCode(): Int {
        var result = feedId.hashCode()
        result = 31 * result + deviceTag.hashCode()
        result = 31 * result + last.hashCode()
        result = 31 * result + at.hashCode()
        result = 31 * result + hist.contentHashCode()
        return result
    }

    companion object {
        fun fromJson(recordId: String, o: JSONObject): UsageRecord? {
            val sep = recordId.indexOf('~')
            if (sep <= 0 || sep >= recordId.lastIndex) return null
            val feedId = recordId.substring(0, sep)
            val deviceTag = recordId.substring(sep + 1)
            val a = o.optJSONArray("hist")
            val h = DoubleArray(Suggest.BUCKETS) { i -> a?.optDouble(i, 0.0) ?: 0.0 }
            return UsageRecord(feedId, deviceTag, o.optLong("last"), o.optLong("at"), h)
        }
    }
}

object Suggest {
    const val BUCKETS = 168
    private const val TAU_MS = 30.0 * 24 * 3600 * 1000
    private const val PUB_TAU_MS = 60.0 * 24 * 3600 * 1000

    fun hourOfWeek(ms: Long, zone: ZoneId): Int {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        return (t.dayOfWeek.value - 1) * 24 + t.hour
    }

    private fun decayed(u: UsageRecord, now: Long): DoubleArray {
        val f = exp(-(now - u.at).coerceAtLeast(0L) / TAU_MS)
        return DoubleArray(BUCKETS) { u.hist[it] * f }
    }

    fun record(u: UsageRecord?, feedId: String, deviceTag: String, now: Long, zone: ZoneId): UsageRecord {
        val h = u?.let { decayed(it, now) } ?: DoubleArray(BUCKETS)
        h[hourOfWeek(now, zone)] += 1.0
        return UsageRecord(feedId, deviceTag, now, now, h)
    }

    fun score(usages: List<UsageRecord>, now: Long, zone: ZoneId): Double {
        if (usages.isEmpty()) return 0.0
        val hw = hourOfWeek(now, zone)
        val hod = hw % 24
        fun at(h: DoubleArray, i: Int) = h[((i % BUCKETS) + BUCKETS) % BUCKETS]
        var s = 0.0
        for (u in usages) {
            val h = decayed(u, now)
            s += at(h, hw) + 0.5 * (at(h, hw - 1) + at(h, hw + 1)) + 0.25 * (at(h, hw - 2) + at(h, hw + 2))
            var otherDays = 0.0
            for (d in 0 until 7) {
                val i = d * 24 + hod
                if (i != hw) otherDays += at(h, i) + 0.5 * (at(h, i - 1) + at(h, i + 1))
            }
            s += 0.3 * otherDays / 6.0
            s += 0.02 * h.sum()
            val dt = (now - u.last).coerceAtLeast(0L).toDouble()
            s += 3.0 * exp(-dt / 3_600_000.0) + exp(-dt / 86_400_000.0)
        }
        return s
    }

    /**
     * Computes 60-day decayed publication histogram (`pubHist[168]`), median gap in hours,
     * and human-readable cadence summary (e.g. "Weekdays ~6am", "Weekly Thu", "Daily ~7am").
     */
    data class PubCadence(
        val pubHist: DoubleArray,
        val medianGapHours: Double,
        val summary: String,
    )

    fun computePubCadence(
        publishedAts: List<Long>,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): PubCadence {
        val valid = publishedAts.filter { it > 0L && it <= now + 86_400_000L }.sortedDescending()
        val hist = DoubleArray(BUCKETS)
        for (ts in valid.take(120)) {
            val age = (now - ts).coerceAtLeast(0L)
            val w = exp(-age / PUB_TAU_MS)
            if (w > 0.005) {
                hist[hourOfWeek(ts, zone)] += w
            }
        }
        val gapsHours = mutableListOf<Double>()
        for (i in 0 until minOf(valid.size - 1, 20)) {
            val gapH = (valid[i] - valid[i + 1]) / 3_600_000.0
            if (gapH >= 1.0) gapsHours.add(gapH)
        }
        gapsHours.sort()
        val medianGapH = when {
            gapsHours.isEmpty() -> 168.0
            gapsHours.size % 2 == 1 -> gapsHours[gapsHours.size / 2]
            else -> (gapsHours[gapsHours.size / 2 - 1] + gapsHours[gapsHours.size / 2]) / 2.0
        }.coerceIn(6.0, 24.0 * 60.0)

        val summary = formatCadenceSummary(hist, medianGapH, valid.size)
        return PubCadence(hist, medianGapH, summary)
    }

    private fun formatCadenceSummary(hist: DoubleArray, medianGapH: Double, totalEps: Int): String {
        if (totalEps == 0) return ""
        val dayTotals = DoubleArray(7) { d -> (0 until 24).sumOf { h -> hist[d * 24 + h] } }
        val hourTotals = DoubleArray(24) { h -> (0 until 7).sumOf { d -> hist[d * 24 + h] } }
        val peakHour = hourTotals.indices.maxByOrNull { hourTotals[it] } ?: 6
        val peakHourStr = formatHour(peakHour)

        val weekdaySum = (0..4).sumOf { dayTotals[it] }
        val weekendSum = dayTotals[5] + dayTotals[6]
        val totalWeight = weekdaySum + weekendSum

        val freq = when {
            medianGapH <= 32.0 && totalWeight > 0.5 && weekdaySum > weekendSum * 4.5 -> "Weekdays ~$peakHourStr"
            medianGapH <= 32.0 -> "Daily ~$peakHourStr"
            medianGapH <= 96.0 -> "${(168.0 / medianGapH).roundToInt().coerceIn(2, 4)}×/week"
            medianGapH <= 216.0 -> {
                val peakDay = dayTotals.indices.maxByOrNull { dayTotals[it] } ?: 0
                "Weekly ${DAY_NAMES[peakDay]}"
            }
            medianGapH <= 420.0 -> "Biweekly"
            else -> "Monthly"
        }
        return "$freq · $totalEps eps"
    }

    private fun formatHour(h: Int): String = when {
        h == 0 -> "12am"
        h < 12 -> "${h}am"
        h == 12 -> "12pm"
        else -> "${h - 12}pm"
    }

    private val DAY_NAMES = arrayOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

    /**
     * Ranks up to [maxPicks] (default 3) "Now" cluster picks blending:
     * 1. Cross-device / local in-progress episodes (highest recency boost),
     * 2. Hour-of-week `Suggest` picks for shows with unplayed episodes,
     * 3. Queue head.
     * Deduplicates by episode (`mediaId`) and avoids repeating the same feed twice.
     */
    fun rankNowPicks(
        feeds: List<Feed>,
        inProgressEpisodes: List<Episode>,
        latestUnplayedByFeed: Map<String, Episode>,
        queueHead: Episode?,
        usageByFeed: Map<String, List<UsageRecord>>,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        maxPicks: Int = 3,
    ): List<NowPick> {
        val feedMap = feeds.associateBy { it.id }
        val candidates = mutableListOf<NowPick>()

        // 1. In-progress episodes (ordered by playedAt desc)
        for (ep in inProgressEpisodes) {
            val feed = feedMap[ep.feedId] ?: continue
            if (feed.archived) continue
            val ageMs = (now - ep.playedAt).coerceAtLeast(0L).toDouble()
            val recency = 10.0 * exp(-ageMs / (18.0 * 3_600_000.0)) + 2.0 * exp(-ageMs / (7.0 * 86_400_000.0))
            val habit = score(usageByFeed[feed.id].orEmpty(), now, zone)
            candidates += NowPick(ep, feed, NowPickReason.IN_PROGRESS, 20.0 + recency + 0.5 * habit)
        }

        // 2. Hour-of-week Suggest picks (fresh unplayed episodes for habitual shows)
        for ((feedId, ep) in latestUnplayedByFeed) {
            val feed = feedMap[feedId] ?: continue
            if (feed.archived) continue
            val habit = score(usageByFeed[feedId].orEmpty(), now, zone)
            val ageMs = (now - ep.publishedAt).coerceAtLeast(0L).toDouble()
            val freshness = if (ep.publishedAt > 0L) 3.0 * exp(-ageMs / (24.0 * 3_600_000.0)) else 0.0
            val total = habit * 4.0 + freshness
            if (total > 0.25) {
                candidates += NowPick(ep, feed, NowPickReason.SUGGESTED, total)
            }
        }

        // 3. Queue head
        if (queueHead != null) {
            val feed = feedMap[queueHead.feedId]
            if (feed != null && !feed.archived) {
                candidates += NowPick(queueHead, feed, NowPickReason.QUEUE_HEAD, 18.0)
            }
        }

        val picked = mutableListOf<NowPick>()
        val seenFeeds = mutableSetOf<String>()
        val seenEps = mutableSetOf<String>()
        for (c in candidates.sortedByDescending { it.score }) {
            if (c.episode.mediaId in seenEps || c.feed.id in seenFeeds) continue
            picked += c
            seenEps += c.episode.mediaId
            seenFeeds += c.feed.id
            if (picked.size >= maxPicks) break
        }
        return picked
    }
}
