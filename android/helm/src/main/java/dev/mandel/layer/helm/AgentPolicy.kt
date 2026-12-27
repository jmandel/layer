package dev.mandel.layer.helm

internal object AgentPolicy {
    const val MAX_CHILDREN = 8
    const val MAX_RUNNING = 4
    const val MAX_BYTES = 8192
    const val MAX_TURNS = 20
    private val rosterName = Regex("^[a-z0-9][a-z0-9_-]{0,23}$")
    private val reserved = setOf("owner", "parent", "all", "coordinator")
    private val allowed = setOf("js", "print", "timeLeft", "capabilities", "scratch", "db", "llmAsk", "llmAskAll", "agentSend")

    fun validateName(name: String) {
        require(name.matches(rosterName) && name !in reserved) { "Invalid or reserved agent name" }
    }

    fun validateBody(body: String) {
        require(body.isNotBlank() && body.toByteArray().size <= MAX_BYTES) { "Expected a nonblank message up to 8 KiB" }
    }

    fun disabled(parent: Chat, tools: Set<String>): Set<Tools.Group> =
        parent.off + Tools.Group.PHONE + Tools.Group.MEMORY +
            if ("linux" in tools) emptySet() else setOf(Tools.Group.LINUX)

    fun permits(operation: String, off: Set<Tools.Group>) = when (operation) {
        "http" -> Tools.Group.WEB !in off
        "linux" -> Tools.Group.LINUX !in off
        else -> operation in allowed
    }

    fun checkChild(operation: String, off: Set<Tools.Group>) {
        check(permits(operation, off)) { "$operation is unavailable to a child agent" }
    }
}
