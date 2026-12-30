package dev.mandel.layer.helm

import android.util.JsonReader
import android.util.JsonToken
import dev.mandel.layer.client.inference.ToolDef
import java.io.StringReader
import java.text.Normalizer

internal data class Option(val label: String, val description: String? = null, val recommended: Boolean = false)

internal data class Question(val question: String, val options: List<Option>, val multiSelect: Boolean = false) {
    fun fallback() = buildString {
        append(question)
        if (multiSelect) append("\nChoose all that apply")
        for (o in options) {
            append("\n- ").append(o.label)
            if (o.recommended) append(" (Recommended)")
            o.description?.let { append(" — ").append(it) }
        }
    }

    fun answer(a: Selection): String? {
        if (a.skipped) return if (a.selected.isEmpty()) "Skipped" else null
        if (a.selected.isEmpty() || (!multiSelect && a.selected.size > 1)) return null
        if (a.selected.any { it !in 0..options.size }) return null
        return a.selected.sorted().map { i ->
            if (i < options.size) options[i].label else {
                if (a.other.isBlank() || a.other.codePointCount(0, a.other.length) > Questions.OTHER_LIMIT) return null
                "Other: " + a.other.trim()
            }
        }.joinToString("\n") { if (multiSelect) "- $it" else it }
    }
}

/** The last index, just beyond the named options, is Other. */
internal data class Selection(val selected: Set<Int> = emptySet(), val other: String = "", val skipped: Boolean = false)

internal data class Questions(val items: List<Question>) {
    val first get() = items.first().question
    val title get() = if (items.size == 1) first else "${items.size} questions · $first"
    val fallback get() = items.joinToString("\n\n") { it.fallback() }

    fun reply(answers: List<Selection>): String? {
        if (answers.size != items.size || answers.all { it.skipped }) return null
        return items.mapIndexed { i, q -> q.question + "\n" + (q.answer(answers[i]) ?: return null) }.joinToString("\n\n")
    }

    /** Only the first model turn following an owner reply can trigger this. */
    fun repeats(path: List<Entry>, turn: String): Boolean {
        val end = path.indexOfLast { it.turn != turn }
        if (end < 0) return false
        val reply = path[end].takeIf { it.kind == Entry.Kind.OWNER } ?: return false
        val previous = path.subList(0, end).terminalQuestion()?.tool?.questions ?: return false
        val answered = previous.items.all { reply.text.contains(it.question + "\n") } &&
            reply.text.lineSequence().none { it == "Skipped" }
        return !answered && items.map { key(it.question) }.toSet() == previous.items.map { key(it.question) }.toSet()
    }

    companion object {
        const val NAME = "ask_user"
        const val RECEIPT = "Question presented. The owner's reply will come as a new message."
        const val OTHER_LIMIT = 2000
        val TOOL = ToolDef(NAME,
            "Ask the owner to choose between meaningful alternatives or confirm a required attestation, commitment, or action before proceeding (such as hazmat/legal acknowledgments, purchases, or bookings). This ends the run. Their reply comes as a new message. Call this tool alone. Don't ask about routine steps or information you can find yourself. Use ordinary text for open-ended questions.",
            """
            {
              "type":"object","additionalProperties":false,"required":["questions"],
              "properties":{
                "questions":{"type":"array","minItems":1,"maxItems":4,"items":{
                  "type":"object","additionalProperties":false,"required":["question","options"],
                  "properties":{
                    "question":{"type":"string","minLength":1,"maxLength":240,"description":"A self-contained question in plain language."},
                    "options":{"type":"array","minItems":2,"maxItems":4,"items":{
                      "type":"object","additionalProperties":false,"required":["label"],
                      "properties":{
                        "label":{"type":"string","minLength":1,"maxLength":60},
                        "description":{"type":"string","minLength":1,"maxLength":160,"description":"The practical difference this choice makes."},
                        "recommended":{"type":"boolean","default":false,"description":"Mark a choice you prefer for a clear reason. At most one for single-select."}
                      }
                    }},
                    "multiSelect":{"type":"boolean","default":false,"description":"Allow more than one choice."}
                  }
                }}
              }
            }
            """.trimIndent().lines().joinToString("") { it.trim() })

        private fun key(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC)
            .trim().replace(Regex("[\\s\\p{Z}]+"), " ").uppercase().lowercase()

        fun parse(args: String): Questions {
            require(args.length <= 16384 && args.toByteArray().size <= 16384) { "ask_user exceeds 16 KiB" }
            return JsonReader(StringReader(args)).use { reader ->
                var questions: List<Question>? = null
                reader.fields { name ->
                    require(name == "questions") { "Unknown property $name" }
                    questions = reader.array(1..4, "questions") { reader.question() }
                }
                require(reader.peek() == JsonToken.END_DOCUMENT)
                val items = requireNotNull(questions) { "Missing questions" }
                require(items.distinctBy { key(it.question) }.size == items.size) { "Questions must be distinct" }
                Questions(items)
            }
        }

        private fun JsonReader.fields(read: (String) -> Unit) {
            beginObject()
            val seen = mutableSetOf<String>()
            while (hasNext()) {
                val name = nextName()
                require(seen.add(name)) { "Duplicate property $name" }
                read(name)
            }
            endObject()
        }

        private fun <T> JsonReader.array(range: IntRange, name: String, read: () -> T): List<T> {
            beginArray()
            val items = mutableListOf<T>()
            while (hasNext() && items.size < range.last) items += read()
            require(!hasNext() && items.size in range) { "Expected $range $name" }
            endArray()
            return items
        }

        private fun JsonReader.text(name: String, max: Int): String {
            require(peek() == JsonToken.STRING) { "$name must be text" }
            return nextString().trim().also {
                require(it.codePointCount(0, it.length) in 1..max) { "$name needs 1–$max characters" }
            }
        }

        private fun JsonReader.question(): Question {
            var text: String? = null
            var options: List<Option>? = null
            var multi = false
            fields { name ->
                when (name) {
                    "question" -> text = text(name, 240)
                    "multiSelect" -> multi = nextBoolean()
                    "options" -> options = array(2..4, "options") { option() }
                    else -> error("Unknown question property $name")
                }
            }
            val choices = requireNotNull(options) { "Missing options" }
            require(choices.distinctBy { key(it.label) }.size == choices.size) { "Option labels must be distinct" }
            require(multi || choices.count { it.recommended } <= 1) { "Recommend at most one single-select option" }
            return Question(requireNotNull(text) { "Missing question" }, choices, multi)
        }

        private fun JsonReader.option(): Option {
            var label: String? = null
            var description: String? = null
            var recommended = false
            fields { name ->
                when (name) {
                    "label" -> label = text(name, 60)
                    "description" -> description = text(name, 160)
                    "recommended" -> recommended = nextBoolean()
                    else -> error("Unknown option property $name")
                }
            }
            val value = requireNotNull(label) { "Missing label" }
            val normalized = key(value)
            require(!normalized.matches(Regex("other( ?\\.\\.\\.)?|skip")) &&
                !normalized.contains(Regex("\\( *recommended *\\)$"))) { "Helm supplies Other, Skip and recommendation captions" }
            return Option(value, description, recommended)
        }
    }
}
