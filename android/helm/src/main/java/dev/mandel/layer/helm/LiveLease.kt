package dev.mandel.layer.helm

internal data class LiveLease(
    val watchId: String, val chatId: String, val startedElapsed: Long, val untilElapsed: Long,
) {
    val cap get() = startedElapsed + HOUR
    fun renew(now: Long) = copy(untilElapsed = minOf(cap, now + 900000))

    companion object {
        fun eligible(plugged: Boolean, interactive: Boolean) = plugged || interactive
        fun acquire(current: LiveLease?, id: String, chat: String, now: Long, explicit: Boolean): LiveLease? {
            if (current != null && current.untilElapsed > now) {
                if (current.watchId == id) return current.renew(now)
                if (!explicit) return current
            }
            if (!explicit && current?.watchId == id && current.untilElapsed == current.cap) return null
            return LiveLease(id, chat, now, now + 900000)
        }
    }
}
