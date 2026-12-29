package dev.mandel.layer.helm

internal enum class TurnAuthority {
    Interactive, Resumption, Routine, Restricted, Guest, Child, Probe;

    val coordinator get() = this == Interactive || unattendedCoordinator
    val unattendedCoordinator get() = this == Resumption || this == Routine
    val memoryWrites get() = !unattendedCoordinator && this != Restricted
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
    val effective get() = routineOff + Tools.Group.MEMORY
    val routineOff get() = off +
        if (privateData) setOf(Tools.Group.WEB, Tools.Group.LINUX, Tools.Group.CALLS) else emptySet()
}
