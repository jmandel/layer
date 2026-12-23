package dev.mandel.layer.helm

import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.ToolUse
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A chat as a model gets it. [sees]: whether one takes pictures. [linux]: whether there's one to find files in. */
class History(private val chats: Chats, private val sees: (ModelChoice) -> Boolean, private val linux: () -> Boolean) {
    /** The branch as the model gets it, and the ids of the pictures it refers to, in order. */
    fun of(c: Chat): Pair<List<ChatMessage>, List<String>> {
        val path = c.path
        val tools = path.filter { it.kind == Entry.Kind.TOOL }
        // Results stay whole, so each request begins exactly like the last and the provider's cache holds.
        // Only when they'd outgrow the model are the older half cleared, in one go.
        val small = c.model.onPhone
        val cleared = cleared(tools, if (small) SMALL_RESULTS_MAX else RESULTS_MAX)
        val sees = sees(c.model)
        val given = if (!sees) emptyList() else path.flatMap { e -> e.files.flatMap { a -> List(a.pictures) { a.picture(it) } } }
            .filter { chats.pictureFile(it).exists() }.takeLast(if (small) 1 else GIVEN_PICTURES)
        val pictures = given + if (!sees) emptyList() else tools.flatMap { it.tool!!.pictures }.filter { chats.pictureFile(it).exists() }.takeLast(if (small) 1 else PICTURES)
        val out = ArrayList<ChatMessage>()
        var i = 0
        while (i < path.size) {
            val e = path[i]
            if (e.kind == Entry.Kind.OWNER) {
                val at = "(" + SimpleDateFormat("EEE d MMM yyyy, HH:mm zzz", Locale.US).format(Date(e.at)) + ") "
                out += ChatMessage.User(
                    at + e.text + about(e.files, sees) + if (e.seen.isEmpty()) "" else "\n\n(On the owner's own screen when they asked this:\n" + e.seen + ")",
                    e.files.flatMap { a -> List(a.pictures) { a.picture(it) } }.map(pictures::indexOf).filter { it >= 0 },
                )
                i++
                continue
            }
            if (e.turn.isEmpty()) { i++; continue } // a problem: shown to the owner only
            var j = i
            while (j < path.size && path[j].turn == e.turn) j++
            val turn = path.subList(i, j)
            // One still being written when Helm was closed was never made, and what goes with the turn would name it.
            val calls = turn.filter { it.kind == Entry.Kind.TOOL && !(it.tool!!.output.isEmpty() && !isJson(it.tool.args)) }
            val whole = calls.size == turn.count { it.kind == Entry.Kind.TOOL }
            out += ChatMessage.Assistant(
                turn.filter { it.kind == Entry.Kind.SAY }.joinToString("\n\n") { it.text },
                calls.map { ToolUse(it.tool!!.callId, it.tool.name, it.tool.args.takeIf(::isJson) ?: "{}") },
                e.carry?.takeIf { whole && e.model.isNotEmpty() && lastModel(path) == e.model },
            )
            for (k in calls) {
                val all = k.tool!!.output.ifEmpty { "Cut off before it finished." }
                val o = if (small && all.length > SMALL_RESULT) all.take(SMALL_RESULT) + "\n(the rest is left out)" else all
                out += ChatMessage.ToolResult(k.tool.callId, k.tool.name, if (k.id !in cleared || o.length <= OLD_RESULT) o else o.take(OLD_RESULT) + "\n(cleared to save space; run it again if you need the rest)")
            }
            val seen = calls.flatMap { it.tool!!.pictures }.map(pictures::indexOf).filter { it >= 0 }
            if (seen.isNotEmpty()) out += ChatMessage.User(if (seen.size == 1) "The picture you took:" else "The pictures you took, in order:", seen)
            i = j
        }
        return out.filterNot { it is ChatMessage.Assistant && it.text.isEmpty() && it.calls.isEmpty() } to pictures
    }

    private fun cleared(tools: List<Entry>, max: Int): Set<String> {
        var size = 0
        var from = 0 // everything before this is cleared
        for (i in tools.indices) {
            size += tools[i].tool!!.output.length
            if (size > max) {
                val keep = (i - from) / 2
                from = i - keep
                size = tools.subList(from, i + 1).sumOf { it.tool!!.output.length }
            }
        }
        return tools.take(from).map { it.id }.toSet()
    }

    private fun lastModel(path: List<Entry>) = path.lastOrNull { it.model.isNotEmpty() }?.model

    private fun isJson(s: String) = runCatching { JSONObject(s) }.isSuccess

    /** What the model is told about the files with a message. */
    private fun about(files: List<Attached>, sees: Boolean): String = files.joinToString("") { a ->
        val f = chats.attachment(a.id)
        if (!f.exists()) return@joinToString "\n\n(Attached: ${a.name}. It's on the owner's other phone, not this one.)"
        val shown = when {
            a.pictures == 0 -> ""
            !sees -> ". You can't see pictures with this model"
            a.pages > a.pictures -> ". The first ${a.pictures} of its ${a.pages} pages are shown"
            else -> ". Shown here"
        }
        val text = if (a.isText && a.size <= INLINE_TEXT) runCatching { ":\n" + f.readText() }.getOrDefault("") else ""
        val places = a.path + if (linux()) ", in Linux ${a.inShell}" else ""
        "\n\n(Attached: ${a.name}, ${a.mime}, ${Attached.sizeText(a.size)}, saved for your tools as $places$shown)$text"
    }

    private companion object {
        const val RESULTS_MAX = 300_000 // characters, about 90,000 tokens
        const val SMALL_RESULTS_MAX = 20_000 // for models on the phone
        const val SMALL_RESULT = 6_000
        const val OLD_RESULT = 400
        const val GIVEN_PICTURES = 8 // of the owner's
        const val INLINE_TEXT = 8_000L
        const val PICTURES = Agent.PER_PROGRAM
    }
}
