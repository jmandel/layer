package dev.mandel.layer.helm.web

import dev.mandel.layer.helm.ChatDb
import dev.mandel.layer.helm.Entry
import dev.mandel.layer.helm.Run
import dev.mandel.layer.helm.all
import dev.mandel.layer.helm.count
import dev.mandel.layer.helm.transact
import dev.mandel.layer.helm.usedIn
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** What the owner says, through the chat, by giving back a page Helm had handed over. */
internal const val HANDED_BACK = "Done, back to you."
internal const val HANDOFF_NEEDS_REASON = "Say what the owner should do"

/** A page put in the thread, under the step [entryId]. [url] and [title] are the page's own, as they were then. */
internal data class TabCard(
    val id: String, val chatId: String, val entryId: String, val tabId: String, val kind: Kind,
    val note: String, val url: String, val title: String, val guest: Boolean, val createdAt: Long,
) {
    enum class Kind { REVIEW, HANDOFF }
}

internal enum class TabCardStatus(val label: String?) {
    NeedsYou("Needs you"), You("You're in control"), Live("Live"), Reopens("Reopens page"), Open(null)
}

/** How a card's page stands now. [tab] is null once it's closed, and [run] is what's going on in its chat. */
internal fun tabCardStatus(tab: BrowserTabSummary?, run: Run?): TabCardStatus = when {
    tab == null -> TabCardStatus.Reopens
    !tab.handoffReason.isNullOrBlank() -> TabCardStatus.NeedsYou
    tab.taken -> TabCardStatus.You
    tab.asleep || tab.crashed -> TabCardStatus.Reopens
    tab.usedIn(run) -> TabCardStatus.Live
    else -> TabCardStatus.Open
}

/** Where the page really is, and never what a model called it. */
internal fun cardHost(url: String): String =
    runCatching { URI(url).host }.getOrNull()?.removePrefix("www.").orEmpty().ifBlank { "Web page" }

/** [full] only for the newest card of its tab. The earlier ones are a line each. */
internal data class PlacedTabCard(val card: TabCard, val full: Boolean)

/** Cards by the entry they're drawn under: their step, and once there's an answer, the end of that. As files are. */
internal fun tabCardRows(path: List<Entry>, cards: List<TabCard>): Map<String, List<PlacedTabCard>> {
    if (cards.isEmpty()) return emptyMap()
    val byStep = cards.groupBy { it.entryId }
    val shown = path.flatMap { byStep[it.id].orEmpty() }
    val newest = shown.groupBy { it.tabId }.mapValues { (_, same) -> same.last().id }
    return buildMap {
        var start = 0
        for (i in path.indices) {
            if (i < path.lastIndex && path[i + 1].kind != Entry.Kind.OWNER) continue
            val turn = path.subList(start, i + 1)
            start = i + 1
            val answered = turn.any { it.kind == Entry.Kind.SAY }
            for (step in turn) {
                val placed = byStep[step.id]?.map { PlacedTabCard(it, newest[it.tabId] == it.id) } ?: continue
                val row = if (answered) path[i].id else step.id
                put(row, get(row).orEmpty() + placed)
            }
        }
    }
}

/**
 * The tab to open the browser on: the one that was tapped, a handoff not seen yet, the last one looked at, or the last
 * one used. It's asked only when nothing is showing, so what arrives later never takes the page away from the owner.
 */
internal fun pickTab(tabs: List<BrowserTabSummary>, tapped: String? = null): String? {
    val open = tabs.filterNot { it.crashed }.ifEmpty { tabs }
    return (tabs.firstOrNull { it.id == tapped }
        ?: open.filter { it.handoffAt > it.viewedAt }.maxByOrNull { it.handoffAt }
        ?: open.filter { it.viewedAt > 0 }.maxByOrNull { it.viewedAt }
        ?: open.maxByOrNull { it.usedAt })?.id
}

/** A tab and what it opened change hands together. */
internal fun controlGroup(tabs: Collection<BrowserTabSummary>, id: String): Set<String> {
    val byId = tabs.associateBy { it.id }
    val seen = mutableSetOf<String>()
    var root = byId[id] ?: return emptySet()
    while (seen.add(root.id)) root = byId[root.openerId] ?: break
    val group = linkedSetOf(root.id)
    val waiting = ArrayDeque(listOf(root.id))
    while (waiting.isNotEmpty()) {
        val opener = waiting.removeFirst()
        for (tab in tabs) if (tab.openerId == opener && group.add(tab.id)) waiting += tab.id
    }
    return group
}

/** Giving a page back answers a handoff, unless Helm is at work already or waits for another answer. */
internal fun resumesAfterReturn(handedOff: Boolean, working: Boolean, asking: Boolean) = handedOff && !working && !asking

/** What's kept of a tab: enough to open it again, and who had it. A loan isn't kept. */
internal fun BrowserTabSummary.kept() = BrowserTabSummary(
    id, chatId, url, title, loading = false, ownerControl = taken, handoffReason = handoffReason,
    usedAt = usedAt, asleep = true, viewedAt = viewedAt, handoffAt = handoffAt, position = position,
)

/** The tabs of the saved browser, and the cards. Not for the main thread, except [save]. */
internal class BrowserTabStore(private val db: ChatDb) {
    private val changes = MutableStateFlow(0L)
    /** Counts up when cards come or go. */
    val revision = changes.asStateFlow()
    private val waiting = AtomicReference<List<BrowserTabSummary>?>()

    fun changed() = changes.update { it + 1 }

    fun load(): List<BrowserTabSummary> = db.db {
        all("""select tab_id,chat_id,url,title,position,used_at,viewed_at,owner_control,handoff_reason,handoff_at
            from browser_tabs where chat_id in (select id from chats) order by position,rowid""") {
            BrowserTabSummary(getString(0), getString(1), getString(2), getString(3), loading = false,
                position = getInt(4), usedAt = getLong(5), viewedAt = getLong(6), ownerControl = getInt(7) != 0,
                handoffReason = getString(8), handoffAt = getLong(9), asleep = true)
        }
    }

    /** Soon has these there and no others. Several in a row are written once. */
    fun save(tabs: List<BrowserTabSummary>) {
        if (waiting.getAndSet(tabs) != null) return
        runCatching { db.later(DELAY_MS) { waiting.getAndSet(null)?.let(::write) } }
    }

    /** A chat may have been deleted since, and nothing of it is to come back. */
    fun write(tabs: List<BrowserTabSummary>) = db.db {
        transact {
            delete("browser_tabs", null, null)
            for (tab in tabs) execSQL("""insert or replace into browser_tabs(tab_id,chat_id,url,title,position,used_at,
                viewed_at,owner_control,handoff_reason,handoff_at)
                select ?,?,?,?,?,?,?,?,?,? where exists (select 1 from chats where id=?)""",
                arrayOf<Any?>(tab.id, tab.chatId, tab.url, tab.title, tab.position, tab.usedAt, tab.viewedAt,
                    if (tab.ownerControl) 1 else 0, tab.handoffReason, tab.handoffAt, tab.chatId))
        }
    }

    fun cards(chatId: String): List<TabCard> = db.db {
        all("""select id,entry_id,tab_id,kind,note,url,title,guest,created_at from tab_cards
            where chat_id=? order by created_at,rowid""", chatId) {
            TabCard(getString(0), chatId, getString(1), getString(2), TabCard.Kind.valueOf(getString(3)),
                getString(4), getString(5), getString(6), getInt(7) != 0, getLong(8))
        }
    }

    /** One for each tab in a step. A later one takes the place of the first. */
    fun add(card: TabCard) {
        db.db {
            check(count("select count(*) from chats where id=?", card.chatId) > 0) { "Chat deleted" }
            transact {
                delete("tab_cards", "chat_id=? and entry_id=? and tab_id=?", arrayOf(card.chatId, card.entryId, card.tabId))
                execSQL("""insert into tab_cards(id,chat_id,entry_id,tab_id,kind,note,url,title,guest,created_at)
                    values(?,?,?,?,?,?,?,?,?,?)""", arrayOf<Any?>(card.id, card.chatId, card.entryId, card.tabId,
                    card.kind.name, card.note, card.url, card.title, if (card.guest) 1 else 0, card.createdAt))
            }
        }
        changed()
    }

    /** With the browser's data go the tabs, and the cards that would open them again. */
    fun clear() {
        waiting.set(null)
        db.db { transact { delete("browser_tabs", null, null); delete("tab_cards", null, null) } }
        changed()
    }

    private companion object { const val DELAY_MS = 500L }
}
