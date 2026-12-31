package dev.mandel.layer.helm

import dev.mandel.layer.client.appapi.AppApiAccess

internal data class AppApiPolicy(
    val authority: TurnAuthority, val routine: Boolean, val privateData: Boolean,
    val wake: Boolean, val dryRun: Boolean
) {
    val available get() = authority.coordinator || authority == TurnAuthority.Restricted && routine
    val viewOnly get() = wake || authority == TurnAuthority.Resumption || privateData

    fun checkMethod(level: AppApiAccess, mutating: Boolean, network: Boolean) {
        check(available) { "App APIs unavailable in this run" }
        check(level != AppApiAccess.OFF) { "Access is off. Enable in Layer → Apps with access. Do not use ui.*." }
        if (network || mutating) {
            check(!dryRun) { "External app operation disabled in trial. Pass {live: true} to the trial." }
            check(!viewOnly) { "Only local reads are available after private data or an automatic wake." }
        }
        check(!mutating || level == AppApiAccess.CHANGE) { "Enable Change in Layer → Apps with access. Do not use ui.*." }
    }
}
