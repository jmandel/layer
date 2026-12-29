package dev.mandel.layer.helm

import dev.mandel.layer.helm.server.IHelmServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/** Promote an interactive display to shared ownership only when first watched.
 * Holder changes and run publication are serialized by Worker.lock. */
internal class ScreenSession(run: Run, val server: IHelmServer) {
    val id = newId()
    val chat = run.chatId
    private val displaySession = run.displaySession
    val display = requireNotNull(run.screen)
    val shape = run.shape
    val operations = run.operations
    private val holders = mutableSetOf(run.runToken)

    fun retain(token: String) {
        check(holders.isNotEmpty())
        holders.add(token)
    }

    fun attach(run: Run, app: String, label: String, preview: PreviewAvailability): Run {
        check(chat == run.chatId)
        retain(run.runToken)
        return run.copy(sessionId = id, screen = display, displaySession = displaySession, shape = shape, operations = operations,
            screenApp = app, appLabel = label, preview = preview)
    }

    fun release(token: String): Boolean = holders.remove(token) && holders.isEmpty()
}

internal class ScreenSessions(private val scope: CoroutineScope) {
    private val sessions = mutableMapOf<String, ScreenSession>()

    fun attached(run: Run, server: IHelmServer) = sessions[run.sessionId]?.server === server

    fun promote(run: Run, server: IHelmServer): ScreenSession =
        run.sessionId?.let { sessions.getValue(it) }
            ?: ScreenSession(run, server).also { sessions[it.id] = it }

    fun release(id: String, token: String) {
        val s = sessions[id] ?: return
        if (!s.release(token)) return
        sessions.remove(id)
        scope.launch {
            s.operations.withLock { runCatching { s.server.releaseScreen(s.display) } }
        }
    }
}
