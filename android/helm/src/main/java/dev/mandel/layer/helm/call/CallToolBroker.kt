package dev.mandel.layer.helm.call

enum class ToolState { PENDING, RUNNING, COMPLETED, DELIVERED, DETACHED, CANCELLED, EXPIRED }

data class CallToolRequest(
    val callId: String, val requestId: String, val kind: String,
    val state: ToolState = ToolState.PENDING, val result: String? = null,
    val urgency: Urgency = Urgency.INTERRUPT,
)

/** Workers must claim with start before executing. Only deliver can claim a completed result. */
class CallToolBroker {
    private val claimed = mutableSetOf<Pair<String, String>>()
    private val requests = mutableMapOf<Pair<String, String>, CallToolRequest>()

    @Synchronized fun submit(callId: String, requestId: String, kind: String) =
        requests.getOrPut(callId to requestId) { CallToolRequest(callId, requestId, kind) }

    @Synchronized fun get(callId: String, requestId: String) = requests[callId to requestId]

    @Synchronized fun start(callId: String, requestId: String): Boolean {
        val key = callId to requestId
        val r = requests[key] ?: return false
        if (r.state != ToolState.PENDING && r.state != ToolState.DETACHED) return false
        if (!claimed.add(key)) return false
        if (r.state == ToolState.PENDING) requests[key] = r.copy(state = ToolState.RUNNING)
        return true
    }

    @Synchronized fun cancel(callId: String, ids: Collection<String>) {
        for (id in ids) {
            val key = callId to id
            val r = requests[key] ?: continue
            if (r.kind == "ask_helm" && r.state in listOf(ToolState.PENDING, ToolState.RUNNING, ToolState.COMPLETED)) {
                requests[key] = r.copy(
                    state = if (r.result == null) ToolState.DETACHED else ToolState.COMPLETED,
                    urgency = Urgency.WHEN_IDLE,
                )
            } else if (r.state == ToolState.PENDING) {
                requests[key] = r.copy(state = ToolState.CANCELLED)
            }
        }
    }

    @Synchronized fun complete(callId: String, requestId: String, result: String) {
        val key = callId to requestId
        val r = requests[key] ?: return
        if (r.state == ToolState.RUNNING || r.state == ToolState.DETACHED) {
            requests[key] = r.copy(state = ToolState.COMPLETED, result = result)
        }
    }

    @Synchronized fun deliver(callId: String, requestId: String): CallToolRequest? {
        val key = callId to requestId
        val r = requests[key]?.takeIf { it.state == ToolState.COMPLETED } ?: return null
        return r.copy(state = ToolState.DELIVERED).also { requests[key] = it }
    }

    @Synchronized fun expire(callId: String, requestId: String) {
        val key = callId to requestId
        val r = requests[key] ?: return
        if (r.state !in listOf(ToolState.CANCELLED, ToolState.DELIVERED)) {
            requests[key] = r.copy(state = ToolState.EXPIRED)
        }
    }
}
