package dev.mandel.layer.pods.taste

import dev.mandel.layer.client.inference.Availability
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.ModelInfo
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.client.inference.Tier
import dev.mandel.layer.pods.model.TasteModelOption
import dev.mandel.layer.pods.model.TasteRouteInfo

/** Which of Layer's configured models the Taste Profile can use, and which one it uses. */
object TasteModels {
    fun routeInfo(caps: Capabilities): TasteRouteInfo {
        // Only what would run now: ready, and allowed for Pods.
        val models = caps.models
            .filter { it.availability == Availability.READY && (if (it.provider.local) caps.localGranted else caps.cloudGranted) }
            .map { option(it) }
            .distinctBy { it.key }
        val cloudProfile = caps.profiles.firstOrNull { !it.local && it.id == caps.defaults[Tier.SMART_CLOUD] }
        return TasteRouteInfo(
            layerAvailable = true,
            localAvailable = caps.models.any { it.provider.local && it.availability == Availability.READY },
            localGranted = caps.localGranted,
            cloudGranted = caps.cloudGranted,
            models = models,
            defaultCloudKey = cloudProfile?.let { key(it.accountId ?: it.id, it.modelId) },
            defaultLocalKey = caps.defaults[Tier.FAST_LOCAL]?.let { id -> models.firstOrNull { it.local && it.modelId == id }?.key },
        )
    }

    /**
     * The model to use. The user's own choice wins while Layer still offers it. Otherwise: Astra on
     * the ChatGPT plan, any ChatGPT plan model, Layer's default cloud model, any cloud model, and
     * then the on-device one.
     *
     * Someone who chose on-device, or turned cloud off, is never moved to a cloud model.
     */
    fun resolve(route: TasteRouteInfo, savedKey: String?, cloudEnabled: Boolean): TasteModelOption? {
        val saved = route.models.firstOrNull { it.key == savedKey }
        if (saved != null && (saved.local || cloudEnabled)) return saved
        if (cloudEnabled && savedKey?.startsWith(LOCAL_PREFIX) != true) {
            val cloud = route.models.filter { !it.local }
            val plan = cloud.filter { it.includedInPlan }
            val pick = plan.firstOrNull { isAstra(it) }
                ?: plan.firstOrNull()
                ?: cloud.firstOrNull { it.key == route.defaultCloudKey }
                ?: cloud.firstOrNull()
            if (pick != null) return pick
        }
        val local = route.models.filter { it.local }
        return local.firstOrNull { it.key == route.defaultLocalKey } ?: local.firstOrNull()
    }

    private fun option(m: ModelInfo): TasteModelOption {
        val tag = when {
            m.provider.local -> "On-device"
            m.provider == Provider.CHATGPT -> "ChatGPT plan"
            else -> m.provider.label
        }
        val account = if (m.provider.local) LOCAL_ACCOUNT else m.accountId
        return TasteModelOption(
            key = key(account, m.id),
            accountId = account,
            modelId = m.id,
            // Layer's cloud labels already end in the tag; it has its own line here.
            label = m.label.removeSuffix(" · $tag").ifBlank { m.id },
            tag = tag,
            local = m.provider.local,
            includedInPlan = m.provider == Provider.CHATGPT,
            upstreamModelId = m.upstreamModelId,
        )
    }

    private fun isAstra(m: TasteModelOption): Boolean =
        listOfNotNull(m.modelId, m.upstreamModelId, m.label).any { it.contains("astra", ignoreCase = true) }

    private const val LOCAL_ACCOUNT = "local"
    private const val LOCAL_PREFIX = "$LOCAL_ACCOUNT|"

    private fun key(accountId: String, modelId: String): String = "$accountId|$modelId"
}
