package dev.mandel.layer.helm.web

import dev.mandel.layer.helm.Tools
import dev.mandel.layer.helm.TurnAuthority
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import org.json.JSONArray
import org.json.JSONObject

internal enum class BrowserAccess { NONE, EPHEMERAL, PERSISTENT }

internal fun browserAccess(authority: TurnAuthority, off: Set<Tools.Group>, privateData: Boolean,
                          multiProfileSupported: Boolean): BrowserAccess {
    if (Tools.Group.WEB in off || privateData || !multiProfileSupported) return BrowserAccess.NONE
    return when (authority) {
        TurnAuthority.Interactive, TurnAuthority.Resumption -> BrowserAccess.PERSISTENT
        TurnAuthority.Child, TurnAuthority.Routine -> BrowserAccess.EPHEMERAL
        TurnAuthority.Restricted, TurnAuthority.Guest, TurnAuthority.Probe -> BrowserAccess.NONE
    }
}

internal fun validateHttpUrl(raw: String): String {
    val authority = raw.substringAfter("://", "").takeWhile { it !in "/?#" }
    val hostPort = authority.substringAfterLast('@').substringAfterLast(']')
    val port = hostPort.substringAfter(':', "80")
    require(raw.none { it.isWhitespace() || it.isISOControl() } &&
        raw.substringBefore("://").lowercase() in setOf("http", "https") &&
        authority.isNotEmpty() && '\\' !in authority && port.isNotEmpty() && port.all { it in '0'..'9' } &&
        raw.toHttpUrlOrNull() != null) { "Expected an HTTP or HTTPS URL" }
    return raw
}

internal enum class WebAction(val mutation: Boolean = false, private val customName: String? = null) {
    OPEN(true), TABS, GOTO(true), SEE, FIND, WAIT, CLICK(true), TYPE(true), KEY(true), SCROLL(true),
    EVAL(true), CDP(true, "cdp"), CDP_EVENTS(false, "cdpEvents"), LOOK, HANDOFF(true), CLOSE(true);

    val jsName: String get() = customName ?: name.lowercase()
}

/** [watchedTab] is the one tab a browser-event wake goes on using in full, with the sign-ins it has. */
internal data class BrowserOwner(val chatId: String, val ownerKey: String, val access: BrowserAccess,
                               val watchedTab: String? = null,
                               val accessCheck: () -> BrowserAccess = { access })

internal fun interface WebBrowserBackend {
    suspend fun execute(owner: BrowserOwner, action: WebAction, args: JSONObject): Any
}

internal fun BrowserOwner.canAccess(original: BrowserOwner, ephemeral: Boolean, tabId: String? = null) = when {
    access == BrowserAccess.NONE -> false
    tabId != null && tabId == watchedTab && chatId == original.chatId -> true
    ephemeral -> ownerKey == original.ownerKey
    else -> access == BrowserAccess.PERSISTENT && chatId == original.chatId
}

internal fun openUrls(args: JSONObject): List<String> {
    if (!args.has("urls")) return listOf(validateHttpUrl(args.getString("url")))
    require(!args.has("url"))
    val urls = args.getJSONArray("urls")
    require(urls.length() > 0) { "Open at least one tab" }
    return List(urls.length()) { validateHttpUrl(urls.getString(it)) }
}

internal suspend fun <T> openParallel(
    items: List<T>,
    onFailure: (T, Exception) -> JSONObject = { _, e -> throw e },
    open: suspend (T) -> JSONObject
) = supervisorScope {
    JSONArray(items.map { item ->
        async {
            try {
                open(item)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                onFailure(item, e)
            }
        }
    }.awaitAll())
}

internal object WebTools {
    val actions = WebAction.entries.associateBy { it.jsName }

    val jsNames = actions.keys.map { "web.$it" }

    fun stepLabel(args: JSONObject): String? {
        val action = args.optString("action")
        val resolved = actions[action] ?: return null
        if (!resolved.mutation) return null
        return if (resolved == WebAction.CDP) {
            val method = args.optString("method").trim()
            if (method.isNotEmpty()) "web.cdp($method)" else "web.cdp"
        } else "web.$action"
    }

    suspend fun dispatch(backend: WebBrowserBackend, owner: BrowserOwner, args: JSONObject): Any {
        check(owner.access != BrowserAccess.NONE) { "Browser access denied" }
        require(owner.chatId.isNotBlank() && owner.ownerKey.isNotBlank())
        val action = actions[args.getString("action")] ?: error("Unknown browser action")
        if (action == WebAction.OPEN) openUrls(args)
        if (action == WebAction.GOTO && args.getString("url") !in setOf("back", "forward", "reload"))
            validateHttpUrl(args.getString("url"))
        if (action == WebAction.CDP) {
            val method = args.optString("method").trim()
            require(method.isNotEmpty() && '.' in method) { "Expected CDP method like Domain.command" }
        }
        if (action == WebAction.HANDOFF) require(args.optString("reason").isNotBlank()) { HANDOFF_NEEDS_REASON }
        return backend.execute(owner, action, args)
    }
}
