package dev.mandel.layer.pods.transcript

import dev.mandel.layer.pods.db.AutoTranscribeRunEntry
import dev.mandel.layer.pods.model.DownloadState
import dev.mandel.layer.pods.model.Episode
import dev.mandel.layer.pods.model.EpisodeTranscriptMeta
import dev.mandel.layer.pods.model.Feed
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.model.TranscriptProvenance
import dev.mandel.layer.pods.model.TranscriptStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime

class AutoTranscribePlannerTest {

    private val dayMs = 86_400_000L
    private val minMs = 60_000L
    private val nowMs = ZonedDateTime.of(2026, 12, 21, 23, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

    private fun ep(
        feedId: String,
        id: String,
        daysAgo: Long,
        durationMin: Long = 40L,
        downloaded: Boolean = true,
        played: Boolean = false,
    ) = Episode(
        id = id,
        feedId = feedId,
        mediaUrl = "https://cdn.example.org/$feedId/$id.mp3",
        title = "Ep $id",
        publishedAt = nowMs - daysAgo * dayMs,
        durationMs = durationMin * minMs,
        played = played,
        downloadState = if (downloaded) DownloadState.DOWNLOADED else DownloadState.NONE,
        localPath = if (downloaded) "/files/${feedId}_$id.audio" else null,
    )

    @Test
    fun historical500EpisodeBacklogIsCappedToLatest2RecentDownloadedEpisodes() {
        val feed = Feed(id = "f1", url = "https://a/1", title = "Deep Archive")
        val episodes = (1..500).map { i ->
            ep("f1", "e$i", daysAgo = i.toLong(), durationMin = 30L)
        }
        val plan = AutoTranscribePlanner.selectCandidates(
            feeds = listOf(feed),
            defaults = ShowDefaults(autoTranscribe = true),
            feedPrefsByFeedId = emptyMap(),
            downloadedEpisodes = episodes,
            transcriptMetaByMediaId = emptyMap(),
            existingNightRuns = emptyList(),
            nowMs = nowMs,
            zone = ZoneOffset.UTC,
        )
        // Max 2 per feed (and only published within 14 days!)
        assertEquals(listOf("e1", "e2"), plan.selected.map { it.id })
    }

    @Test
    fun enforcesThreeEpisodeAnd180MinuteNightlyCapsAcrossFeeds() {
        val feeds = (1..4).map { i -> Feed(id = "f$i", url = "https://a/$i", title = "Show $i") }
        val episodes = listOf(
            ep("f1", "a1", daysAgo = 1, durationMin = 70L),
            ep("f2", "b1", daysAgo = 2, durationMin = 70L),
            ep("f3", "c1", daysAgo = 3, durationMin = 70L), // 70+70+70 = 210 > 180 min!
            ep("f4", "d1", daysAgo = 4, durationMin = 30L), // 70+70+30 = 170 <= 180 min!
        )
        val plan = AutoTranscribePlanner.selectCandidates(
            feeds = feeds,
            defaults = ShowDefaults(autoTranscribe = true),
            feedPrefsByFeedId = emptyMap(),
            downloadedEpisodes = episodes,
            transcriptMetaByMediaId = emptyMap(),
            existingNightRuns = emptyList(),
            nowMs = nowMs,
            zone = ZoneOffset.UTC,
        )
        assertEquals(listOf("a1", "b1", "d1"), plan.selected.map { it.id })
        assertEquals(0, plan.remainingEpisodeSlots)

        // When 3 distinct episodes already ran tonight (even if one failed), 4th cannot run!
        val nightKey = AutoTranscribePlanner.nightKeyFor(nowMs, ZoneOffset.UTC)
        val ledger = listOf(
            AutoTranscribeRunEntry(nightKey, "f1", "a1", nowMs - 3000, nowMs - 2000, AutoTranscribePlanner.RESULT_READY),
            AutoTranscribeRunEntry(nightKey, "f2", "b1", nowMs - 2000, nowMs - 1000, AutoTranscribePlanner.RESULT_READY),
            AutoTranscribeRunEntry(nightKey, "f3", "c1", nowMs - 1000, nowMs - 500, AutoTranscribePlanner.RESULT_FAILED),
        )
        val afterCap = AutoTranscribePlanner.selectCandidates(
            feeds = feeds,
            defaults = ShowDefaults(autoTranscribe = true),
            feedPrefsByFeedId = emptyMap(),
            downloadedEpisodes = episodes,
            transcriptMetaByMediaId = emptyMap(),
            existingNightRuns = ledger,
            nowMs = nowMs,
            zone = ZoneOffset.UTC,
        )
        assertTrue(afterCap.selected.isEmpty())
    }

    @Test
    fun excludesCanceledAutoBlockedAndRespectsPreferenceInheritanceAndAfterMidnightNightKey() {
        val fDefaultOn = Feed(id = "f_inherit", url = "https://a/1", title = "Inherits Global")
        val fExplicitOff = Feed(id = "f_off", url = "https://a/2", title = "Explicit Off")
        val fExplicitOn = Feed(id = "f_on", url = "https://a/3", title = "Explicit On")

        val episodes = listOf(
            ep("f_inherit", "e_canceled", daysAgo = 1, durationMin = 30L),
            ep("f_inherit", "e_ok", daysAgo = 2, durationMin = 30L),
            ep("f_off", "e_blocked_pref", daysAgo = 1, durationMin = 30L),
            ep("f_on", "e_undownloaded", daysAgo = 1, durationMin = 30L, downloaded = false),
            ep("f_on", "e_ready", daysAgo = 2, durationMin = 30L),
        )
        val metas = mapOf(
            "f_inherit.e_canceled" to EpisodeTranscriptMeta(
                feedId = "f_inherit",
                epId = "e_canceled",
                source = TranscriptProvenance.ON_DEVICE,
                sourceKey = "manual_on_device",
                status = TranscriptStatus.CANCELLED,
                autoBlocked = true,
            ),
            "f_on.e_ready" to EpisodeTranscriptMeta(
                feedId = "f_on",
                epId = "e_ready",
                source = TranscriptProvenance.PUBLISHER,
                sourceKey = "https://a/t.vtt",
                status = TranscriptStatus.READY,
            ),
        )

        val plan = AutoTranscribePlanner.selectCandidates(
            feeds = listOf(fDefaultOn, fExplicitOff, fExplicitOn),
            defaults = ShowDefaults(autoTranscribe = true),
            feedPrefsByFeedId = mapOf(
                "f_off" to FeedPrefs("f_off", autoTranscribe = false),
                "f_on" to FeedPrefs("f_on", autoTranscribe = true),
            ),
            downloadedEpisodes = episodes,
            transcriptMetaByMediaId = metas,
            existingNightRuns = emptyList(),
            nowMs = nowMs,
            zone = ZoneOffset.UTC,
        )
        assertEquals(listOf("e_ok"), plan.selected.map { it.id })

        // Verify nightKey stays on evening's date even after midnight (02:30 next day)
        val eveningKey = AutoTranscribePlanner.nightKeyFor(
            ZonedDateTime.of(2026, 12, 21, 23, 15, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli(),
            ZoneOffset.UTC,
        )
        val afterMidnightKey = AutoTranscribePlanner.nightKeyFor(
            ZonedDateTime.of(2026, 12, 22, 2, 30, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli(),
            ZoneOffset.UTC,
        )
        assertEquals("2026-12-21", eveningKey)
        assertEquals(eveningKey, afterMidnightKey)
        assertTrue(AutoTranscribePlanner.isInOvernightWindow(
            ZonedDateTime.of(2026, 12, 22, 2, 30, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli(),
            ZoneOffset.UTC,
        ))
        assertFalse(AutoTranscribePlanner.isInOvernightWindow(
            ZonedDateTime.of(2026, 12, 22, 14, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli(),
            ZoneOffset.UTC,
        ))

        // Verify tomorrow's 22:00 calculation is always strictly in the future (even inside 22:00-07:00)
        val at2215 = ZonedDateTime.of(2026, 12, 21, 22, 15, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        assertEquals((23L * 60 + 45) * 60_000L, AutoTranscribePlanner.millisUntilTomorrowOvernightWindow(at2215, ZoneOffset.UTC))

        val at0230 = ZonedDateTime.of(2026, 12, 22, 2, 30, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        assertEquals((19L * 60 + 30) * 60_000L, AutoTranscribePlanner.millisUntilTomorrowOvernightWindow(at0230, ZoneOffset.UTC))

        val at1400 = ZonedDateTime.of(2026, 12, 22, 14, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        assertEquals(8L * 60 * 60_000L, AutoTranscribePlanner.millisUntilTomorrowOvernightWindow(at1400, ZoneOffset.UTC))
    }
}
