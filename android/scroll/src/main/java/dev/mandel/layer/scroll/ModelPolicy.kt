package dev.mandel.layer.scroll

import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.Profile

import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.InputModality

internal object ModelPolicy {
    const val GEMINI_NANO_PROFILE_ID = "builtin:gemini-nano"

    fun usable(caps: Capabilities?, p: Profile): Boolean =
        caps != null && p.availability == Availability.READY && InputModality.IMAGE in p.inputs &&
            (if (p.local) caps.localGranted else caps.cloudGranted)

    internal data class ResolvedAiRoute(
        val profile: Profile?,
        val allowCloud: Boolean,
    )

    /**
     * Resolves the AI profile for an image explanation request.
     *
     * - When [explicitProfileId] is null (automatic trigger on opening an image), selection
     *   MUST stay strictly on-device (`profile.local == true`, `allowCloud = false`) or fall
     *   back to standalone Gemini Nano (`profile == null`).
     * - Only an explicit user tap ([explicitProfileId] pointing to a cloud profile) may use
     *   `allowCloud = true`.
     */
    internal fun resolveAiRoute(
        caps: Capabilities?,
        selectedLocalProfileId: String?,
        explicitProfileId: String?,
    ): ResolvedAiRoute {
        if (explicitProfileId != null) {
            if (explicitProfileId == GEMINI_NANO_PROFILE_ID) {
                return ResolvedAiRoute(profile = null, allowCloud = false)
            }
            val match = caps?.profiles?.firstOrNull { it.id == explicitProfileId && usable(caps, it) }
            return if (match != null) {
                ResolvedAiRoute(profile = match, allowCloud = !match.local)
            } else {
                ResolvedAiRoute(profile = null, allowCloud = false)
            }
        }

        // Auto-selection: strictly local-only.
        if (selectedLocalProfileId == GEMINI_NANO_PROFILE_ID) {
            return ResolvedAiRoute(profile = null, allowCloud = false)
        }
        if (caps != null && caps.localGranted) {
            val preferredLocal = selectedLocalProfileId?.let { id ->
                caps.profiles.firstOrNull { it.id == id && it.local && usable(caps, it) }
            }
            val fallbackLocal = caps.profiles.firstOrNull { it.local && usable(caps, it) }
            return ResolvedAiRoute(profile = preferredLocal ?: fallbackLocal, allowCloud = false)
        }
        return ResolvedAiRoute(profile = null, allowCloud = false)
    }
}
