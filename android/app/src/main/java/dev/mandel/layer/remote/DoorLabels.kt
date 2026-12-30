package dev.mandel.layer.remote

/**
 * Short texts that say the same thing about the door on every surface (screen,
 * notification, Quick Settings tile, Layer's home). Pure, so tested on the JVM.
 */
object DoorLabels {
    const val TITLE = "Remote agent access"
    const val AUTO_CLOSED_TITLE = "Remote agent access turned off"
    const val AUTO_CLOSED_TEXT =
        "The helper on this phone stopped. Start it again in Layer when you're on Wi-Fi."
    const val AUTO_CLOSED_BANNER =
        "Access turned off — helper stopped. Keep USB debugging on in Developer options so the helper stays alive off Wi-Fi."
    private const val HOME_PEER = "woodear"
    private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

    /**
     * The tunnel labels a peer with its URL host. People know the machine by its
     * short name; a bare address is woodear, as everywhere else in Layer.
     */
    fun peerName(host: String): String = when {
        host.isBlank() || host.contains(':') || IPV4.matches(host) -> HOME_PEER
        else -> host.substringBefore('.')
    }

    fun ago(nowMs: Long, atMs: Long): String {
        val s = ((nowMs - atMs) / 1000L).coerceAtLeast(0L)
        return when {
            s < 60L -> "${s}s ago"
            s < 3_600L -> "${s / 60L}m ago"
            s < 48L * 3_600L -> "${s / 3_600L}h ago"
            else -> "${s / 86_400L}d ago"
        }
    }

    fun turnedOffAgo(nowMs: Long, atMs: Long): String {
        if (atMs <= 0L) return "Turned off"
        val s = ((nowMs - atMs) / 1000L).coerceAtLeast(0L)
        return if (s < 60L) "Turned off just now" else "Turned off ${ago(nowMs, atMs)}"
    }

    /** One line about the connection while the door is on. */
    fun connection(t: TunnelStatus): String = when (t) {
        TunnelStatus.Off -> "Connecting…"
        is TunnelStatus.Connecting ->
            if (t.attempt > 1) "Reconnecting to ${peerName(t.peerLabel)}…" else "Connecting to ${peerName(t.peerLabel)}…"
        is TunnelStatus.Connected -> "Connected to ${peerName(t.peerLabel)}"
        is TunnelStatus.Reconnecting -> "Reconnecting to ${peerName(t.peerLabel)}…"
    }

    fun isReconnecting(t: TunnelStatus): Boolean =
        t is TunnelStatus.Reconnecting || (t is TunnelStatus.Connecting && t.attempt > 1)

    data class TunnelHint(
        val message: String,
        val showOpenTailscale: Boolean,
    )

    /**
     * Inline recovery hint when the outbound tunnel fails to connect after the first try.
     * Null on initial attempt and when connected so healthy sessions stay silent.
     */
    fun tunnelHint(t: TunnelStatus, vpnActive: Boolean): TunnelHint? {
        val (peer, rawErr) = when (t) {
            is TunnelStatus.Reconnecting -> peerName(t.peerLabel) to t.lastError
            is TunnelStatus.Connecting -> if (t.attempt > 1) peerName(t.peerLabel) to (t.lastError ?: "") else return null
            else -> return null
        }
        if (!vpnActive) {
            return TunnelHint(
                message = "Tailscale isn't active. Turn it on to reach $peer.",
                showOpenTailscale = true,
            )
        }
        val shortErr = summarizeTunnelError(rawErr)
        val lower = rawErr.lowercase()
        val looksLikeNetworkPath = lower.isEmpty() ||
            lower.contains("timed out") ||
            lower.contains("timeout") ||
            lower.contains("unreachable") ||
            lower.contains("noroute") ||
            lower.contains("unknownhost") ||
            lower.contains("unresolved") ||
            lower.contains("reset") ||
            lower.contains("eof") ||
            lower.contains("closed")
        return if (looksLikeNetworkPath) {
            val detail = if (shortErr.isNotEmpty()) " ($shortErr)" else ""
            TunnelHint(
                message = "Can't reach $peer over Tailscale$detail. Try cycling Tailscale off and on, or switching Wi-Fi/cellular.",
                showOpenTailscale = true,
            )
        } else {
            TunnelHint(
                message = "Couldn't connect to $peer ($shortErr).",
                showOpenTailscale = false,
            )
        }
    }

    private fun summarizeTunnelError(raw: String): String {
        val lower = raw.lowercase()
        return when {
            lower.contains("timed out") || lower.contains("timeout") -> "timed out"
            lower.contains("enetunreach") || lower.contains("unreachable") -> "network unreachable"
            lower.contains("econnrefused") || lower.contains("refused") -> "connection refused"
            lower.contains("unknownhost") || lower.contains("unresolved") -> "host not found"
            lower.contains("eof") || lower.contains("reset") || lower.contains("broken pipe") -> "connection dropped"
            else -> raw.trim().take(60)
        }
    }

    /** Why agents can't get through, in a few words. */
    fun unreachable(s: DoorSnapshot): String {
        if (!s.vpnActive) return "Tailscale is off"
        val t = s.tunnelStatus
        return "can't reach " + peerName((t as? TunnelStatus.Reconnecting)?.peerLabel ?: (t as? TunnelStatus.Connecting)?.peerLabel ?: "woodear")
    }

    /** Layer's home button: "Remote agent access · ON (45m left)". */
    fun homeEntry(s: DoorSnapshot, nowMs: Long): String = "$TITLE · " + when {
        s.doorOpen && isReconnecting(s.tunnelStatus) -> "ON, but ${unreachable(s)}"
        s.doorOpen && s.expiresAtMs <= 0L -> "ON (until stopped)"
        s.doorOpen -> "ON (${DoorStateMachine.formatRemaining(s.remainingMs(nowMs))})"
        else -> offState(s)
    }

    fun tileSubtitle(s: DoorSnapshot, nowMs: Long): String = when {
        s.doorOpen && isReconnecting(s.tunnelStatus) -> if (s.vpnActive) "Can't connect" else "Tailscale is off"
        s.doorOpen -> DoorStateMachine.formatRemaining(s.remainingMs(nowMs))
        else -> offState(s)
    }

    /** While the helper check runs (a few ms), "Off" is already true and "Helper stopped" is a guess. */
    private fun offState(s: DoorSnapshot): String = when {
        !s.layerJoined || s.helperStatus is HelperStatus.NotPaired -> "Setup needed"
        s.helperReady || s.helperStatus is HelperStatus.Checking -> "Off"
        s.helperStatus is HelperStatus.Starting -> "Starting helper"
        s.waitingForWifi -> "Waiting for Wi-Fi"
        else -> "Helper stopped"
    }

    /**
     * Static notification title (never embeds a ticking minute/second string).
     * For timed doors (`expiresAtMs > 0`), [RemoteDoorService] sets Android's native
     * chronometer countdown (`setUsesChronometer(true)` + `setChronometerCountDown(true)`
     * + `setWhen(expiresAtMs)`) so SystemUI ticks live with zero app wakeups or re-posts.
     */
    fun notificationTitle(s: DoorSnapshot): String = when {
        isReconnecting(s.tunnelStatus) -> "$TITLE: ${unreachable(s)}"
        s.expiresAtMs <= 0L -> "$TITLE ON · Until stopped"
        else -> "$TITLE ON"
    }

    fun notificationText(s: DoorSnapshot): String {
        val t = s.tunnelStatus
        val last = s.lastCommand
        return when {
            isReconnecting(t) -> tunnelHint(t, s.vpnActive)?.message ?: connection(t)
            s.activeCommands > 0 && last != null -> last.summary
            t is TunnelStatus.Connected && last != null && last.atMs >= t.connectedAtMs ->
                "${connection(t)} · ${last.summary}"
            else -> connection(t)
        }
    }
}
