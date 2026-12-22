package dev.mandel.layer.pods.sync

import dev.mandel.layer.pods.model.AutoDeletePolicy
import dev.mandel.layer.pods.model.FeedPrefs
import dev.mandel.layer.pods.model.ShowDefaults
import dev.mandel.layer.pods.model.TasteProfile
import dev.mandel.layer.pods.model.UserAgentMode
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

data class ShowDefaultsTimestamps(
    val autoRefreshUpdatedAt: Long = 0L,
    val autoDownloadUpdatedAt: Long = 0L,
    val autoDeletePolicyUpdatedAt: Long = 0L,
    val removeAdsUpdatedAt: Long = 0L,
    val playbackSpeedUpdatedAt: Long = 0L,
    val autoTranscribeUpdatedAt: Long = 0L,
)

data class ShowDefaultsRecord(
    val defaults: ShowDefaults = ShowDefaults.DEFAULT,
    val timestamps: ShowDefaultsTimestamps = ShowDefaultsTimestamps(),
)

data class FeedPrefsRecord(
    val prefs: FeedPrefs,
    val updatedAt: Long = 0L,
)

/**
 * Pure JVM serialization, diff-only JSON encoding, and per-field conflict resolution for:
 * - Global [ShowDefaults] (`pods.defaults/global`) using per-field LWW timestamps.
 * - Sparse per-show [FeedPrefs] (`pods.feedpref/<feedId>`) using 3-way merge with explicit
 *   JSON `null` tombstones for resetting overrides back to inherit, plus lossless v1 -> v2 upgrade.
 */
object PrefsSyncMerge {

    const val FEED_PREFS_SCHEMA_V2 = 2

    data class ShowDefaultsMergeOutcome(
        val merged: ShowDefaultsRecord,
        val writeLocal: Boolean,
        val toLayer: JSONObject?,
    )

    data class FeedPrefsMergeOutcome(
        val merged: FeedPrefs,
        val mergedUpdatedAt: Long,
        val writeLocal: Boolean,
        val toLayer: JSONObject?,
    )

    // -------------------------------------------------------------------------
    // Global ShowDefaults (`pods.defaults/global`)
    // -------------------------------------------------------------------------

    fun showDefaultsDiffJson(
        previous: ShowDefaults,
        next: ShowDefaults,
        timestamps: ShowDefaultsTimestamps,
    ): JSONObject? {
        val o = JSONObject()
        if (next.autoRefresh != previous.autoRefresh) {
            o.put("autoRefresh", next.autoRefresh)
            o.put("autoRefreshUpdatedAt", timestamps.autoRefreshUpdatedAt)
        }
        if (next.autoDownload != previous.autoDownload || next.autoDownloadKeep != previous.autoDownloadKeep) {
            o.put("autoDownload", next.autoDownload)
            o.put("autoDownloadKeep", next.autoDownloadKeep.coerceIn(1, 50))
            o.put("autoDownloadUpdatedAt", timestamps.autoDownloadUpdatedAt)
        }
        if (next.autoDeletePolicy != previous.autoDeletePolicy) {
            o.put("autoDeletePolicy", next.autoDeletePolicy.wire)
            o.put("autoDeletePolicyUpdatedAt", timestamps.autoDeletePolicyUpdatedAt)
        }
        if (next.removeAds != previous.removeAds) {
            o.put("removeAds", next.removeAds)
            o.put("removeAdsUpdatedAt", timestamps.removeAdsUpdatedAt)
        }
        if (abs(next.playbackSpeed - previous.playbackSpeed) >= 0.005f) {
            o.put("playbackSpeed", ShowDefaults.clampSpeed(next.playbackSpeed).toDouble())
            o.put("playbackSpeedUpdatedAt", timestamps.playbackSpeedUpdatedAt)
        }
        if (next.autoTranscribe != previous.autoTranscribe) {
            o.put("autoTranscribe", next.autoTranscribe)
            o.put("autoTranscribeUpdatedAt", timestamps.autoTranscribeUpdatedAt)
        }
        if (o.length() == 0) return null
        o.put("id", Keys.ID_GLOBAL_DEFAULTS)
        return o
    }

    fun mergeShowDefaults(
        local: ShowDefaultsRecord,
        remoteJson: JSONObject?,
    ): ShowDefaultsMergeOutcome {
        val r = remoteJson
        val toLayer = JSONObject()
        var writeLocal = false

        // 1. autoRefresh
        val hasRemoteRefresh = r != null && r.has("autoRefresh") && !r.isNull("autoRefresh")
        val remoteRefresh = if (hasRemoteRefresh) r.optBoolean("autoRefresh", ShowDefaults.DEFAULT_AUTO_REFRESH) else local.defaults.autoRefresh
        val remoteRefreshTs = if (hasRemoteRefresh) r.optLong("autoRefreshUpdatedAt", 0L) else 0L
        val localRefreshTs = local.timestamps.autoRefreshUpdatedAt
        val (mergedRefresh, mergedRefreshTs) = when {
            hasRemoteRefresh && (remoteRefreshTs > localRefreshTs || (remoteRefreshTs == localRefreshTs && localRefreshTs == 0L && remoteRefresh != local.defaults.autoRefresh)) -> {
                if (remoteRefresh != local.defaults.autoRefresh || remoteRefreshTs != localRefreshTs) writeLocal = true
                remoteRefresh to remoteRefreshTs
            }
            localRefreshTs > remoteRefreshTs || (!hasRemoteRefresh && localRefreshTs > 0L) -> {
                toLayer.put("autoRefresh", local.defaults.autoRefresh)
                toLayer.put("autoRefreshUpdatedAt", localRefreshTs)
                local.defaults.autoRefresh to localRefreshTs
            }
            else -> local.defaults.autoRefresh to localRefreshTs
        }

        // 2. autoDownload + autoDownloadKeep (coupled)
        val hasRemoteDl = r != null && r.has("autoDownload") && !r.isNull("autoDownload")
        val remoteDl = if (hasRemoteDl) r.optBoolean("autoDownload", ShowDefaults.DEFAULT_AUTO_DOWNLOAD) else local.defaults.autoDownload
        val remoteKeep = if (r != null && r.has("autoDownloadKeep") && !r.isNull("autoDownloadKeep")) {
            r.optInt("autoDownloadKeep", ShowDefaults.DEFAULT_AUTO_DOWNLOAD_KEEP).coerceIn(1, 50)
        } else {
            local.defaults.autoDownloadKeep
        }
        val remoteDlTs = if (hasRemoteDl) r.optLong("autoDownloadUpdatedAt", 0L) else 0L
        val localDlTs = local.timestamps.autoDownloadUpdatedAt
        val (mergedDl, mergedKeep, mergedDlTs) = when {
            hasRemoteDl && (
                remoteDlTs > localDlTs ||
                    (remoteDlTs == localDlTs && localDlTs == 0L && (remoteDl != local.defaults.autoDownload || remoteKeep != local.defaults.autoDownloadKeep))
                ) -> {
                if (remoteDl != local.defaults.autoDownload || remoteKeep != local.defaults.autoDownloadKeep || remoteDlTs != localDlTs) {
                    writeLocal = true
                }
                Triple(remoteDl, remoteKeep, remoteDlTs)
            }
            localDlTs > remoteDlTs || (!hasRemoteDl && localDlTs > 0L) -> {
                toLayer.put("autoDownload", local.defaults.autoDownload)
                toLayer.put("autoDownloadKeep", local.defaults.autoDownloadKeep.coerceIn(1, 50))
                toLayer.put("autoDownloadUpdatedAt", localDlTs)
                Triple(local.defaults.autoDownload, local.defaults.autoDownloadKeep, localDlTs)
            }
            else -> Triple(local.defaults.autoDownload, local.defaults.autoDownloadKeep, localDlTs)
        }

        // 3. autoDeletePolicy
        val hasRemoteDel = r != null && r.has("autoDeletePolicy") && !r.isNull("autoDeletePolicy")
        val remoteDel = if (hasRemoteDel) AutoDeletePolicy.fromWire(r.optString("autoDeletePolicy")) else local.defaults.autoDeletePolicy
        val remoteDelTs = if (hasRemoteDel) r.optLong("autoDeletePolicyUpdatedAt", 0L) else 0L
        val localDelTs = local.timestamps.autoDeletePolicyUpdatedAt
        val (mergedDel, mergedDelTs) = when {
            hasRemoteDel && (remoteDelTs > localDelTs || (remoteDelTs == localDelTs && localDelTs == 0L && remoteDel != local.defaults.autoDeletePolicy)) -> {
                if (remoteDel != local.defaults.autoDeletePolicy || remoteDelTs != localDelTs) writeLocal = true
                remoteDel to remoteDelTs
            }
            localDelTs > remoteDelTs || (!hasRemoteDel && localDelTs > 0L) -> {
                toLayer.put("autoDeletePolicy", local.defaults.autoDeletePolicy.wire)
                toLayer.put("autoDeletePolicyUpdatedAt", localDelTs)
                local.defaults.autoDeletePolicy to localDelTs
            }
            else -> local.defaults.autoDeletePolicy to localDelTs
        }

        // 4. removeAds
        val hasRemoteAds = r != null && r.has("removeAds") && !r.isNull("removeAds")
        val remoteAds = if (hasRemoteAds) r.optBoolean("removeAds", ShowDefaults.DEFAULT_REMOVE_ADS) else local.defaults.removeAds
        val remoteAdsTs = if (hasRemoteAds) r.optLong("removeAdsUpdatedAt", 0L) else 0L
        val localAdsTs = local.timestamps.removeAdsUpdatedAt
        val (mergedAds, mergedAdsTs) = when {
            hasRemoteAds && (remoteAdsTs > localAdsTs || (remoteAdsTs == localAdsTs && localAdsTs == 0L && remoteAds != local.defaults.removeAds)) -> {
                if (remoteAds != local.defaults.removeAds || remoteAdsTs != localAdsTs) writeLocal = true
                remoteAds to remoteAdsTs
            }
            localAdsTs > remoteAdsTs || (!hasRemoteAds && localAdsTs > 0L) -> {
                toLayer.put("removeAds", local.defaults.removeAds)
                toLayer.put("removeAdsUpdatedAt", localAdsTs)
                local.defaults.removeAds to localAdsTs
            }
            else -> local.defaults.removeAds to localAdsTs
        }

        // 5. playbackSpeed
        val hasRemoteSpeed = r != null && r.has("playbackSpeed") && !r.isNull("playbackSpeed")
        val remoteSpeed = if (hasRemoteSpeed) {
            ShowDefaults.clampSpeed(r.optDouble("playbackSpeed", ShowDefaults.DEFAULT_PLAYBACK_SPEED.toDouble()).toFloat())
        } else {
            local.defaults.playbackSpeed
        }
        val remoteSpeedTs = if (hasRemoteSpeed) r.optLong("playbackSpeedUpdatedAt", 0L) else 0L
        val localSpeedTs = local.timestamps.playbackSpeedUpdatedAt
        val (mergedSpeed, mergedSpeedTs) = when {
            hasRemoteSpeed && (
                remoteSpeedTs > localSpeedTs ||
                    (remoteSpeedTs == localSpeedTs && localSpeedTs == 0L && abs(remoteSpeed - local.defaults.playbackSpeed) >= 0.005f)
                ) -> {
                if (abs(remoteSpeed - local.defaults.playbackSpeed) >= 0.005f || remoteSpeedTs != localSpeedTs) {
                    writeLocal = true
                }
                remoteSpeed to remoteSpeedTs
            }
            localSpeedTs > remoteSpeedTs || (!hasRemoteSpeed && localSpeedTs > 0L) -> {
                toLayer.put("playbackSpeed", ShowDefaults.clampSpeed(local.defaults.playbackSpeed).toDouble())
                toLayer.put("playbackSpeedUpdatedAt", localSpeedTs)
                local.defaults.playbackSpeed to localSpeedTs
            }
            else -> local.defaults.playbackSpeed to localSpeedTs
        }

        // 6. autoTranscribe
        val hasRemoteTranscribe = r != null && r.has("autoTranscribe") && !r.isNull("autoTranscribe")
        val remoteTranscribe = if (hasRemoteTranscribe) {
            r.optBoolean("autoTranscribe", ShowDefaults.DEFAULT_AUTO_TRANSCRIBE)
        } else {
            local.defaults.autoTranscribe
        }
        val remoteTranscribeTs = if (hasRemoteTranscribe) r.optLong("autoTranscribeUpdatedAt", 0L) else 0L
        val localTranscribeTs = local.timestamps.autoTranscribeUpdatedAt
        val (mergedTranscribe, mergedTranscribeTs) = when {
            hasRemoteTranscribe && (
                remoteTranscribeTs > localTranscribeTs ||
                    (remoteTranscribeTs == localTranscribeTs && localTranscribeTs == 0L && remoteTranscribe != local.defaults.autoTranscribe)
                ) -> {
                if (remoteTranscribe != local.defaults.autoTranscribe || remoteTranscribeTs != localTranscribeTs) {
                    writeLocal = true
                }
                remoteTranscribe to remoteTranscribeTs
            }
            localTranscribeTs > remoteTranscribeTs || (!hasRemoteTranscribe && localTranscribeTs > 0L) -> {
                toLayer.put("autoTranscribe", local.defaults.autoTranscribe)
                toLayer.put("autoTranscribeUpdatedAt", localTranscribeTs)
                local.defaults.autoTranscribe to localTranscribeTs
            }
            else -> local.defaults.autoTranscribe to localTranscribeTs
        }

        val merged = ShowDefaultsRecord(
            defaults = ShowDefaults(
                autoRefresh = mergedRefresh,
                autoDownload = mergedDl,
                autoDownloadKeep = mergedKeep,
                autoDeletePolicy = mergedDel,
                removeAds = mergedAds,
                playbackSpeed = mergedSpeed,
                autoTranscribe = mergedTranscribe,
            ),
            timestamps = ShowDefaultsTimestamps(
                autoRefreshUpdatedAt = mergedRefreshTs,
                autoDownloadUpdatedAt = mergedDlTs,
                autoDeletePolicyUpdatedAt = mergedDelTs,
                removeAdsUpdatedAt = mergedAdsTs,
                playbackSpeedUpdatedAt = mergedSpeedTs,
                autoTranscribeUpdatedAt = mergedTranscribeTs,
            ),
        )
        val outLayer = if (toLayer.length() > 0) toLayer.put("id", Keys.ID_GLOBAL_DEFAULTS) else null
        return ShowDefaultsMergeOutcome(merged = merged, writeLocal = writeLocal, toLayer = outLayer)
    }

    // -------------------------------------------------------------------------
    // Sparse FeedPrefs (`pods.feedpref/<feedId>`)
    // -------------------------------------------------------------------------

    fun feedPrefsToJson(p: FeedPrefs, updatedAt: Long = 0L): JSONObject = JSONObject().apply {
        put("v", FEED_PREFS_SCHEMA_V2)
        put("feedId", p.feedId)
        put("autoRefresh", p.autoRefresh ?: JSONObject.NULL)
        put("autoDownload", p.autoDownload ?: JSONObject.NULL)
        put("keepCount", p.keepCount?.coerceIn(1, 50) ?: JSONObject.NULL)
        put("autoDeletePolicy", p.autoDeletePolicy?.wire ?: JSONObject.NULL)
        put("removeAds", p.removeAds ?: JSONObject.NULL)
        put("playbackSpeed", p.playbackSpeed?.let { ShowDefaults.clampSpeed(it).toDouble() } ?: JSONObject.NULL)
        put("autoTranscribe", p.autoTranscribe ?: JSONObject.NULL)
        put("userAgent", p.userAgent.wire)
        put("pinnedExactWake", p.pinnedExactWake)
        if (updatedAt > 0L) put("updatedAt", updatedAt)
    }

    /**
     * Produces a minimal per-field diff JSON object containing ONLY fields that changed between
     * [previous] and [next] (writing `JSONObject.NULL` when a custom override is reset to inherit).
     * Never touches sibling fields so concurrent cross-device edits never clobber each other.
     */
    fun feedPrefsDiffJson(
        previous: FeedPrefs,
        next: FeedPrefs,
        updatedAt: Long = System.currentTimeMillis(),
    ): JSONObject? {
        val o = JSONObject()
        if (next.autoRefresh != previous.autoRefresh) {
            o.put("autoRefresh", next.autoRefresh ?: JSONObject.NULL)
        }
        if (next.autoDownload != previous.autoDownload || next.keepCount != previous.keepCount) {
            o.put("autoDownload", next.autoDownload ?: JSONObject.NULL)
            o.put("keepCount", next.keepCount?.coerceIn(1, 50) ?: JSONObject.NULL)
        }
        if (next.autoDeletePolicy != previous.autoDeletePolicy) {
            o.put("autoDeletePolicy", next.autoDeletePolicy?.wire ?: JSONObject.NULL)
        }
        if (next.removeAds != previous.removeAds) {
            o.put("removeAds", next.removeAds ?: JSONObject.NULL)
        }
        if (!speedsEqual(next.playbackSpeed, previous.playbackSpeed)) {
            o.put("playbackSpeed", next.playbackSpeed?.let { ShowDefaults.clampSpeed(it).toDouble() } ?: JSONObject.NULL)
        }
        if (next.autoTranscribe != previous.autoTranscribe) {
            o.put("autoTranscribe", next.autoTranscribe ?: JSONObject.NULL)
        }
        if (next.userAgent != previous.userAgent) {
            o.put("userAgent", next.userAgent.wire)
        }
        if (next.pinnedExactWake != previous.pinnedExactWake) {
            o.put("pinnedExactWake", next.pinnedExactWake)
        }
        if (o.length() == 0) return null
        o.put("v", FEED_PREFS_SCHEMA_V2)
        o.put("feedId", next.feedId)
        o.put("updatedAt", updatedAt)
        return o
    }

    /**
     * Parses a remote `pods.feedpref/<feedId>` JSON record.
     * - Schema `v >= 2`: sparse format where absent or JSON `null` fields inherit global defaults.
     * - Legacy schema `v < 2`: losslessly strips hardcoded v1 defaults so untouched columns inherit
     *   while customized values (e.g. `autoRefresh = false`, `autoDeletePolicy = "never"`) remain overrides.
     */
    fun jsonToFeedPrefsRecord(feedId: String, o: JSONObject): FeedPrefsRecord {
        val version = o.optInt("v", 1)
        val updatedAt = o.optLong("updatedAt", 0L)
        val prefs = if (version >= FEED_PREFS_SCHEMA_V2) {
            val autoDl = if (o.has("autoDownload") && !o.isNull("autoDownload")) o.optBoolean("autoDownload") else null
            val keep = if (o.has("keepCount") && !o.isNull("keepCount")) o.optInt("keepCount", 3).coerceIn(1, 50) else null
            FeedPrefs(
                feedId = feedId,
                autoDownload = autoDl,
                keepCount = if (autoDl != null || keep != null) keep else null,
                autoDeletePolicy = if (o.has("autoDeletePolicy") && !o.isNull("autoDeletePolicy")) {
                    AutoDeletePolicy.fromWire(o.optString("autoDeletePolicy"))
                } else null,
                removeAds = if (o.has("removeAds") && !o.isNull("removeAds")) o.optBoolean("removeAds") else null,
                userAgent = if (o.has("userAgent") && !o.isNull("userAgent")) {
                    UserAgentMode.fromWire(o.optString("userAgent"))
                } else UserAgentMode.AUTO,
                pinnedExactWake = if (o.has("pinnedExactWake") && !o.isNull("pinnedExactWake")) {
                    o.optBoolean("pinnedExactWake", false)
                } else false,
                autoRefresh = if (o.has("autoRefresh") && !o.isNull("autoRefresh")) o.optBoolean("autoRefresh") else null,
                playbackSpeed = if (o.has("playbackSpeed") && !o.isNull("playbackSpeed")) {
                    ShowDefaults.clampSpeed(o.optDouble("playbackSpeed", ShowDefaults.DEFAULT_PLAYBACK_SPEED.toDouble()).toFloat())
                } else null,
                autoTranscribe = if (o.has("autoTranscribe") && !o.isNull("autoTranscribe")) o.optBoolean("autoTranscribe") else null,
            )
        } else {
            val autoDlRaw = o.optBoolean("autoDownload", false)
            val keepRaw = o.optInt("keepCount", 3).coerceIn(1, 50)
            val delWire = if (o.has("autoDeletePolicy") && !o.isNull("autoDeletePolicy")) o.optString("autoDeletePolicy") else ""
            val removeAdsRaw = if (o.has("removeAds") && !o.isNull("removeAds")) o.optBoolean("removeAds", true) else true
            val autoRefreshRaw = if (o.has("autoRefresh") && !o.isNull("autoRefresh")) o.optBoolean("autoRefresh", true) else true
            FeedPrefs(
                feedId = feedId,
                autoDownload = if (autoDlRaw) true else null,
                keepCount = if (autoDlRaw) keepRaw else null,
                autoDeletePolicy = if (delWire.isNotBlank() && delWire != AutoDeletePolicy.AFTER_24H.wire) {
                    AutoDeletePolicy.fromWire(delWire)
                } else null,
                removeAds = if (!removeAdsRaw) false else null,
                userAgent = UserAgentMode.fromWire(o.optString("userAgent")),
                pinnedExactWake = o.optBoolean("pinnedExactWake", false),
                autoRefresh = if (!autoRefreshRaw) false else null,
                playbackSpeed = null,
            )
        }
        return FeedPrefsRecord(prefs = prefs, updatedAt = updatedAt)
    }

    fun mergeFeedPrefs(
        feedId: String,
        local: FeedPrefsRecord?,
        base: FeedPrefs?,
        remote: FeedPrefsRecord?,
        remoteRawJson: JSONObject?,
        first: Boolean,
        now: Long = System.currentTimeMillis(),
    ): FeedPrefsMergeOutcome {
        val empty = FeedPrefs(feedId = feedId)
        val l = local?.prefs ?: empty
        val b = base ?: empty
        val r = remote?.prefs
        val localTs = local?.updatedAt ?: 0L
        val remoteTs = remote?.updatedAt ?: 0L
        val remoteNewer = remoteTs > localTs
        val isV2Remote = (remoteRawJson?.optInt("v", 1) ?: 1) >= FEED_PREFS_SCHEMA_V2

        fun <T> mergeNullable(lv: T?, bv: T?, rv: T?, key: String): T? {
            if (r == null) return lv
            if (first) {
                if (lv == rv) return lv
                if (lv == null && rv != null) return rv
                if (lv != null && rv == null) {
                    val explicitNull = isV2Remote && remoteRawJson?.has(key) == true && remoteRawJson.isNull(key)
                    return if (explicitNull && remoteNewer) null else lv
                }
                return if (remoteNewer) rv else lv
            }
            val lChanged = lv != bv
            val rChanged = rv != bv
            return when {
                lChanged && !rChanged -> lv
                !lChanged && rChanged -> rv
                lChanged && rChanged -> if (remoteNewer) rv else lv
                else -> lv
            }
        }

        fun <T> mergeNonNull(lv: T, bv: T, rv: T?, defaultVal: T): T {
            if (r == null || rv == null) return lv
            if (first) {
                if (lv == rv) return lv
                if (lv == defaultVal && rv != defaultVal) return rv
                if (lv != defaultVal && rv == defaultVal) return lv
                return if (remoteNewer) rv else lv
            }
            val lChanged = lv != bv
            val rChanged = rv != bv
            return when {
                lChanged && !rChanged -> lv
                !lChanged && rChanged -> rv
                lChanged && rChanged -> if (remoteNewer) rv else lv
                else -> lv
            }
        }

        val mergedRefresh = mergeNullable(l.autoRefresh, b.autoRefresh, r?.autoRefresh, "autoRefresh")
        val mergedDlPair = mergeNullable(
            lv = if (l.isAutoDownloadCustom) (l.autoDownload to l.keepCount) else null,
            bv = if (b.isAutoDownloadCustom) (b.autoDownload to b.keepCount) else null,
            rv = if (r?.isAutoDownloadCustom == true) (r.autoDownload to r.keepCount) else null,
            key = "autoDownload",
        )
        val mergedDelete = mergeNullable(l.autoDeletePolicy, b.autoDeletePolicy, r?.autoDeletePolicy, "autoDeletePolicy")
        val mergedAds = mergeNullable(l.removeAds, b.removeAds, r?.removeAds, "removeAds")
        val mergedSpeed = mergeNullable(
            lv = l.playbackSpeed?.let(ShowDefaults::clampSpeed),
            bv = b.playbackSpeed?.let(ShowDefaults::clampSpeed),
            rv = r?.playbackSpeed?.let(ShowDefaults::clampSpeed),
            key = "playbackSpeed",
        )
        val mergedTranscribe = mergeNullable(l.autoTranscribe, b.autoTranscribe, r?.autoTranscribe, "autoTranscribe")
        val mergedUa = mergeNonNull(l.userAgent, b.userAgent, r?.userAgent, UserAgentMode.AUTO)
        val mergedWake = mergeNonNull(l.pinnedExactWake, b.pinnedExactWake, r?.pinnedExactWake, false)

        val merged = FeedPrefs(
            feedId = feedId,
            autoDownload = mergedDlPair?.first,
            keepCount = mergedDlPair?.second,
            autoDeletePolicy = mergedDelete,
            removeAds = mergedAds,
            userAgent = mergedUa,
            pinnedExactWake = mergedWake,
            autoRefresh = mergedRefresh,
            playbackSpeed = mergedSpeed,
            autoTranscribe = mergedTranscribe,
        )

        val mergedTs = maxOf(localTs, remoteTs).let { if (it > 0L) it else now }
        val hasAnyCustomOrSpecial = merged.customCount > 0 || merged.userAgent != UserAgentMode.AUTO || merged.pinnedExactWake
        val writeLocal = if (local == null) hasAnyCustomOrSpecial else merged != local.prefs

        // Build minimal diff to Layer: only fields where merged differs from remote
        val toLayer: JSONObject? = if (r == null) {
            if (hasAnyCustomOrSpecial) feedPrefsDiffJson(empty, merged, updatedAt = mergedTs) else null
        } else {
            feedPrefsDiffJson(r, merged, updatedAt = mergedTs)
        }

        return FeedPrefsMergeOutcome(
            merged = merged,
            mergedUpdatedAt = mergedTs,
            writeLocal = writeLocal,
            toLayer = toLayer,
        )
    }

    private fun speedsEqual(a: Float?, b: Float?): Boolean = when {
        a == null && b == null -> true
        a == null || b == null -> false
        else -> abs(a - b) < 0.005f
    }

    // -------------------------------------------------------------------------
    // Taste Profile (`pods.taste/profile`) — Per-section LWW + resetAt tombstone
    // -------------------------------------------------------------------------

    data class TasteProfileMergeOutcome(
        val merged: TasteProfile,
        val writeLocal: Boolean,
        val toLayer: JSONObject?,
    )

    fun tasteProfileToJson(p: TasteProfile): JSONObject = JSONObject().apply {
        put("schema", 1)
        put("manualText", p.manualText)
        put("learnedText", p.learnedText)
        put("manualUpdatedAt", p.manualUpdatedAt)
        put("learnedUpdatedAt", p.learnedUpdatedAt)
        if (!p.learnedFromRevision.isNullOrBlank()) put("learnedFromRevision", p.learnedFromRevision)
        put("resetAt", p.resetAt)
    }

    fun jsonToTasteProfile(o: JSONObject): TasteProfile {
        val manual = o.optString("manualText", "")
        val learned = o.optString("learnedText", "")
        val manualTs = o.optLong("manualUpdatedAt", 0L).coerceAtLeast(0L)
        val learnedTs = o.optLong("learnedUpdatedAt", 0L).coerceAtLeast(0L)
        val resetAt = o.optLong("resetAt", 0L).coerceAtLeast(0L)
        val fromRev = o.optString("learnedFromRevision", "").takeIf { it.isNotBlank() }
        return TasteProfile(
            manualText = manual,
            learnedText = learned,
            updatedAt = maxOf(manualTs, learnedTs, resetAt),
            revision = dev.mandel.layer.pods.db.TasteRepository.computeRevision(manual, learned),
            resetAt = resetAt,
            manualUpdatedAt = manualTs,
            learnedUpdatedAt = learnedTs,
            learnedFromRevision = fromRev,
        )
    }

    fun mergeTasteProfile(local: TasteProfile, remoteJson: JSONObject?): TasteProfileMergeOutcome {
        if (remoteJson == null) {
            val hasLocal = !local.isEmpty || local.resetAt > 0L || local.manualUpdatedAt > 0L || local.learnedUpdatedAt > 0L
            return TasteProfileMergeOutcome(
                merged = local,
                writeLocal = false,
                toLayer = if (hasLocal) tasteProfileToJson(local) else null,
            )
        }
        val r = jsonToTasteProfile(remoteJson)
        val effectiveReset = maxOf(local.resetAt, r.resetAt)

        // Apply reset tombstone: any section timestamp strictly older than effectiveReset is wiped.
        val locManualEff = if (local.manualUpdatedAt < effectiveReset) "" else local.manualText
        val locManualTs = if (local.manualUpdatedAt < effectiveReset) effectiveReset else local.manualUpdatedAt
        val remManualEff = if (r.manualUpdatedAt < effectiveReset) "" else r.manualText
        val remManualTs = if (r.manualUpdatedAt < effectiveReset) effectiveReset else r.manualUpdatedAt

        val locLearnedEff = if (local.learnedUpdatedAt < effectiveReset) "" else local.learnedText
        val locLearnedTs = if (local.learnedUpdatedAt < effectiveReset) effectiveReset else local.learnedUpdatedAt
        val remLearnedEff = if (r.learnedUpdatedAt < effectiveReset) "" else r.learnedText
        val remLearnedTs = if (r.learnedUpdatedAt < effectiveReset) effectiveReset else r.learnedUpdatedAt

        val (mergedManual, mergedManualTs) = when {
            remManualTs > locManualTs -> remManualEff to remManualTs
            locManualTs > remManualTs -> locManualEff to locManualTs
            remManualEff.length > locManualEff.length -> remManualEff to remManualTs
            else -> locManualEff to locManualTs
        }
        val (mergedLearned, mergedLearnedTs, mergedFromRev) = when {
            remLearnedTs > locLearnedTs -> Triple(remLearnedEff, remLearnedTs, r.learnedFromRevision)
            locLearnedTs > remLearnedTs -> Triple(locLearnedEff, locLearnedTs, local.learnedFromRevision)
            remLearnedEff.length > locLearnedEff.length -> Triple(remLearnedEff, remLearnedTs, r.learnedFromRevision)
            else -> Triple(locLearnedEff, locLearnedTs, local.learnedFromRevision)
        }

        val (boundedManual, boundedLearned) = dev.mandel.layer.pods.db.TasteRepository.enforceSizeBudget(
            mergedManual,
            mergedLearned,
        )
        val merged = TasteProfile(
            manualText = boundedManual,
            learnedText = boundedLearned,
            updatedAt = maxOf(mergedManualTs, mergedLearnedTs, effectiveReset),
            revision = dev.mandel.layer.pods.db.TasteRepository.computeRevision(boundedManual, boundedLearned),
            resetAt = effectiveReset,
            manualUpdatedAt = mergedManualTs,
            learnedUpdatedAt = mergedLearnedTs,
            learnedFromRevision = mergedFromRev,
        )

        val writeLocal = merged.manualText != local.manualText ||
            merged.learnedText != local.learnedText ||
            merged.resetAt != local.resetAt ||
            merged.manualUpdatedAt != local.manualUpdatedAt ||
            merged.learnedUpdatedAt != local.learnedUpdatedAt

        val pushRemote = merged.manualText != r.manualText ||
            merged.learnedText != r.learnedText ||
            merged.resetAt != r.resetAt ||
            merged.manualUpdatedAt != r.manualUpdatedAt ||
            merged.learnedUpdatedAt != r.learnedUpdatedAt

        return TasteProfileMergeOutcome(
            merged = merged,
            writeLocal = writeLocal,
            toLayer = if (pushRemote) tasteProfileToJson(merged) else null,
        )
    }
}

/**
 * Persists the per-feed sparse [FeedPrefs] 3-way merge base in `files/layer/pods.feedpref.v2.json`
 * (preserving `null` inherit fields and `Float` playback speeds accurately).
 */
class FeedPrefsBaseStore(private val dir: File) {
    private fun file() = File(dir, "${Keys.COLL_FEEDPREF}.v2.json")

    fun load(): Map<String, FeedPrefs>? {
        val f = file()
        if (!f.exists()) return null
        return runCatching {
            val root = JSONObject(f.readText())
            val out = mutableMapOf<String, FeedPrefs>()
            for (feedId in root.keys()) {
                val obj = root.optJSONObject(feedId) ?: continue
                out[feedId] = PrefsSyncMerge.jsonToFeedPrefsRecord(feedId, obj).prefs
            }
            out
        }.getOrNull()
    }

    fun save(recs: Map<String, FeedPrefs>, old: Map<String, FeedPrefs>?) {
        if (recs == old) return
        dir.mkdirs()
        val o = JSONObject()
        for ((id, prefs) in recs) {
            o.put(id, PrefsSyncMerge.feedPrefsToJson(prefs))
        }
        val tmp = File(dir, "${Keys.COLL_FEEDPREF}.v2.json.tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(file())) {
            file().writeText(o.toString())
            tmp.delete()
        }
    }

    fun patchSingle(prefs: FeedPrefs) {
        val cur = load()?.toMutableMap() ?: mutableMapOf()
        val old = cur.toMap()
        cur[prefs.feedId] = prefs
        save(cur, old)
    }
}
