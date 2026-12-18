package dev.mandel.layer

import androidx.compose.runtime.Immutable
import dev.mandel.layer.remote.DoorSnapshot
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

sealed interface HomePhase {
    data object Loading : HomePhase
    data class NeedsDevice(val defaultName: String) : HomePhase
    data class NeedsJoin(val deviceId: String, val addCommand: String) : HomePhase
    data class AwaitingApproval(val deviceId: String, val addCommand: String, val errorSummary: String?) : HomePhase
    data object Ready : HomePhase
    data class Broken(val summary: String, val detail: String?) : HomePhase
}

@Immutable
data class SyncUi(
    val syncing: Boolean = false,
    val lastSyncAt: Long = 0L,
    val lastOkAt: Long = 0L,
    val lastSyncRaw: String = "",
    val errorSummary: String? = null,
    val pendingChanges: Int = 0,
    val rejectedSegments: Int = 0,
    val btSyncing: Boolean = false,
    val lastBtAt: Long = 0L,
    val lastBtSummary: String? = null,
)

@Immutable
data class WaitingUi(
    val key: String,
    val title: String,
    val detail: String? = null,
    val monoDetail: Boolean = false,
    val actionLabel: String? = null,
    val kind: Kind,
) {
    sealed interface Kind {
        data class DeviceApproval(val item: Waiting.Device) : Kind
        data class SelfAwaitingApproval(val item: Waiting.Device) : Kind
        data class AppAccessRequest(val principal: String, val prefix: String) : Kind
        data object SyncRetry : Kind
    }
}

@Immutable
data class DeviceUi(
    val name: String,
    val isMe: Boolean,
)

@Immutable
data class TestRecordUi(
    val id: String,
    val atMs: Long,
    val model: String,
)

@Immutable
data class JoinRequest(
    val pinned: String,
    val peers: String,
    val peerHosts: List<String>,
    val replacingExisting: Boolean,
)

@Immutable
data class HomeState(
    val phase: HomePhase = HomePhase.Loading,
    val deviceName: String = "",
    val deviceId: String = "",
    val rosterVersion: Int = 0,
    val addCommand: String = "",
    val sync: SyncUi = SyncUi(),
    val waiting: List<WaitingUi> = emptyList(),
    val devices: List<DeviceUi> = emptyList(),
    val accessAppCount: Int? = null,
    val accessRequestCount: Int = 0,
    val door: DoorSnapshot = DoorSnapshot(),
    val testRecords: List<TestRecordUi> = emptyList(),
    val pendingJoin: JoinRequest? = null,
    val notice: String? = null,
    val noticeIsError: Boolean = false,
)

/**
 * Pure mapping from Layer node/sync/access snapshots to [HomeState],
 * plus plain-English error humanization and `layer://join` parsing.
 */
object HomeModel {
    fun humanizeSyncError(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim().removePrefix("error:").trim()
        if (cleaned.isEmpty()) return null
        val lower = cleaned.lowercase()
        return when {
            lower.contains("no such host") ||
                lower.contains("network is unreachable") ||
                lower.contains("no route to host") ||
                lower.contains("eai_nodata") ||
                lower.contains("unable to resolve host") ||
                lower.contains("offline") ->
                "This phone appears offline. Sync will resume when back online."
            lower.contains("connection refused") ||
                lower.contains("i/o timeout") ||
                lower.contains("context deadline exceeded") ||
                lower.contains("timed out") ||
                lower.contains("eof") ->
                "Couldn't reach woodear right now. Check Tailscale or Wi-Fi and try again."
            lower.contains("not in roster") ||
                lower.contains("unknown device") ||
                lower.contains("unauthorized") ||
                lower.contains("forbidden") ||
                lower.contains("403") ->
                "Waiting for woodear to add this phone to the roster."
            lower.contains("tls") || lower.contains("x509") || lower.contains("certificate") ->
                "Secure connection to woodear couldn't be verified."
            lower.contains("keystore") || lower.contains("aeadbadtag") || lower.contains("unwrap") ->
                "This phone's Layer key couldn't be unlocked."
            else -> "Sync with woodear didn't finish. Try again in a moment."
        }
    }

    fun humanizeBtResult(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val lower = trimmed.lowercase()
        if (!lower.startsWith("error:")) return trimmed
        val body = trimmed.removePrefix("error:").trim().lowercase()
        return when {
            body.contains("permission") || body.contains("securityexception") ->
                "Bluetooth permission is required to sync with another phone."
            body.contains("disabled") || body.contains("not enabled") || body.contains("off") ->
                "Turn on Bluetooth first, then try again."
            body.contains("no paired") || body.contains("no bonded") ->
                "Pair the two phones in Android Bluetooth settings first."
            body.contains("timeout") || body.contains("timed out") ->
                "No other phone answered in time. Tap Bluetooth sync on both phones together."
            else -> "Bluetooth sync didn't finish. Try again with both phones nearby."
        }
    }

    fun parseJoinLink(raw: String, alreadyJoined: Boolean): Result<JoinRequest> {
        val text = raw.trim()
        val uri = runCatching { URI(text) }.getOrElse {
            return Result.failure(IllegalArgumentException("That doesn't look like a valid layer://join link."))
        }
        if (uri.scheme != "layer" || uri.host != "join") {
            return Result.failure(IllegalArgumentException("Expected a layer://join link from `layer invite`."))
        }
        val params = parseQuery(uri.rawQuery.orEmpty())
        val pinned = params["pinned"].orEmpty().trim()
        val peers = params["peers"].orEmpty().trim()
        if (pinned.isEmpty() || peers.isEmpty()) {
            return Result.failure(IllegalArgumentException("This join link is missing its pinned key or peer address."))
        }
        val hosts = peers.split(',').mapNotNull { entry ->
            val trimmed = entry.trim()
            if (trimmed.isEmpty()) null else runCatching { URI(trimmed).host ?: trimmed }.getOrDefault(trimmed)
        }.distinct()
        return Result.success(
            JoinRequest(
                pinned = pinned,
                peers = peers,
                peerHosts = hosts,
                replacingExisting = alreadyJoined,
            ),
        )
    }

    private fun parseQuery(rawQuery: String): Map<String, String> {
        if (rawQuery.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) pair.substring(0, eq) else pair
            val value = if (eq >= 0) pair.substring(eq + 1) else ""
            out[urlDecode(key)] = urlDecode(value)
        }
        return out
    }

    private fun urlDecode(s: String): String =
        runCatching { URLDecoder.decode(s, StandardCharsets.UTF_8.name()) }.getOrDefault(s)

    fun parseDevices(statusJson: JSONObject?): List<DeviceUi> {
        val devs = statusJson?.optJSONArray("devices") ?: return emptyList()
        return (0 until devs.length()).mapNotNull { i ->
            val d = devs.optJSONObject(i) ?: return@mapNotNull null
            DeviceUi(
                name = d.optString("name").ifBlank { "Unnamed device" },
                isMe = d.optBoolean("me", false),
            )
        }
    }

    fun mapWaiting(items: List<Waiting.Item>, nowMs: Long, formatAgo: (Long, Long) -> String): List<WaitingUi> =
        items.mapIndexed { idx, w ->
            when (w) {
                is Waiting.Device -> if (w.isThisPhone) {
                    WaitingUi(
                        key = "self:${w.request.member.id}:${w.app}:$idx",
                        title = "Waiting for another device to approve this phone for ${w.app}",
                        detail = w.code,
                        monoDetail = true,
                        actionLabel = null,
                        kind = WaitingUi.Kind.SelfAwaitingApproval(w),
                    )
                } else {
                    WaitingUi(
                        key = "dev:${w.request.member.id}:${w.app}:$idx",
                        title = "${w.request.member.name} (${w.request.member.kind}) asks to open ${w.app}",
                        detail = w.code,
                        monoDetail = true,
                        actionLabel = "Review",
                        kind = WaitingUi.Kind.DeviceApproval(w),
                    )
                }
                is Waiting.AppAccess -> WaitingUi(
                    key = "app:${w.principal}:${w.prefix}:$idx",
                    title = "${w.app} asks to ${if (w.write) "change" else "read"} ${w.prefix}",
                    detail = null,
                    monoDetail = false,
                    actionLabel = "Review",
                    kind = WaitingUi.Kind.AppAccessRequest(w.principal, w.prefix),
                )
                is Waiting.SyncFailing -> WaitingUi(
                    key = "sync:failing",
                    title = "Sync with woodear has failed since ${formatAgo(nowMs, w.lastOkAt)}",
                    detail = humanizeSyncError(w.error),
                    monoDetail = false,
                    actionLabel = "Retry",
                    kind = WaitingUi.Kind.SyncRetry,
                )
            }
        }
}
