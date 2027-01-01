package dev.mandel.layer.helm

import java.io.Serializable

internal sealed interface ArtifactFileSource : Serializable {
    data class Stored(val fileId: String) : ArtifactFileSource
    data class Linux(val relativePath: String) : ArtifactFileSource
}

internal sealed interface ArtifactTarget : Serializable {
    val chatId: String
    data class File(override val chatId: String, val source: ArtifactFileSource) : ArtifactTarget
    data class Chart(override val chatId: String, val entryId: String, val blockIndex: Int) : ArtifactTarget
}

internal enum class HomeTab(val title: String, val searchHint: String) {
    CHATS("Chats", "Search chats"),
    ROUTINES("Routines", "Search routines"),
    SKILLS("Skills", "Search skills"),
}

internal data class Nav(
    val home: HomeTab = HomeTab.CHATS,
    val open: Open? = null, // null = at rest (Dashboard on unfolded Fold)
) : Serializable

/**
 * Bounded single return target for cross-Active links (never an unbounded history). [entry] is the detail the owner
 * went straight to from somewhere else. Back from it leaves [active], since what's above it was never on the way.
 * [cameFromEntry] is the same for [cameFrom].
 */
internal data class Open(
    val active: ActiveDest,
    val cameFrom: ActiveDest? = null,
    val entry: DetailDest? = null,
    val cameFromEntry: DetailDest? = null,
) : Serializable

internal sealed interface ActiveDest : Serializable {
    val detail: DetailDest?

    data class Chat(
        val rootId: String,
        override val detail: ChatDetail? = null,
        val replyToTriggerId: String? = null, // explicit trigger continuation target
    ) : ActiveDest

    data class Routine(val id: String, override val detail: RoutineDetail? = null) : ActiveDest
    /** One of a chat's watches, by itself. Within the chat it's in [ChatDetail.Watches]. */
    data class Watch(val chatId: String, val id: String) : ActiveDest { override val detail get() = null }
    /** One run of a routine, by itself. Beside its routine it's [RoutineDetail.Trigger]. */
    data class Result(val job: String, val id: String) : ActiveDest { override val detail get() = null }
    data class Skill(val slug: String) : ActiveDest { override val detail get() = null }
    data class NewSkill(val draftId: String) : ActiveDest { override val detail get() = null }
    data object Settings : ActiveDest { override val detail get() = null }
}

internal sealed interface DetailDest : Serializable { val up: DetailDest? }

internal sealed interface ChatDetail : DetailDest {
    override val up: ChatDetail?

    sealed interface OpensArtifact : ChatDetail
    sealed interface OpensScreen : ChatDetail
    sealed interface OpensSide : ChatDetail

    data object Board : OpensScreen { override val up: ChatDetail? get() = null }
    data class Worker(val chatId: String) : OpensArtifact, OpensScreen, OpensSide {
        override val up: ChatDetail get() = Board
    }
    /** folder == null is Files overview; "" is /work/<rootId>; otherwise relative subfolder. */
    data class Files(val folder: String? = null) : OpensArtifact {
        override val up: Files? get() = when {
            folder == null -> null
            folder.isEmpty() -> Files()
            else -> Files(folder.substringBeforeLast('/', ""))
        }
    }
    data class Call(val sourceChatId: String, val callId: String, override val up: Files? = null) : ChatDetail
    data class Tasks(
        val sourceChatId: String,
        val focusedId: String? = null,
        override val up: Files? = null,
    ) : ChatDetail
    data object Info : ChatDetail { override val up: ChatDetail? get() = null }
    data class Watches(val sourceChatId: String) : ChatDetail { override val up: ChatDetail? get() = null }
    data class Plan(val sourceChatId: String, override val up: Files? = null) : ChatDetail
    data class SideChats(val sourceChatId: String, override val up: Worker? = null) : OpensSide
    data class SideThread(
        val sourceChatId: String,
        val threadId: String,
        override val up: OpensSide? = null,
    ) : OpensArtifact, OpensScreen
    /** Which of the chat's tabs is showing is the browser's to know, so a card can change it while this is open. */
    data class Browser(val sourceChatId: String, override val up: ChatDetail? = null) : ChatDetail
    data class Screen(
        val sourceChatId: String,
        val sessionId: Long? = null,
        override val up: OpensScreen? = null,
    ) : ChatDetail
    data class Artifact(
        val target: ArtifactTarget,
        override val up: OpensArtifact? = null,
    ) : ChatDetail
}

internal sealed interface RoutineDetail : DetailDest {
    override val up: RoutineDetail? get() = null
    /** A run, by the id its trigger and its record share. Either may be all that's left of it. */
    data class Trigger(val id: String) : RoutineDetail
    data object Playbook : RoutineDetail
    data class File(val path: String) : RoutineDetail
    data object NewFile : RoutineDetail
}

internal fun Nav.selectHome(tab: HomeTab) = copy(home = tab)

/** From a list. Back returns there at once, also from a detail. */
internal fun Nav.open(dest: ActiveDest) = copy(open = Open(dest, entry = dest.detail))

/** From outside Helm, where there's no list to return to. Back goes up through what the detail belongs to. */
internal fun Nav.deepLink(dest: ActiveDest) = copy(open = Open(dest))

/** What a routine's notification opens: its run, beside the routine. */
internal fun routineLink(job: String, run: String?) = ActiveDest.Routine(job, run?.let { RoutineDetail.Trigger(it) })

/** Sideways, to [dest] in place of what's open. Back goes where it would have gone before. */
internal fun Nav.replace(dest: ActiveDest): Nav {
    val current = open ?: return open(dest)
    return copy(open = current.copy(active = dest, entry = dest.detail))
}

internal fun Nav.follow(dest: ActiveDest): Nav {
    val current = open ?: return open(dest)
    return when (dest.entityKey) {
        current.cameFrom?.entityKey -> open(dest)
        current.active.entityKey -> copy(open = current.at(dest))
        else -> copy(open = Open(dest, current.active, dest.detail, current.entry))
    }
}

/** Deeper than [Open.entry], the way in is still on the way back. Once it's closed or swapped for another, it no longer is. */
private fun Open.at(next: ActiveDest) = copy(active = next, entry = entry?.takeIf { it in next.chain })

internal fun Nav.showDetail(detail: DetailDest?): Nav {
    val current = open ?: return this
    val next = when (val a = current.active) {
        is ActiveDest.Chat -> {
            require(detail == null || detail is ChatDetail)
            a.copy(detail = detail)
        }
        is ActiveDest.Routine -> {
            require(detail == null || detail is RoutineDetail)
            a.copy(detail = detail)
        }
        else -> {
            require(detail == null)
            return this
        }
    }
    return copy(open = current.at(next))
}

internal fun Nav.closeDetail() = showDetail(null)

/** Out of what's open, whatever detail it has, to where it was opened from. */
internal fun Nav.leave(): Nav {
    val current = open ?: return this
    return copy(open = current.cameFrom?.let { Open(it, entry = current.cameFromEntry) })
}

/** Whether Back goes to where the owner came from, and not to what's above the detail. */
internal val Nav.backLeaves get() = open?.let { it.active.detail == null || it.active.detail == it.entry } == true

internal fun Nav.back(): Nav? {
    val current = open ?: return null
    return if (backLeaves) leave() else showDetail(current.active.detail?.up)
}

internal val ActiveDest.entityKey: String get() = when (this) {
    is ActiveDest.Chat -> "chat/$rootId"
    is ActiveDest.Routine -> "routine/$id"
    is ActiveDest.Watch -> "watch/$chatId/$id"
    is ActiveDest.Result -> "result/$job/$id"
    is ActiveDest.Skill -> "skill/$slug"
    is ActiveDest.NewSkill -> "new-skill/$draftId"
    ActiveDest.Settings -> "settings"
}

internal fun ChatDetail.source(root: String) = when (this) {
    ChatDetail.Board, ChatDetail.Info, is ChatDetail.Files -> root
    is ChatDetail.Worker -> chatId
    is ChatDetail.SideChats -> sourceChatId
    is ChatDetail.SideThread -> sourceChatId
    is ChatDetail.Call -> sourceChatId
    is ChatDetail.Tasks -> sourceChatId
    is ChatDetail.Watches -> sourceChatId
    is ChatDetail.Plan -> sourceChatId
    is ChatDetail.Browser -> sourceChatId
    is ChatDetail.Screen -> sourceChatId
    is ChatDetail.Artifact -> target.chatId
}

internal fun DetailDest.entityKey(owner: ActiveDest): String {
    val root = (owner as? ActiveDest.Chat)?.rootId
    return when (this) {
        ChatDetail.Board -> "board/$root"
        ChatDetail.Info -> "info/$root"
        is ChatDetail.Worker -> "worker/$root/$chatId"
        is ChatDetail.Files -> "files/$root/" + (folder?.let { "folder/$it" } ?: "overview")
        is ChatDetail.SideChats -> "sides/$sourceChatId"
        is ChatDetail.SideThread -> "side/$sourceChatId/$threadId"
        is ChatDetail.Call -> "call/$sourceChatId/$callId"
        is ChatDetail.Tasks -> "tasks/$sourceChatId/$focusedId"
        is ChatDetail.Watches -> "watches/$sourceChatId"
        is ChatDetail.Plan -> "plan/$sourceChatId"
        is ChatDetail.Browser -> "browser/$sourceChatId"
        is ChatDetail.Screen -> "screen/$sourceChatId/$sessionId"
        is ChatDetail.Artifact -> "artifact/${target.chatId}/$target"
        is RoutineDetail.Trigger -> "${owner.entityKey}/trigger/$id"
        RoutineDetail.Playbook -> "${owner.entityKey}/playbook"
        is RoutineDetail.File -> "${owner.entityKey}/file/$path"
        RoutineDetail.NewFile -> "${owner.entityKey}/new-file"
    }
}

internal val ActiveDest.chain get() = generateSequence(detail) { it.up }
internal val Nav.destinations get() = listOfNotNull(open?.active, open?.cameFrom)
internal fun Nav.chatIds() = buildSet {
    for (chat in destinations.filterIsInstance<ActiveDest.Chat>()) {
        add(chat.rootId)
        chat.chain.filterIsInstance<ChatDetail>().forEach { add(it.source(chat.rootId)) }
    }
}
