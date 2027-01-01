package dev.mandel.layer.helm

import dev.mandel.layer.client.appapi.AppApiAccess

internal data class AppApiPolicy(
    val authority: TurnAuthority, val routine: Boolean, val privateData: Boolean = false,
    val wake: Boolean = false, val dryRun: Boolean = false,
) {
    val available get() = authority.coordinator || authority == TurnAuthority.Child || authority == TurnAuthority.Restricted && routine
    val viewOnly get() = false

    fun checkMethod(level: AppApiAccess, mutating: Boolean, network: Boolean) {
        check(available) { "App APIs unavailable in this run" }
        check(level != AppApiAccess.OFF) { "Access is off. Enable in Layer → Apps with access." }
        if (network || mutating) {
            check(!dryRun) { "External app operation disabled in trial. Pass {live: true} to the trial." }
        }
        check(!mutating || level == AppApiAccess.CHANGE) { "Enable Change in Layer → Apps with access." }
    }
}
