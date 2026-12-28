package dev.mandel.layer.helm

import org.json.JSONArray
import org.json.JSONObject

internal data class Checklist(val steps: List<Step>) {
    data class Step(val text: String, val done: Boolean = false)

    val currentIndex = steps.indexOfFirst { !it.done }
    val current = steps.getOrNull(currentIndex)
    val active get() = current != null
    val completed = steps.count { it.done }
    val progress get() = "$completed/${steps.size}"

    companion object {
        const val KEY = "plan"

        private fun invalid(reason: String): Nothing = throw IllegalArgumentException(
            """"plan" is the owner's checklist: [{text, done?}], 1–12 steps. $reason Use scratch.remove("plan") to clear or another key for other data."""
        )

        /** ScratchStore has already checked plain JSON, including duplicate keys. */
        fun parse(json: String): Checklist {
            val array = runCatching { JSONArray(json) }.getOrNull() ?: invalid("Expected an array.")
            if (array.length() !in 1..12) invalid("Expected 1–12 steps.")
            return Checklist(List(array.length()) { i ->
                val at = "Step ${i + 1}"
                val step = array.opt(i) as? JSONObject ?: invalid("$at must be an object.")
                val extra = step.keys().asSequence().firstOrNull { it != "text" && it != "done" }
                if (extra != null) invalid("$at has unknown field ${JSONObject.quote(extra.take(60))}.")
                val text = step.opt("text") as? String ?: invalid("$at needs a text string.")
                if (text.isBlank() || text.length > 120 || text.any { it.isISOControl() || it == '\u2028' || it == '\u2029' })
                    invalid("$at text must be nonblank, single-line, at most 120 characters and free of controls.")
                val done = if (!step.has("done")) false else step.opt("done") as? Boolean
                    ?: invalid("$at done must be true or false.")
                Step(text, done)
            })
        }
    }
}
