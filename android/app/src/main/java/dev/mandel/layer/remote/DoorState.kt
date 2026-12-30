package dev.mandel.layer.remote

/**
 * Pure, immutable state model and transitions for the Layer Remote Agent Door.
 * Strictly decoupled from Android framework / Compose so all expiry, backoff,
 * and formatting logic is tested directly on the JVM.
 */
enum class DoorDuration(val id: String, val label: String, val durationMs: Long?) {
    MIN_30("30m", "30m", 30L * 60_000L),
    HOUR_1("1h", "1h", 60L * 60_000L),
    HOUR_4("4h", "4h", 4L * 60L * 60_000L),
    MANUAL("manual", "Manual", null);

    companion object {
        fun fromId(id: String?): DoorDuration = entries.firstOrNull { it.id == id } ?: HOUR_1
    }
}

sealed interface HelperStatus {
    data object Checking : HelperStatus
    data object NotPaired : HelperStatus
    data object Stopped : HelperStatus
    data object Starting : HelperStatus
    data class Running(val port: Int, val version: Int) : HelperStatus
    data class Error(
        val message: String,
        val kind: BootstrapFailureKind? = null,
        val stage: String? = null,
    ) : HelperStatus
}

sealed interface TunnelStatus {
    data object Off : TunnelStatus
    data class Connecting(val peerLabel: String, val attempt: Int, val lastError: String? = null) : TunnelStatus
    data class Connected(val peerLabel: String, val connectedAtMs: Long) : TunnelStatus
    data class Reconnecting(val peerLabel: String, val attempt: Int, val nextRetryMs: Long, val lastError: String) : TunnelStatus
}

enum class DoorClosedReason {
    USER,
    EXPIRED,
    HELPER_STOPPED,
    ERROR,
}

data class CommandActivity(
    val summary: String,
    val atMs: Long,
)

data class DoorSnapshot(
    val doorOpen: Boolean = false,
    val duration: DoorDuration = DoorDuration.HOUR_1,
    val expiresAtMs: Long = 0L, // 0 = Manual (until stopped)
    val paired: Boolean = false,
    val helperStatus: HelperStatus = HelperStatus.Checking,
    val tunnelStatus: TunnelStatus = TunnelStatus.Off,
    val activeCommands: Int = 0,
    val lastCommand: CommandActivity? = null,
    val statusNotice: String? = null,
    val layerJoined: Boolean = true,
    val localNetworkPermissionMissing: Boolean = false,
    val vpnActive: Boolean = true,
    val wifiConnected: Boolean = true,
    val autoStartHelper: Boolean = true,
    val lastClosedReason: DoorClosedReason? = null,
    val lastClosedAtMs: Long = 0L,
) {
    val helperReady: Boolean get() = helperStatus is HelperStatus.Running

    /** True if the user can immediately flip the door ON right now. */
    val canEnableDoor: Boolean get() = layerJoined && helperReady

    /** True when the phone is paired, helper is down, and Android needs Wi-Fi to start it. */
    val waitingForWifi: Boolean
        get() = paired &&
            !helperReady &&
            !wifiConnected &&
            (helperStatus is HelperStatus.Stopped ||
                (helperStatus is HelperStatus.Error && helperStatus.kind == BootstrapFailureKind.NO_WIFI))

    /** True when the door was automatically closed because the uid 2000 helper died. */
    val autoClosed: Boolean
        get() = !doorOpen &&
            helperStatus is HelperStatus.Stopped &&
            lastClosedReason == DoorClosedReason.HELPER_STOPPED

    fun remainingMs(nowMs: Long): Long? {
        if (!doorOpen || expiresAtMs <= 0L) return null
        return (expiresAtMs - nowMs).coerceAtLeast(0L)
    }

    fun isExpired(nowMs: Long): Boolean {
        if (!doorOpen || expiresAtMs <= 0L) return false
        return nowMs >= expiresAtMs
    }
}

object DoorStateMachine {
    const val HELPER_REQUIRED_NOTICE = "The helper on this phone stopped. Start it first, then turn access on."

    private val BACKOFF_SCHEDULE_MS = longArrayOf(
        1_000L,
        2_000L,
        4_000L,
        8_000L,
        15_000L,
        30_000L,
    )

    /**
     * Strict ON invariant: opens the door only when Layer is joined and the uid 2000 helper
     * is currently [HelperStatus.Running]. Otherwise returns [s] unchanged.
     */
    fun open(s: DoorSnapshot, nowMs: Long, duration: DoorDuration): DoorSnapshot {
        if (!s.canEnableDoor) return s
        return s.copy(
            doorOpen = true,
            duration = duration,
            expiresAtMs = computeExpiryMs(nowMs, duration),
            tunnelStatus = TunnelStatus.Connecting("woodear", 1),
            statusNotice = null,
            lastClosedReason = null,
            lastClosedAtMs = 0L,
        )
    }

    /**
     * Transitions an open door to OFF, recording [reason] and [nowMs].
     * First reason wins: calling [close] on an already-closed snapshot preserves its prior reason.
     */
    fun close(s: DoorSnapshot, nowMs: Long, reason: DoorClosedReason, notice: String? = null): DoorSnapshot {
        if (!s.doorOpen) return s
        return s.copy(
            doorOpen = false,
            expiresAtMs = 0L,
            tunnelStatus = TunnelStatus.Off,
            activeCommands = 0,
            statusNotice = notice ?: s.statusNotice,
            lastClosedReason = reason,
            lastClosedAtMs = nowMs,
        )
    }

    /**
     * Single transition for helper status updates so an open door without a running helper
     * cannot be represented.
     * - Moving to [HelperStatus.Running] marks paired=true and clears any prior HELPER_STOPPED notice.
     * - Moving to any non-Running status while [DoorSnapshot.doorOpen] immediately auto-closes
     *   the door with [DoorClosedReason.HELPER_STOPPED].
     */
    fun withHelper(s: DoorSnapshot, next: HelperStatus, nowMs: Long): DoorSnapshot {
        val updated = s.copy(
            paired = s.paired || next is HelperStatus.Running,
            helperStatus = next,
        )
        return when {
            next is HelperStatus.Running -> if (updated.lastClosedReason == DoorClosedReason.HELPER_STOPPED) {
                updated.copy(lastClosedReason = null, lastClosedAtMs = 0L)
            } else {
                updated
            }
            s.doorOpen -> close(updated, nowMs, DoorClosedReason.HELPER_STOPPED).copy(statusNotice = null)
            else -> updated
        }
    }

    /**
     * Records a refused turn-on attempt after a live ping confirmed the helper is not running
     * (or Layer isn't joined). Never opens the door.
     */
    fun refuseOpen(s: DoorSnapshot, paired: Boolean, layerJoined: Boolean): DoorSnapshot {
        val nextHelper = if (paired) HelperStatus.Stopped else HelperStatus.NotPaired
        return s.copy(
            doorOpen = false,
            expiresAtMs = 0L,
            paired = paired,
            layerJoined = layerJoined,
            helperStatus = nextHelper,
            tunnelStatus = TunnelStatus.Off,
            activeCommands = 0,
            statusNotice = if (layerJoined) HELPER_REQUIRED_NOTICE else null,
        )
    }

    /** Dismisses any visible notice, auto-closed callout, or helper start error. */
    fun dismissNotice(s: DoorSnapshot): DoorSnapshot {
        val nextHelper = if (s.helperStatus is HelperStatus.Error) {
            if (s.paired) HelperStatus.Stopped else HelperStatus.NotPaired
        } else {
            s.helperStatus
        }
        return s.copy(
            statusNotice = null,
            helperStatus = nextHelper,
            lastClosedReason = null,
            lastClosedAtMs = 0L,
        )
    }

    /** For saving: when an open door closes, [UNTIL_STOPPED], or 0 while it's closed. */
    fun openUntil(s: DoorSnapshot): Long = if (!s.doorOpen) 0L else if (s.expiresAtMs <= 0L) UNTIL_STOPPED else s.expiresAtMs

    const val UNTIL_STOPPED = -1L

    /** Whether a door that was open until [until] should still be. */
    fun mayResume(until: Long, nowMs: Long): Boolean = until == UNTIL_STOPPED || until > nowMs

    /** Computes expiry epoch ms for a newly opened door (0 = manual / until stopped). */
    fun computeExpiryMs(nowMs: Long, duration: DoorDuration): Long {
        val ms = duration.durationMs ?: return 0L
        return nowMs + ms
    }

    /** Exponential reconnect delay (1s -> 2s -> 4s -> 8s -> 15s -> 30s cap). */
    fun reconnectBackoffMs(attempt: Int): Long {
        val idx = (attempt - 1).coerceIn(0, BACKOFF_SCHEDULE_MS.lastIndex)
        return BACKOFF_SCHEDULE_MS[idx]
    }

    /** Formats remaining countdown concisely for notification, QS tile, and UI (`45m left`, `1h 12m left`, `<1m left`). */
    fun formatRemaining(remainingMs: Long?): String {
        if (remainingMs == null) return "Until stopped"
        if (remainingMs <= 0L) return "Expired"
        val totalSeconds = (remainingMs + 999L) / 1000L
        if (totalSeconds < 60L) return "${totalSeconds}s left"
        val totalMinutes = (remainingMs + 59_999L) / 60_000L
        val hours = totalMinutes / 60L
        val mins = totalMinutes % 60L
        return when {
            hours > 0L && mins > 0L -> "${hours}h ${mins}m left"
            hours > 0L -> "${hours}h left"
            else -> "${mins}m left"
        }
    }

    /** Formats a live MM:SS or H:MM:SS tabular countdown for the active door card. */
    fun formatTimerDigits(remainingMs: Long?): String {
        if (remainingMs == null) return "Manual"
        val totalSeconds = (remainingMs.coerceAtLeast(0L) + 999L) / 1000L
        val hours = totalSeconds / 3600L
        val mins = (totalSeconds % 3600L) / 60L
        val secs = totalSeconds % 60L
        return if (hours > 0L) {
            String.format("%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format("%02d:%02d", mins, secs)
        }
    }

    /** Progress notice shown while pairing is running (always ends with an ellipsis so the busy hairline sweeps). */
    fun pairingProgressNotice(portOverride: Int?): String =
        if (portOverride != null) "Pairing on port $portOverride…" else "Pairing with Wireless debugging…"

    /** True while a status notice describes work currently in progress. */
    fun isProgressNotice(notice: String?): Boolean = notice?.endsWith("…") == true

    /** Plain-English failure notice shown in the pinned banner when pairing fails. */
    fun pairingFailureNotice(errorMessage: String?): String =
        errorMessage?.trim()?.takeIf { it.isNotEmpty() } ?: "Pairing failed. Check the code and try again."

    /** Formats a human-readable activity label from an incoming REQ_OPEN payload. */
    fun summarizeRequest(
        op: String,
        command: String?,
        argv: List<String>?,
        path: String?,
        size: Long,
        target: String? = null,
    ): String {
        return when (op) {
            "exec" -> {
                val raw = when {
                    !argv.isNullOrEmpty() -> argv.joinToString(" ")
                    !command.isNullOrBlank() -> command.trim()
                    else -> "shell"
                }
                val clipped = if (raw.length > 48) raw.take(47) + "…" else raw
                if (raw.startsWith("screencap")) "Screenshot captured" else "Shell: $clipped"
            }
            "install" -> {
                val mb = size / (1024.0 * 1024.0)
                if (size > 0) String.format("Install APK (%.1f MB)", mb) else "Install APK"
            }
            "push" -> "Push ${shortPath(path)}"
            "pull" -> "Pull ${shortPath(path)}"
            "forward" -> "Forward ${target?.ifBlank { null } ?: "socket"}"
            "ping" -> "Ping helper"
            else -> op
        }
    }

    private fun shortPath(path: String?): String {
        if (path.isNullOrBlank()) return "file"
        val slash = path.lastIndexOf('/')
        return if (slash >= 0 && slash < path.lastIndex) path.substring(slash + 1) else path
    }
}
