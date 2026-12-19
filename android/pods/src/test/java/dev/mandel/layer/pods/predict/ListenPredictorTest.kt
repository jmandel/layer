package dev.mandel.layer.pods.predict

import dev.mandel.layer.pods.db.Suggest
import dev.mandel.layer.pods.db.UsageRecord
import dev.mandel.layer.pods.model.DownloadOrigin
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.Feed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class ListenPredictorTest {
    private val zone = ZoneId.of("America/Chicago")
    private val hourMs = 3_600_000L
    private val dayMs = 24L * hourMs

    @Test
    fun detectsSerializedShowAndRecommendsNextChronologicalEpisode() {
        val now = ZonedDateTime.of(2026, 12, 18, 19, 0, 0, 0, zone).toInstant().toEpochMilli()
        val taz = Feed(id = "taz", url = "https://taz", title = "The Adventure Zone", medianGapHours = 336.0)

        // 20 episodes published years ago; user played Ep 1, Ep 2, Ep 3 in ascending chronological order
        val eps = (1..20).map { i ->
            val pubAt = now - (365L - i * 14L) * dayMs
            val played = i <= 3
            val playedAt = if (played) now - (4L - i) * dayMs else 0L
            Episode(
                id = "ep$i",
                feedId = "taz",
                mediaUrl = "https://taz/$i.mp3",
                title = "Ep $i",
                publishedAt = pubAt,
                durationMs = 3_600_000L,
                played = played,
                playedAt = playedAt,
            )
        }

        val orderInfo = ListenPredictor.detectOrderPattern(eps, taz.medianGapHours)
        assertEquals(ListenPredictor.OrderPattern.SERIALIZED, orderInfo.pattern)
        assertEquals("ep4", orderInfo.orderedUnplayed.first().id)

        val preds = ListenPredictor.predict(
            feeds = listOf(taz),
            episodesByFeed = mapOf("taz" to eps),
            usageByFeed = emptyMap(),
            now = now,
            zone = zone,
        )
        assertTrue(preds.isNotEmpty())
        assertEquals("Ep 4 (next in series) should outrank latest Ep 20", "ep4", preds.first().episode.id)
        assertEquals("Next in series", preds.first().reason)
    }

    @Test
    fun detectsTimelyDailyShowEvenWhenPlayedDayByDay() {
        val now = ZonedDateTime.of(2026, 12, 17, 7, 30, 0, 0, zone).toInstant().toEpochMilli() // Thu 7:30am
        val upFirst = Feed(id = "uf", url = "https://uf", title = "Up First", medianGapHours = 24.0)

        // Back-catalog of 10 older unplayed episodes, plus Mon/Tue/Wed played right after release, and Thu just dropped
        val eps = mutableListOf<Episode>()
        for (d in 15 downTo 5) {
            eps += Episode(
                id = "old$d",
                feedId = "uf",
                mediaUrl = "https://uf/old$d.mp3",
                title = "Old $d",
                publishedAt = now - d * dayMs,
                durationMs = 900_000L,
            )
        }
        // Played Mon (3d ago), Tue (2d ago), Wed (1d ago) within 2 hours of release
        for (d in listOf(3, 2, 1)) {
            val pub = now - d * dayMs - hourMs
            eps += Episode(
                id = "day$d",
                feedId = "uf",
                mediaUrl = "https://uf/d$d.mp3",
                title = "Day -$d",
                publishedAt = pub,
                durationMs = 900_000L,
                played = true,
                playedAt = pub + hourMs,
            )
        }
        // Thu just released 1h ago
        val thu = Episode(
            id = "thu",
            feedId = "uf",
            mediaUrl = "https://uf/thu.mp3",
            title = "Thursday News",
            publishedAt = now - hourMs,
            durationMs = 900_000L,
        )
        eps += thu

        val orderInfo = ListenPredictor.detectOrderPattern(eps, upFirst.medianGapHours)
        assertEquals(ListenPredictor.OrderPattern.TIMELY, orderInfo.pattern)
        assertEquals("thu", orderInfo.orderedUnplayed.first().id)

        val preds = ListenPredictor.predict(
            feeds = listOf(upFirst),
            episodesByFeed = mapOf("uf" to eps),
            usageByFeed = emptyMap(),
            now = now,
            zone = zone,
        )
        assertEquals("thu", preds.first().episode.id)
    }

    @Test
    fun detectsTimelyShowWhenPlayedNewestFirstDescending() {
        val now = ZonedDateTime.of(2026, 12, 18, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
        val eps = (1..10).map { i ->
            val played = i in 7..9
            // Played 9, then 8, then 7 (descending pubDate)
            val playedAt = when (i) {
                9 -> now - 3 * dayMs
                8 -> now - 2 * dayMs
                7 -> now - 1 * dayMs
                else -> 0L
            }
            Episode(
                id = "e$i",
                feedId = "f",
                mediaUrl = "https://f/$i.mp3",
                title = "Ep $i",
                publishedAt = now - (11 - i) * dayMs,
                played = played,
                playedAt = playedAt,
            )
        }
        val order = ListenPredictor.detectOrderPattern(eps, 24.0)
        assertEquals(ListenPredictor.OrderPattern.TIMELY, order.pattern)
        assertEquals("e10", order.orderedUnplayed.first().id)
    }

    @Test
    fun timeSlotAffinityAppliesGaussianSmoothingAndWeekdayPriorAndWorksFromEpisodeHistory() {
        val mon7am = ZonedDateTime.of(2026, 12, 14, 7, 15, 0, 0, zone)
        // Build Layer-imported episode history at Mon/Tue/Wed/Thu 7:15am (no UsageRecord yet!)
        val historyEps = (0L..3L).map { d ->
            val ts = mon7am.plusDays(d).toInstant().toEpochMilli()
            Episode(
                id = "h$d",
                feedId = "uf",
                mediaUrl = "https://uf/$d.mp3",
                title = "H$d",
                publishedAt = ts - hourMs,
                played = true,
                playedAt = ts,
            )
        }

        // Next week Monday 7am (exact match), Monday 8am (+1h Gaussian neighbor), Friday 7am (weekday prior),
        // Saturday 7am (weekend), Monday 11pm (off-slot)
        val nextMon7am = mon7am.plusWeeks(1).toInstant().toEpochMilli()
        val nextMon8am = mon7am.plusWeeks(1).withHour(8).toInstant().toEpochMilli()
        val nextFri7am = mon7am.plusWeeks(1).plusDays(4).toInstant().toEpochMilli()
        val nextSat7am = mon7am.plusWeeks(1).plusDays(5).toInstant().toEpochMilli()
        val nextMon11pm = mon7am.plusWeeks(1).withHour(23).toInstant().toEpochMilli()

        val sExact = ListenPredictor.computeTimeSlotAffinity(emptyList(), historyEps, nextMon7am, zone)
        val sPlus1h = ListenPredictor.computeTimeSlotAffinity(emptyList(), historyEps, nextMon8am, zone)
        val sFriPrior = ListenPredictor.computeTimeSlotAffinity(emptyList(), historyEps, nextFri7am, zone)
        val sSat = ListenPredictor.computeTimeSlotAffinity(emptyList(), historyEps, nextSat7am, zone)
        val sNight = ListenPredictor.computeTimeSlotAffinity(emptyList(), historyEps, nextMon11pm, zone)

        assertTrue("exact ($sExact) > +1h ($sPlus1h)", sExact > sPlus1h)
        assertTrue("+1h ($sPlus1h) > night ($sNight)", sPlus1h > sNight * 3.0)
        assertTrue("Friday weekday prior ($sFriPrior) > Saturday weekend ($sSat)", sFriPrior > sSat * 2.0)
        assertTrue("exact affinity should be strong on Day 1 from imported history", sExact > 0.50)

        // Also check UsageRecord parity
        var u: UsageRecord? = null
        for (d in 0L..3L) {
            u = Suggest.record(u, "uf", "dev1", mon7am.plusDays(d).toInstant().toEpochMilli(), zone)
        }
        val sWithUsage = ListenPredictor.computeTimeSlotAffinity(listOf(u!!), historyEps, nextMon7am, zone)
        assertEquals("elementwise max avoids double counting", sExact, sWithUsage, 0.08)
    }

    @Test
    fun freshnessDecaysFasterForDailyNewsThanWeeklyOrMonthlyShows() {
        val now = 1_760_000_000_000L
        val pub48hAgo = now - 48L * hourMs

        val dailyFresh = ListenPredictor.computeFreshness(pub48hAgo, medianGapHours = 24.0, now = now)
        val weeklyFresh = ListenPredictor.computeFreshness(pub48hAgo, medianGapHours = 168.0, now = now)
        val monthlyFresh = ListenPredictor.computeFreshness(pub48hAgo, medianGapHours = 720.0, now = now)

        assertTrue("daily 48h freshness ($dailyFresh) should decay below 0.35", dailyFresh < 0.35)
        assertTrue("weekly 48h freshness ($weeklyFresh) should stay above 0.75", weeklyFresh > 0.75)
        assertTrue("monthly ($monthlyFresh) > weekly ($weeklyFresh) > daily ($dailyFresh)", monthlyFresh > weeklyFresh && weeklyFresh > dailyFresh)
    }

    @Test
    fun ranksInProgressAtTopAndRespectsDismissals() {
        val now = ZonedDateTime.of(2026, 12, 18, 8, 0, 0, 0, zone).toInstant().toEpochMilli()
        val f1 = Feed(id = "f1", url = "u1", title = "Show 1", medianGapHours = 168.0)
        val f2 = Feed(id = "f2", url = "u2", title = "Show 2", medianGapHours = 168.0)
        val f3 = Feed(id = "f3", url = "u3", title = "Show 3", medianGapHours = 168.0)

        val inProg = Episode(
            id = "e1", feedId = "f1", mediaUrl = "https://f1/1.mp3", title = "Halfway",
            publishedAt = now - 3 * dayMs, durationMs = 3_600_000L, positionMs = 2_520_000L, playedAt = now - hourMs,
        )
        val fresh = Episode(
            id = "e2", feedId = "f2", mediaUrl = "https://f2/2.mp3", title = "Fresh",
            publishedAt = now - 2 * hourMs, durationMs = 1_800_000L,
        )
        val dismissed = Episode(
            id = "e3", feedId = "f3", mediaUrl = "https://f3/3.mp3", title = "Dismissed",
            publishedAt = now - hourMs, durationMs = 1_800_000L,
        )

        val preds = ListenPredictor.predict(
            feeds = listOf(f1, f2, f3),
            episodesByFeed = mapOf("f1" to listOf(inProg), "f2" to listOf(fresh), "f3" to listOf(dismissed)),
            usageByFeed = emptyMap(),
            dismissedMediaIds = setOf(dismissed.mediaId),
            now = now,
            zone = zone,
        )

        assertEquals(2, preds.size)
        assertEquals("e1", preds[0].episode.id)
        assertEquals("In progress · 18m left", preds[0].reason)
        assertEquals("e2", preds[1].episode.id)
        assertFalse(preds[1].reason.contains("queue", ignoreCase = true))
        assertFalse(preds.any { it.episode.id == "e3" })
    }

    @Test
    fun onlineWeightUpdatesLearnFromFeedbackAndStayStrictlyBounded() {
        val features = ListenPredictor.FeatureVector(
            inProgress = 0.0,
            timeSlotAffinity = 0.9,
            showAffinity = 0.8,
            orderFit = 1.0,
            freshness = 0.7,
        )
        val w0 = ListenPredictor.PredictorWeights.DEFAULT
        val s0 = w0.score(features)

        // Positive feedback (played/completed) increases predicted score
        val wPos = w0.update(features, label = 1.0)
        assertTrue("positive feedback should increase score", wPos.score(features) > s0)

        // Negative feedback (dismissed) decreases predicted score
        val wNeg = w0.update(features, label = 0.0)
        assertTrue("negative feedback should decrease score", wNeg.score(features) < s0)

        // 500 repeated extreme updates stay finite and strictly within safe bounds
        var wHi = w0
        var wLo = w0
        repeat(500) {
            wHi = wHi.update(features, label = 1.0)
            wLo = wLo.update(features, label = 0.0)
        }
        for (w in listOf(wHi, wLo)) {
            assertTrue(w.bias in ListenPredictor.PredictorWeights.MIN_BIAS..ListenPredictor.PredictorWeights.MAX_BIAS)
            for (v in listOf(w.inProgress, w.timeSlotAffinity, w.showAffinity, w.orderFit, w.freshness)) {
                assertTrue("weight $v out of bounds", v in ListenPredictor.PredictorWeights.MIN_FEATURE_WEIGHT..ListenPredictor.PredictorWeights.MAX_FEATURE_WEIGHT)
            }
            // Round-trip through SQLite map
            assertEquals(w, ListenPredictor.PredictorWeights.fromMap(w.toMap()))
        }
    }

    @Test
    fun predictUnstartedStrictlyExcludesPartiallyPlayedWhileUnifiedPredictIncludesBothForSmartCache() {
        val now = ZonedDateTime.of(2026, 12, 18, 9, 0, 0, 0, zone).toInstant().toEpochMilli()
        val f1 = Feed(id = "f1", url = "u1", title = "Serialized Show", medianGapHours = 168.0)
        val f2 = Feed(id = "f2", url = "u2", title = "Daily Show", medianGapHours = 24.0)

        // Serialized show: ep1 played, ep2 in progress (25 min), ep3 tiny touch (5s), ep4 & ep5 strictly unstarted
        val f1Eps = listOf(
            Episode(
                id = "s1", feedId = "f1", mediaUrl = "https://f1/1.mp3", title = "Ep 1",
                publishedAt = now - 50 * dayMs, durationMs = 3_600_000L, played = true, playedAt = now - 4 * dayMs,
            ),
            Episode(
                id = "s2", feedId = "f1", mediaUrl = "https://f1/2.mp3", title = "Ep 2 In Progress",
                publishedAt = now - 40 * dayMs, durationMs = 3_600_000L, positionMs = 1_500_000L, playedAt = now - hourMs,
            ),
            Episode(
                id = "s3", feedId = "f1", mediaUrl = "https://f1/3.mp3", title = "Ep 3 Touched 5s",
                publishedAt = now - 30 * dayMs, durationMs = 3_600_000L, positionMs = 5_000L, playedAt = now - 2 * hourMs,
            ),
            Episode(
                id = "s4", feedId = "f1", mediaUrl = "https://f1/4.mp3", title = "Ep 4 Unstarted",
                publishedAt = now - 20 * dayMs, durationMs = 3_600_000L, positionMs = 0L, played = false,
            ),
            Episode(
                id = "s5", feedId = "f1", mediaUrl = "https://f1/5.mp3", title = "Ep 5 Unstarted",
                publishedAt = now - 10 * dayMs, durationMs = 3_600_000L, positionMs = 0L, played = false,
            ),
        )
        // Daily show: one in-progress, one brand-new unstarted
        val f2Eps = listOf(
            Episode(
                id = "d1", feedId = "f2", mediaUrl = "https://f2/1.mp3", title = "Yesterday Partial",
                publishedAt = now - dayMs, durationMs = 1_200_000L, positionMs = 600_000L, playedAt = now - 3 * hourMs,
            ),
            Episode(
                id = "d2", feedId = "f2", mediaUrl = "https://f2/2.mp3", title = "Today Fresh",
                publishedAt = now - hourMs, durationMs = 1_200_000L, positionMs = 0L, played = false,
            ),
        )

        val feeds = listOf(f1, f2)
        val byFeed = mapOf("f1" to f1Eps, "f2" to f2Eps)

        // 1. For You (predictUnstarted): STRICTLY !played && positionMs == 0L!
        val forYou = ListenPredictor.predictUnstarted(
            feeds = feeds,
            episodesByFeed = byFeed,
            usageByFeed = emptyMap(),
            now = now,
            zone = zone,
        )
        assertTrue("For You should have unstarted predictions", forYou.isNotEmpty())
        for (p in forYou) {
            assertFalse("For You must never include played episodes (${p.episode.id})", p.episode.played)
            assertEquals("For You must strictly require positionMs == 0L (${p.episode.id})", 0L, p.episode.positionMs)
        }
        assertFalse(forYou.any { it.episode.id == "s2" || it.episode.id == "s3" || it.episode.id == "d1" })
        assertTrue(forYou.any { it.episode.id == "s4" })
        assertTrue(forYou.any { it.episode.id == "d2" })

        // 2. Smart Cache (unified predict): MUST include BOTH in-progress AND unstarted ranked by probability!
        val unified = ListenPredictor.predict(
            feeds = feeds,
            episodesByFeed = byFeed,
            usageByFeed = emptyMap(),
            now = now,
            zone = zone,
        )
        assertTrue("Unified Smart Cache ranking must include in-progress s2", unified.any { it.episode.id == "s2" })
        assertTrue("Unified Smart Cache ranking must include in-progress d1", unified.any { it.episode.id == "d1" })
        assertTrue("Unified Smart Cache ranking must include unstarted d2", unified.any { it.episode.id == "d2" })
        // In-progress episodes outrank unstarted episodes by default weights
        assertTrue("Top unified pick should be in-progress", unified.first().episode.isInProgress)
    }

    @Test
    fun dayAheadFollowsElapsedHoursAcrossDstAndWeekBoundary() {
        for ((month, day, peak) in listOf(Triple(3, 8, 2), Triple(11, 1, 23), Triple(12, 20, 12))) {
            val now = ZonedDateTime.of(2026, month, day, if (month == 12) 18 else 0, 0, 0, 0, zone).toInstant().toEpochMilli()
            val hist = DoubleArray(Suggest.BUCKETS)
            hist[if (month == 12) peak else 6 * 24 + peak] = 1.0
            val usage = listOf(UsageRecord("show", "phone", now, now, hist))
            val expected = (0 until 24).maxOf { offset ->
                val sample = now + offset * hourMs
                // Keep histogram mass fixed at planning time.
                ListenPredictor.computeTimeSlotAffinity(listOf(usage.single().copy(at = sample)), emptyList(), sample, zone)
            }
            // The peak itself is skipped in spring and outside the window in fall.
            val actual = ListenPredictor.computeDayAheadTimeSlotAffinity(usage, emptyList(), now, zone)
            assertEquals(expected, actual, 1e-9)
        }
    }

    @Test
    fun dayAheadTimeSlotAffinityCapturesMorningAndEveningPeaksDuringOvernightRun() {
        val mon = ZonedDateTime.of(2026, 12, 14, 0, 0, 0, 0, zone)
        // Morning show played Mon–Thu at 7:00 AM
        val morningHistory = (0L..3L).map { d ->
            val ts = mon.plusDays(d).withHour(7).toInstant().toEpochMilli()
            Episode(
                id = "mh$d", feedId = "morn", mediaUrl = "https://morn/h$d.mp3", title = "MH $d",
                publishedAt = ts - hourMs, played = true, playedAt = ts,
            )
        }
        // Evening show played Mon–Thu at 6:00 PM
        val eveningHistory = (0L..3L).map { d ->
            val ts = mon.plusDays(d).withHour(18).toInstant().toEpochMilli()
            Episode(
                id = "eh$d", feedId = "eve", mediaUrl = "https://eve/h$d.mp3", title = "EH $d",
                publishedAt = ts - hourMs, played = true, playedAt = ts,
            )
        }

        // Overnight Smart Cache runs next Monday 2:00 AM while charging (direct Mon 7am & 6pm peaks ahead!)
        val nextMon2am = mon.plusWeeks(1).withHour(2).toInstant().toEpochMilli()

        val morningLive2am = ListenPredictor.computeTimeSlotAffinity(emptyList(), morningHistory, nextMon2am, zone)
        val eveningLive2am = ListenPredictor.computeTimeSlotAffinity(emptyList(), eveningHistory, nextMon2am, zone)
        val morningDayAhead = ListenPredictor.computeDayAheadTimeSlotAffinity(emptyList(), morningHistory, nextMon2am, zone)
        val eveningDayAhead = ListenPredictor.computeDayAheadTimeSlotAffinity(emptyList(), eveningHistory, nextMon2am, zone)

        assertTrue("Live 2am morning affinity ($morningLive2am) should be low", morningLive2am < 0.10)
        assertTrue("Live 2am evening affinity ($eveningLive2am) should be low", eveningLive2am < 0.10)
        assertTrue("Day-ahead 2am morning affinity ($morningDayAhead) should capture 7am peak", morningDayAhead > 0.50)
        assertTrue("Day-ahead 2am evening affinity ($eveningDayAhead) should capture 6pm peak", eveningDayAhead > 0.50)

        // Compare predict(..., dayAheadTimeSlot = true) vs false at 2 AM
        val fMorn = Feed(id = "morn", url = "https://morn", title = "Morning News", medianGapHours = 24.0)
        val fEve = Feed(id = "eve", url = "https://eve", title = "Evening Walk", medianGapHours = 24.0)
        val mornUnplayed = Episode(
            id = "m_new", feedId = "morn", mediaUrl = "https://morn/new.mp3", title = "Monday Morning",
            publishedAt = nextMon2am - hourMs, durationMs = 1_200_000L,
        )
        val eveUnplayed = Episode(
            id = "e_new", feedId = "eve", mediaUrl = "https://eve/new.mp3", title = "Monday Evening",
            publishedAt = nextMon2am - hourMs, durationMs = 1_200_000L,
        )

        val livePreds = ListenPredictor.predict(
            feeds = listOf(fMorn, fEve),
            episodesByFeed = mapOf("morn" to (morningHistory + mornUnplayed), "eve" to (eveningHistory + eveUnplayed)),
            usageByFeed = emptyMap(),
            now = nextMon2am,
            zone = zone,
            dayAheadTimeSlot = false,
        ).associateBy { it.episode.id }
        val dayAheadPreds = ListenPredictor.predict(
            feeds = listOf(fMorn, fEve),
            episodesByFeed = mapOf("morn" to (morningHistory + mornUnplayed), "eve" to (eveningHistory + eveUnplayed)),
            usageByFeed = emptyMap(),
            now = nextMon2am,
            zone = zone,
            dayAheadTimeSlot = true,
        ).associateBy { it.episode.id }

        assertTrue(
            "Day-ahead score for morning show should exceed 2am live score",
            dayAheadPreds.getValue("m_new").score > livePreds.getValue("m_new").score + 0.05f,
        )
        assertTrue(
            "Day-ahead score for evening show should exceed 2am live score",
            dayAheadPreds.getValue("e_new").score > livePreds.getValue("e_new").score + 0.05f,
        )
    }

    @Test
    fun forYouCachedOrActiveOnlyStrictlyExcludesUncachedAndRanksAllCachedByLiveTimeSlot() {
        val mon = ZonedDateTime.of(2026, 12, 14, 0, 0, 0, 0, zone)
        val fMorn = Feed(id = "morn", url = "https://morn", title = "Morning Show", medianGapHours = 24.0)
        val fEve = Feed(id = "eve", url = "https://eve", title = "Evening Show", medianGapHours = 24.0)
        val fManual = Feed(id = "man", url = "https://man", title = "Manual Show", medianGapHours = 168.0)

        val morningHistory = (0L..3L).map { d ->
            val ts = mon.plusDays(d).withHour(7).toInstant().toEpochMilli()
            Episode(
                id = "mh$d", feedId = "morn", mediaUrl = "https://morn/h$d.mp3", title = "MH $d",
                publishedAt = ts - hourMs, played = true, playedAt = ts,
            )
        }
        val eveningHistory = (0L..3L).map { d ->
            val ts = mon.plusDays(d).withHour(18).toInstant().toEpochMilli()
            Episode(
                id = "eh$d", feedId = "eve", mediaUrl = "https://eve/h$d.mp3", title = "EH $d",
                publishedAt = ts - hourMs, played = true, playedAt = ts,
            )
        }

        val fri7am = mon.plusDays(4).withHour(7).toInstant().toEpochMilli()
        val fri6pm = mon.plusDays(4).withHour(18).toInstant().toEpochMilli()

        val mornCached = Episode(
            id = "m_cached", feedId = "morn", mediaUrl = "https://morn/c.mp3", title = "Morning Cached",
            publishedAt = fri7am - 2 * hourMs, downloadState = DownloadState.DOWNLOADED,
            downloadOrigin = DownloadOrigin.AUTO_CACHE, localPath = "/cache/m.mp3",
        )
        val mornUncached = Episode(
            id = "m_uncached", feedId = "morn", mediaUrl = "https://morn/u.mp3", title = "Morning Uncached",
            publishedAt = fri7am - hourMs, downloadState = DownloadState.NONE,
        )
        val mornFailed = Episode(
            id = "m_failed", feedId = "morn", mediaUrl = "https://morn/f.mp3", title = "Morning Failed",
            publishedAt = fri7am - hourMs, downloadState = DownloadState.FAILED,
        )
        val eveCached = Episode(
            id = "e_cached", feedId = "eve", mediaUrl = "https://eve/c.mp3", title = "Evening Cached",
            publishedAt = fri7am - 3 * hourMs, downloadState = DownloadState.DOWNLOADED,
            downloadOrigin = DownloadOrigin.AUTO_CACHE, localPath = "/cache/e.mp3",
        )
        val eveDownloading = Episode(
            id = "e_dl", feedId = "eve", mediaUrl = "https://eve/dl.mp3", title = "Evening Downloading",
            publishedAt = fri7am - 2 * hourMs, downloadState = DownloadState.DOWNLOADING,
        )
        val eveInProgressCached = Episode(
            id = "e_inprog", feedId = "eve", mediaUrl = "https://eve/ip.mp3", title = "Evening In Progress",
            publishedAt = fri7am - 4 * hourMs, positionMs = 300_000L, durationMs = 1_800_000L,
            downloadState = DownloadState.DOWNLOADED, localPath = "/cache/ip.mp3",
        )
        // 4 manually downloaded episodes + 1 queued from one show (tests no 3-per-show cap when cachedOrActiveOnly=true)
        val manualEps = (1..4).map { i ->
            Episode(
                id = "man_$i", feedId = "man", mediaUrl = "https://man/$i.mp3", title = "Manual $i",
                publishedAt = fri7am - (10 + i) * hourMs, downloadState = DownloadState.DOWNLOADED,
                downloadOrigin = DownloadOrigin.MANUAL, localPath = "/cache/man_$i.mp3",
            )
        } + Episode(
            id = "man_q", feedId = "man", mediaUrl = "https://man/q.mp3", title = "Manual Queued",
            publishedAt = fri7am - 15 * hourMs, downloadState = DownloadState.QUEUED,
        )

        val byFeed = mapOf(
            "morn" to (morningHistory + mornUncached + mornFailed + mornCached),
            "eve" to (eveningHistory + eveCached + eveDownloading + eveInProgressCached),
            "man" to manualEps,
        )

        // At 7:00 AM: Morning cached pick floats to #1!
        val at7am = ListenPredictor.predictUnstarted(
            feeds = listOf(fMorn, fEve, fManual),
            episodesByFeed = byFeed,
            usageByFeed = emptyMap(),
            now = fri7am,
            zone = zone,
            maxResults = 40,
            cachedOrActiveOnly = true,
        )
        assertTrue("All For You picks must be cached/downloading/queued", at7am.all { it.episode.isCachedOrActive })
        assertTrue("All For You picks must be strictly unstarted", at7am.all { !it.episode.played && it.episode.positionMs == 0L })
        assertFalse("Uncached episode must never appear", at7am.any { it.episode.id == "m_uncached" })
        assertFalse("Failed episode must never appear", at7am.any { it.episode.id == "m_failed" })
        assertFalse("In-progress episode must never appear", at7am.any { it.episode.id == "e_inprog" })
        assertEquals("All 8 cached/active unstarted episodes must be eligible", 8, at7am.size)
        assertEquals("Morning cached pick should rank #1 at 7 AM", "m_cached", at7am.first().episode.id)

        // At 6:00 PM: Evening cached pick floats to #1!
        val at6pm = ListenPredictor.predictUnstarted(
            feeds = listOf(fMorn, fEve, fManual),
            episodesByFeed = byFeed,
            usageByFeed = emptyMap(),
            now = fri6pm,
            zone = zone,
            maxResults = 40,
            cachedOrActiveOnly = true,
        )
        assertEquals("Evening cached pick should rank #1 at 6 PM", "e_cached", at6pm.first().episode.id)
    }

    @Test
    fun smartCacheDayAheadPoolDoesNotCrowdOutUnstartedPicksBehindInProgress() {
        val now = ZonedDateTime.of(2026, 12, 18, 2, 0, 0, 0, zone).toInstant().toEpochMilli()
        val feeds = mutableListOf<Feed>()
        val byFeed = mutableMapOf<String, List<Episode>>()

        // 50 shows with in-progress episodes
        for (i in 1..50) {
            val fid = "ip_$i"
            feeds += Feed(id = fid, url = "https://$fid", title = "InProg $i", medianGapHours = 168.0)
            byFeed[fid] = listOf(
                Episode(
                    id = "ep_ip_$i", feedId = fid, mediaUrl = "https://$fid/1.mp3", title = "InProg Ep $i",
                    publishedAt = now - 2 * dayMs, durationMs = 3_600_000L, positionMs = 1_200_000L, playedAt = now - hourMs,
                ),
            )
        }
        // 10 unstarted fresh shows
        for (i in 1..10) {
            val fid = "un_$i"
            feeds += Feed(id = fid, url = "https://$fid", title = "Unstarted $i", medianGapHours = 24.0)
            byFeed[fid] = listOf(
                Episode(
                    id = "ep_un_$i", feedId = fid, mediaUrl = "https://$fid/1.mp3", title = "Unstarted Ep $i",
                    publishedAt = now - hourMs, durationMs = 1_800_000L,
                ),
            )
        }

        // Old limit of 40 would crowd out ALL unstarted picks behind the 50 in-progress episodes!
        val old40 = ListenPredictor.predict(
            feeds = feeds, episodesByFeed = byFeed, usageByFeed = emptyMap(),
            now = now, zone = zone, maxResults = 40, dayAheadTimeSlot = true,
        )
        assertEquals("With maxResults=40, 50 in-progress episodes crowd out all unstarted", 0, old40.count { !it.episode.isInProgress })

        // New Smart Cache candidate pool of 120 keeps all 50 in-progress AND all 10 unstarted picks!
        val smart120 = ListenPredictor.predict(
            feeds = feeds, episodesByFeed = byFeed, usageByFeed = emptyMap(),
            now = now, zone = zone, maxResults = 120, dayAheadTimeSlot = true,
        )
        assertEquals(60, smart120.size)
        assertEquals(10, smart120.count { !it.episode.isInProgress })
    }
}
