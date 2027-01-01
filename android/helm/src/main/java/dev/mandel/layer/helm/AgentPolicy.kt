package dev.mandel.layer.helm

import dev.mandel.layer.helm.web.WebTools

internal data class ChildTools(val web: Boolean = true, val linux: Boolean = true)

internal object AgentPolicy {
    fun prelude(authority: TurnAuthority, child: AgentKind?): String {
        val role = when {
            authority.unattendedCoordinator -> "resumption"
            !authority.coordinator && authority != TurnAuthority.Child -> "restricted"
            child == AgentKind.DIRECT -> "direct"
            child == AgentKind.SWARM -> "worker"
            else -> "coordinator"
        }
        return "const _agentRole = '$role', _routineCoordinator = ${authority == TurnAuthority.Routine}, " +
            "_memoryWrites = ${authority.memoryWrites};\n"
    }

    fun requireAgentAccess(authority: TurnAuthority) {
        check(authority.coordinator || authority == TurnAuthority.Child) {
            "agents.*, swarm.* and board.* require a coordinator or authorized child. " +
                "Scheduled coordination needs a live agent. Scripts and trials can use llm.ask or llm.askAll."
        }
    }

    const val MAX_ALLOCATED = 32
    const val MAX_RUNNING = 4
    const val MAX_BYTES = 32768
    const val MAX_TURNS = 60
    private val rosterName = Regex("^[a-z0-9][a-z0-9_-]{0,23}$")
    private val reserved = setOf("owner", "parent", "all", "coordinator")
    private val mandatory = setOf(Tools.Group.PHONE, Tools.Group.CALLS)

    private enum class Capability(
        val functions: Map<String, String>,
        val guide: String? = null,
    ) {
        CORE(listOf("print", "timeLeft", "capabilities", "scratch", "guide", "guideInfo").associateWith { it }),
        HISTORY(mapOf("db" to "db", "sideChat" to "sideChat", "sideChats" to "sideChats"), "chat-history"),
        MODELS(mapOf("llmAsk" to "llm.ask", "llmAskAll" to "llm.askAll"), "models"),
        APPS(mapOf(
            "appApiList" to "layerApps.list",
            "appApiDescribe" to "layerApps.describe",
            "appApiCall" to "layerApps.call",
            "layerCollections" to "layer.collections",
            "layerSchema" to "layer.schema",
            "layerList" to "layer.list",
            "layerGet" to "layer.get",
            "layerSearch" to "layer.search",
        )),
        WEB(mapOf("http" to "http", "web" to "web", "webSearch" to "web.search"), "web"),
        LINUX(Tools.LINUX_COMMANDS, "linux"),
        DIRECT(mapOf("agentSend" to "agents.send"), "subagent-worker"),
        SWARM(mapOf("boardPost" to "board.post", "boardRead" to "board.read", "boardWait" to "board.wait"),
            "subagent-worker"),
    }

    /** A snapshot for one request or operation. Only spawn restrictions are persisted. */
    class ChildAccess(
        val kind: AgentKind, stored: Set<Tools.Group>, parent: Set<Tools.Group>, state: Linux.State, browser: Boolean = true,
    ) {
        val off = stored + parent + mandatory
        val linuxState = if (Tools.Group.LINUX in off) "DISABLED" else state.name
        val web = Tools.Group.WEB !in off
        val apps = Tools.Group.APPS !in off
        val browser = web && browser
        val linux = Tools.Group.LINUX !in off && state == Linux.State.READY
        private val enabled = buildList {
            add(Capability.CORE)
            add(Capability.HISTORY)
            add(Capability.MODELS)
            if (apps) add(Capability.APPS)
            if (web) add(Capability.WEB)
            if (linux) add(Capability.LINUX)
            add(when (kind) {
                AgentKind.DIRECT -> Capability.DIRECT
                AgentKind.SWARM -> Capability.SWARM
            })
        }
        val jsNames get() = enabled.flatMap {
            if (it == Capability.WEB) listOf("http") + if (browser) WebTools.jsNames else emptyList()
            else it.functions.values
        }
        val guideNames get() = enabled.mapNotNull { it.guide }.toSet()

        fun permits(operation: String) = if (operation == "web") browser else operation == "js" || enabled.any { operation in it.functions }

        fun checkChild(operation: String) {
            check(permits(operation)) { "$operation is unavailable to a child agent" }
        }
    }

    fun validateName(name: String) {
        require(name.matches(rosterName) && name !in reserved) { "Invalid or reserved agent name" }
    }

    fun validateBody(body: String) {
        require(body.isNotBlank() && body.toByteArray().size <= MAX_BYTES) { "Expected a nonblank message up to 32 KiB" }
    }

    /** Store the parent restrictions at spawn, independent of transient Linux availability. */
    fun disabled(parent: Chat, tools: ChildTools): Set<Tools.Group> = buildSet {
        addAll(parent.off)
        addAll(mandatory)
        if (!tools.web) add(Tools.Group.WEB)
        if (!tools.linux) add(Tools.Group.LINUX)
    }
}
