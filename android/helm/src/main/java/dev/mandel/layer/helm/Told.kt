package dev.mandel.layer.helm

import org.json.JSONObject

/** What the model is told of a step the owner cut in on. */
internal object Told {
    /** Never begun. */
    fun skipped(why: String) = "Skipped: $why."

    /** Ended between two steps, so everything it did is known. */
    fun halted(did: String?) = "Stopped here, before its next step: the owner sent a message. What it did so far stands." + last(did)

    /** Ended in the middle of one. */
    fun cut(why: String) = "Cut off: $why while this ran. What it did before that stands."

    /** How far that got: the step it was on, or the last it finished, and what it printed. */
    fun cutOff(doing: String?, did: String?, printed: String) =
        (if (doing == null) last(did) else " It was in the middle of $doing, which may or may not have gone through: check before you do it again.") + " What was on keep is gone." +
            if (printed.isEmpty()) "" else "\n$printed"

    private fun last(did: String?) = if (did == null) "" else " The last thing it did: $did."

    /** One of a program's calls, much as the program wrote it. Null for those that only read. */
    fun step(what: String, a: JSONObject): String? = when (what) {
        "nodes", "item", "again", "scale", "see", "look", "ocr", "lookAt", "read", "apps", "guide", "db" -> null
        "schedule" -> if (a.optString("action") in setOf("list", "get")) null else call("schedule." + a.optString("action"), a.optString("id"))
        "notify", "ask" -> what
        "sh" -> call("sh", a.optString("command"))
        "shs" -> call("sh", a.optJSONArray("commands")?.join(", ").orEmpty())
        "linux" -> call("linux", a.optString("command"))
        "http" -> call("http", a.optString("url"))
        "write" -> call("write", a.optString("path"))
        "copy" -> call("copy", a.optString("from") + ", " + a.optString("to"))
        "learn" -> call("learn", a.optString("name"))
        "note" -> call("note", a.optString("text"))
        "act" -> when (val way = a.optString("action")) {
            "up", "down", "left", "right" -> call("ui.scroll", way)
            "type", "enter" -> call("ui.type", a.optString("arg"))
            else -> call("ui.$way", a.optString("arg"))
        }
        "tapAt", "point" -> call("ui.tap", a.optString("x") + ", " + a.optString("y"))
        "scroll" -> call("ui.scroll", a.optString("direction"))
        "keys" -> call("ui.keys", a.optString("text"))
        "key" -> call("ui.key", a.optString("name"))
        "open" -> call("ui.open", a.optString("target").ifEmpty { a.optString("app") })
        else -> call("ui.$what", "")
    }

    private fun call(name: String, with: String) = "$name(${with.replace(Regex("\\s+"), " ").trim().let { if (it.length > 100) it.take(100) + "…" else it }})"
}
