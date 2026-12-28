package dev.mandel.layer.helm

internal enum class TurnAuthority {
    Interactive, Resumption, Routine, Guest, Child, Probe;

    val coordinator get() = this == Interactive || this == Resumption
    val manageAutomation get() = this == Interactive
}

internal fun checkScheduling(action: String, authority: TurnAuthority) {
    check(authority.coordinator) { "Only coordinators can read routines" }
    when (action) {
        "list", "get" -> Unit
        "add", "pause", "resume", "remove", "runNow", "workspace" ->
            check(authority.manageAutomation) { "Only interactive chats can manage routines" }
        else -> error("Unknown schedule action")
    }
}

internal data class Restrictions(val off: Set<Tools.Group>, val privateData: Boolean) {
    val effective get() = off + Tools.Group.MEMORY +
        if (privateData) setOf(Tools.Group.WEB, Tools.Group.LINUX) else emptySet()
}
