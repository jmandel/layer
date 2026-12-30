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

    fun cutOff(doing: String?, did: String?, printed: String) =
        progress(doing, did) + " What was on keep is gone." + if (printed.isEmpty()) "" else "\n$printed"

    fun progress(doing: String?, did: String?) = last(did) + if (doing == null) "" else
        " It was in the middle of $doing, which may or may not have gone through: check before you do it again."

    private fun last(did: String?) = if (did == null) "" else " The last thing it did: $did."

    /** Never echo typed text, URLs, commands or other arguments into a receipt. */
    fun step(what: String, a: JSONObject): String? = when (what) {
        "webSearch" -> "web.search"
        "web" -> dev.mandel.layer.helm.web.WebTools.stepLabel(a)
        "schedule" -> when (val action = a.optString("action")) {
            "add", "pause", "resume", "remove", "runNow", "wait", "cancelWait" -> "schedule.$action"
            else -> null
        }
        "act" -> when (a.optString("action")) {
            "type", "enter" -> "ui.type"
            "up", "down", "left", "right" -> "ui.scroll"
            else -> "ui.act"
        }
        "scratch" -> if (a.optString("action") in setOf("put", "remove")) "scratch" else null
        "http" -> if (a.has("saveTo")) "http.saveTo" else "http"
        "notify", "ask", "sh", "linux", "write", "copy", "learn", "note" -> what
        "shs" -> "sh"
        "tapAt", "point" -> "ui.tap"
        "capture", "scroll", "keys", "setText", "paste", "key", "open", "drag", "back" -> "ui.$what"
        else -> null
    }
}
