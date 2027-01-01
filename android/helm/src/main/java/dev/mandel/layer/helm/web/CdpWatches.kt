package dev.mandel.layer.helm.web

import java.io.Closeable
import org.json.JSONObject

/** One event a subscription asked for. [params] are trimmed when the event was too large to buffer. */
internal data class CdpMatchEvent(val seq: Long, val method: String, val params: JSONObject)

/**
 * What was buffered already when the subscription began, and the way to end it. [missed] says some events since the
 * cursor are gone, so a match may have been among them.
 */
internal class CdpSubscription(val initial: List<CdpMatchEvent>, val missed: Boolean, private val end: () -> Unit) : Closeable {
    override fun close() = end()
}

/** Why a tab can't report events any more. */
internal enum class CdpWatchEnd {
    /** The owner has the tab, by taking it, a handoff or a loan. */
    OwnerControl,
    /** Someone closed the tab on purpose. */
    Closed,
    /** The renderer crashed, the page closed itself or the CDP socket dropped. */
    Unavailable,
}

/** The side of the browser that watches use. */
internal interface CdpWatchSource {
    suspend fun hasOpenRawCdp(owner: BrowserOwner, tabId: String): Boolean
    suspend fun tabLabel(tabId: String): String

    /**
     * Reports matching events and keeps the tab awake for [watchId]. [onMatch] comes from the socket's thread, and
     * [onEnded] at most once.
     */
    suspend fun subscribeCdp(
        owner: BrowserOwner, tabId: String, watchId: String, since: Long, methods: List<String>, match: String?,
        onMatch: (CdpMatchEvent) -> Unit, onEnded: (CdpWatchEnd) -> Unit,
    ): CdpSubscription

    /** Ends the events. The tab stays awake until [unpinWatch]. */
    fun unsubscribeCdp(tabId: String, watchId: String)
    fun unpinWatch(tabId: String, watchId: String)
}

/** Cuts [text] until its JSON form fits in [bytes]. */
private fun clip(text: String, bytes: Int): String {
    var t = text.take(bytes)
    while (t.isNotEmpty() && JSONObject.quote(t).toByteArray().size > bytes) t = t.dropLast(t.length / 4 + 1)
    return t
}

private const val PARAMS_BYTES = 3_000

/** [params] as they are if they're small, and otherwise only their plain fields. */
internal fun trimCdpParams(params: JSONObject): JSONObject {
    if (params.toString().toByteArray().size <= PARAMS_BYTES) return params
    val out = JSONObject().put("truncated", true)
    for (key in params.keys()) {
        if (key.length > 128) continue
        when (val value = params.get(key)) {
            is String -> out.put(key, clip(value, 256))
            is Number, is Boolean -> out.put(key, value)
            else -> continue
        }
        if (out.toString().toByteArray().size > PARAMS_BYTES) {
            out.remove(key)
            break
        }
    }
    return out
}

/** What a wake says of an event, well within the 4 KiB an observation may have. */
internal fun summarizeCdpEvent(seq: Long, method: String, params: JSONObject): JSONObject {
    val response = params.optJSONObject("response")
    val out = json("seq" to seq, "method" to clip(method, 128))
    fun text(key: String, value: Any?, bytes: Int) {
        if (value is String && value.isNotEmpty()) out.put(key, clip(value, bytes))
    }
    text("requestId", params.opt("requestId"), 256)
    text("url", response?.opt("url") ?: params.optJSONObject("request")?.opt("url") ?: params.opt("url"), 1_536)
    (response?.opt("status") as? Number)?.let { out.put("status", it) }
    text("errorText", params.opt("errorText"), 256)
    if (out.length() == 2 && params.length() > 0) out.put("params", trimCdpParams(params))
    return out
}
