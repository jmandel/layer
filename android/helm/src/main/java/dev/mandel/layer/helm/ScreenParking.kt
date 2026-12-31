package dev.mandel.layer.helm

import dev.mandel.layer.helm.server.IHelmServer

internal data class ParkedScreen(
    val chatId: String,
    val leafId: String,
    val screenId: Int,
    val server: IHelmServer,
    val appPkg: String?,
    val shape: Shape,
    val displaySession: Long,
)

/** The server owns the deadline. This slot can be stale after expiry or owner takeover. */
internal class ScreenParking {
    private var parked: ParkedScreen? = null

    @Synchronized fun evict(chatId: String? = null) {
        val old = parked ?: return
        if (chatId != null && old.chatId != chatId) return
        parked = null
        runCatching { old.server.releaseScreen(old.screenId) }
    }

    @Synchronized fun park(screen: ParkedScreen): Boolean {
        evict()
        return runCatching {
            screen.server.parkScreen(screen.screenId, 75_000L)
            parked = screen
            true
        }.getOrDefault(false)
    }

    @Synchronized fun reclaim(id: String, chat: Chat?, server: IHelmServer): ParkedScreen? {
        val old = parked ?: return null
        if (old.chatId != id) return null
        if (old.server !== server || chat == null || Tools.Group.PHONE in chat.off ||
            chat.path.none { it.id == old.leafId }) {
            evict()
            return null
        }
        parked = null
        return try {
            old.takeIf { server.unparkScreen(it.screenId) }
        } catch (_: Exception) {
            runCatching { server.releaseScreen(old.screenId) }
            null
        }
    }

    /** Publish a replacement only after takeBack has restored the task and primed its reading. */
    fun takeBack(server: IHelmServer, shape: Shape, pkg: String): Int? {
        evict()
        val screen = server.createScreen(shape.width, shape.height, Shape.DPI)
        if (runCatching { server.takeBack(screen, pkg) }.getOrDefault(false)) return screen
        server.releaseScreen(screen)
        return null
    }
}
