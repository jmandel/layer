package dev.mandel.layer.pods.model

import dev.mandel.layer.pods.sync.FeedPrefsRecord
import dev.mandel.layer.pods.sync.PrefsSyncMerge
import dev.mandel.layer.pods.sync.ShowDefaultsRecord
import dev.mandel.layer.pods.sync.ShowDefaultsTimestamps
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShowDefaultsAndPrefsTest {

    @Test
    fun sparseFeedPrefsResolvesAgainstShowDefaultsAndTracksCustomCount() {
        val defaults = ShowDefaults(
            autoRefresh = true,
            autoDownload = false,
            autoDownloadKeep = 3,
            autoDeletePolicy = AutoDeletePolicy.AFTER_24H,
            removeAds = true,
            playbackSpeed = 1.2f,
        )

        // All-null inherits every global default cleanly (0 custom)
        val inherited = FeedPrefs(feedId = "f1")
        assertEquals(0, inherited.customCount)
        val effInherited = inherited.resolve(defaults)
        assertTrue(effInherited.autoRefresh)
        assertFalse(effInherited.autoDownload)
        assertEquals(3, effInherited.keepCount)
        assertEquals(AutoDeletePolicy.AFTER_24H, effInherited.autoDeletePolicy)
        assertTrue(effInherited.removeAds)
        assertEquals(1.2f, effInherited.playbackSpeed, 0.001f)

        // Changing global defaults immediately updates inherited shows
        val newDefaults = defaults.copy(
            autoRefresh = false,
            autoDownload = true,
            autoDownloadKeep = 5,
            autoDeletePolicy = AutoDeletePolicy.IMMEDIATE,
            removeAds = false,
            playbackSpeed = 1.5f,
        )
        val effAfterGlobalChange = inherited.resolve(newDefaults)
        assertFalse(effAfterGlobalChange.autoRefresh)
        assertTrue(effAfterGlobalChange.autoDownload)
        assertEquals(5, effAfterGlobalChange.keepCount)
        assertEquals(AutoDeletePolicy.IMMEDIATE, effAfterGlobalChange.autoDeletePolicy)
        assertFalse(effAfterGlobalChange.removeAds)
        assertEquals(1.5f, effAfterGlobalChange.playbackSpeed, 0.001f)

        // Coupled autoDownload + keepCount counts as ONE override unit; Reading Rainbow style overrides preserved
        val custom = FeedPrefs(
            feedId = "rr",
            autoRefresh = false,
            autoDownload = true,
            keepCount = 4,
            autoDeletePolicy = AutoDeletePolicy.NEVER,
            playbackSpeed = 1.75f,
        )
        assertEquals(4, custom.customCount)
        assertTrue(custom.isAutoRefreshCustom)
        assertTrue(custom.isAutoDownloadCustom)
        assertTrue(custom.isAutoDeleteCustom)
        assertFalse(custom.isRemoveAdsCustom)
        assertTrue(custom.isPlaybackSpeedCustom)

        // Custom overrides stay intact when global defaults change, while inherited removeAds follows global!
        val effCustom = custom.resolve(newDefaults)
        assertFalse(effCustom.autoRefresh)
        assertTrue(effCustom.autoDownload)
        assertEquals(4, effCustom.keepCount)
        assertEquals(AutoDeletePolicy.NEVER, effCustom.autoDeletePolicy)
        assertFalse(effCustom.removeAds) // inherited from newDefaults
        assertEquals(1.75f, effCustom.playbackSpeed, 0.001f)

        // Per-field reset returns only that single setting to default
        val resetDelete = custom.copy(autoDeletePolicy = null)
        assertEquals(3, resetDelete.customCount)
        assertEquals(AutoDeletePolicy.IMMEDIATE, resetDelete.resolve(newDefaults).autoDeletePolicy)
        assertEquals(1.75f, resetDelete.resolve(newDefaults).playbackSpeed, 0.001f)
    }

    @Test
    fun playbackSpeedGlobalVsPerShowResolution() {
        val global12 = ShowDefaults(playbackSpeed = 1.2f)
        val showDefault = FeedPrefs(feedId = "showA")
        val showFast = FeedPrefs(feedId = "showB", playbackSpeed = 1.75f)

        assertEquals(1.2f, showDefault.resolve(global12).playbackSpeed, 0.001f)
        assertEquals(1.75f, showFast.resolve(global12).playbackSpeed, 0.001f)

        // Update global speed to 1.5x -> showA updates to 1.5x, showB stays 1.75x
        val global15 = global12.copy(playbackSpeed = 1.5f)
        assertEquals(1.5f, showDefault.resolve(global15).playbackSpeed, 0.001f)
        assertEquals(1.75f, showFast.resolve(global15).playbackSpeed, 0.001f)

        // Turning off "Only for showB" clears playbackSpeed to null -> inherits 1.5x
        val showBReset = showFast.copy(playbackSpeed = null)
        assertFalse(showBReset.isPlaybackSpeedCustom)
        assertEquals(1.5f, showBReset.resolve(global15).playbackSpeed, 0.001f)
    }

    @Test
    fun showDefaultsLayerSyncMergesPerFieldWithLwwTimestampsWithoutClobberingSiblings() {
        // Device A changed playbackSpeed to 1.5x at t=200; Device B changed removeAds to false at t=300
        val local = ShowDefaultsRecord(
            defaults = ShowDefaults(playbackSpeed = 1.5f, removeAds = true),
            timestamps = ShowDefaultsTimestamps(playbackSpeedUpdatedAt = 200L, removeAdsUpdatedAt = 100L),
        )
        val remoteJson = JSONObject()
            .put("id", "global")
            .put("playbackSpeed", 1.2)
            .put("playbackSpeedUpdatedAt", 100L)
            .put("removeAds", false)
            .put("removeAdsUpdatedAt", 300L)

        val outcome = PrefsSyncMerge.mergeShowDefaults(local = local, remoteJson = remoteJson)
        assertTrue(outcome.writeLocal)
        assertEquals(1.5f, outcome.merged.defaults.playbackSpeed, 0.001f)
        assertFalse(outcome.merged.defaults.removeAds)
        assertEquals(200L, outcome.merged.timestamps.playbackSpeedUpdatedAt)
        assertEquals(300L, outcome.merged.timestamps.removeAdsUpdatedAt)

        // Diff to Layer writes ONLY playbackSpeed (NOT removeAds!)
        val toLayer = outcome.toLayer
        assertNotNull(toLayer)
        assertTrue(toLayer!!.has("playbackSpeed"))
        assertFalse(toLayer.has("removeAds"))
        assertEquals(1.5, toLayer.getDouble("playbackSpeed"), 0.001)
    }

    @Test
    fun feedPrefsDiffWritesOnlyChangedFieldsAndExplicitNullForReset() {
        val before = FeedPrefs(
            feedId = "rr",
            autoRefresh = false,
            autoDeletePolicy = AutoDeletePolicy.NEVER,
            removeAds = false,
        )
        // Reset ONLY autoRefresh to null (inherit), leave autoDeletePolicy and removeAds untouched
        val after = before.copy(autoRefresh = null)
        val diff = PrefsSyncMerge.feedPrefsDiffJson(before, after, updatedAt = 5000L)
        assertNotNull(diff)
        assertEquals(PrefsSyncMerge.FEED_PREFS_SCHEMA_V2, diff!!.getInt("v"))
        assertTrue(diff.has("autoRefresh"))
        assertTrue(diff.isNull("autoRefresh"))
        // Sibling fields MUST NOT be emitted so offline peer edits are never clobbered
        assertFalse(diff.has("autoDeletePolicy"))
        assertFalse(diff.has("removeAds"))
        assertFalse(diff.has("autoDownload"))
        assertFalse(diff.has("playbackSpeed"))
    }

    @Test
    fun feedPrefsThreeWaySyncUpdatesExistingRowsAndPropagatesNullResets() {
        // Initial synced base on Device B: Reading Rainbow has autoRefresh=false, autoDeletePolicy=NEVER
        val base = FeedPrefs(
            feedId = "rr",
            autoRefresh = false,
            autoDeletePolicy = AutoDeletePolicy.NEVER,
        )
        // Device B locally changed playbackSpeed = 1.5x; meanwhile Device A reset autoRefresh = null and set removeAds = false
        val localB = FeedPrefsRecord(
            prefs = base.copy(playbackSpeed = 1.5f),
            updatedAt = 2000L,
        )
        val remoteJson = JSONObject()
            .put("v", 2)
            .put("feedId", "rr")
            .put("autoRefresh", JSONObject.NULL)
            .put("autoDeletePolicy", "never")
            .put("removeAds", false)
            .put("updatedAt", 2500L)
        val remoteRec = PrefsSyncMerge.jsonToFeedPrefsRecord("rr", remoteJson)
        assertNull(remoteRec.prefs.autoRefresh)
        assertEquals(AutoDeletePolicy.NEVER, remoteRec.prefs.autoDeletePolicy)
        assertEquals(false, remoteRec.prefs.removeAds)

        val outcome = PrefsSyncMerge.mergeFeedPrefs(
            feedId = "rr",
            local = localB,
            base = base,
            remote = remoteRec,
            remoteRawJson = remoteJson,
            first = false,
            now = 3000L,
        )
        // Existing row MUST be updated locally with remote's null reset + removeAds=false while keeping local playbackSpeed=1.5x!
        assertTrue(outcome.writeLocal)
        assertNull(outcome.merged.autoRefresh)
        assertEquals(AutoDeletePolicy.NEVER, outcome.merged.autoDeletePolicy)
        assertEquals(false, outcome.merged.removeAds)
        assertEquals(1.5f, outcome.merged.playbackSpeed!!, 0.001f)

        // Push back to Layer writes ONLY playbackSpeed (does not clobber remote autoRefresh/removeAds)
        val toLayer = outcome.toLayer
        assertNotNull(toLayer)
        assertTrue(toLayer!!.has("playbackSpeed"))
        assertFalse(toLayer.has("autoRefresh"))
        assertFalse(toLayer.has("removeAds"))
    }

    @Test
    fun legacyV1FeedPrefsLayerRecordUpgradesLosslesslyToSparseOverrides() {
        val legacyJson = JSONObject()
            .put("feedId", "rr")
            .put("autoDownload", false)
            .put("keepCount", 3)
            .put("autoDeletePolicy", "never")
            .put("removeAds", true)
            .put("userAgent", "auto")
            .put("pinnedExactWake", false)
            .put("autoRefresh", false)

        val parsed = PrefsSyncMerge.jsonToFeedPrefsRecord("rr", legacyJson).prefs
        assertEquals(false, parsed.autoRefresh)
        assertEquals(AutoDeletePolicy.NEVER, parsed.autoDeletePolicy)
        assertNull(parsed.autoDownload)
        assertNull(parsed.keepCount)
        assertNull(parsed.removeAds)
        assertNull(parsed.playbackSpeed)
        assertNull(parsed.autoTranscribe)
        assertEquals(2, parsed.customCount)
    }

    @Test
    fun autoTranscribeNullableOverrideSurvivesSyncAndTasteProfileResetTombstoneWins() {
        // Explicit false override survives even when global autoTranscribe = true
        val defaultsOn = ShowDefaults(autoTranscribe = true)
        val explicitOff = FeedPrefs(feedId = "f1", autoTranscribe = false)
        val inherited = FeedPrefs(feedId = "f2", autoTranscribe = null)
        assertFalse(explicitOff.resolve(defaultsOn).autoTranscribe)
        assertTrue(inherited.resolve(defaultsOn).autoTranscribe)
        assertEquals(1, explicitOff.customCount)

        // Reset tombstone on TasteProfile prevents older remote text from resurrecting deleted profile
        val localReset = TasteProfile(
            manualText = "",
            learnedText = "",
            updatedAt = 5000L,
            resetAt = 5000L,
            manualUpdatedAt = 5000L,
            learnedUpdatedAt = 5000L,
        )
        val staleRemote = JSONObject()
            .put("schema", 1)
            .put("manualText", "Old rule")
            .put("learnedText", "Old learned")
            .put("manualUpdatedAt", 3000L)
            .put("learnedUpdatedAt", 3000L)
            .put("resetAt", 0L)
        val merged = PrefsSyncMerge.mergeTasteProfile(localReset, staleRemote)
        assertEquals("", merged.merged.manualText)
        assertEquals("", merged.merged.learnedText)
        assertEquals(5000L, merged.merged.resetAt)
        assertNotNull(merged.toLayer)
    }
}
