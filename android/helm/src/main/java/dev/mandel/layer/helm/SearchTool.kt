package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.SearchRequest
import dev.mandel.layer.client.inference.SearchResult
import dev.mandel.layer.client.inference.SearchWire
import org.json.JSONObject

internal fun searchAllowed(authority: TurnAuthority, off: Set<Tools.Group>, privateData: Boolean) =
    Tools.Group.WEB !in off && !privateData && (authority.coordinator || authority == TurnAuthority.Child)

internal suspend fun searchWeb(args: JSONObject, search: suspend (SearchRequest) -> SearchResult): String {
    val request = try {
        SearchWire.fromArgs(args)
    } catch (e: IllegalArgumentException) {
        return "error: UNSUPPORTED_INPUT: ${e.message}"
    }
    return when (val result = search(request)) {
        is SearchResult.Success -> SearchWire.resultJson(result)
        is SearchResult.Failed -> "error: ${result.error.code.name}: ${result.error.message}"
    }
}
