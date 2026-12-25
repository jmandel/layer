package dev.mandel.layer.helm

import android.content.Context
import java.io.File

/**
 * Guides the agent reads when a job needs them, so its instructions stay
 * short. Some come with the app (assets/skills); the rest it wrote itself.
 * The first line says when to use one.
 */
class Skills(private val ctx: Context) {
    data class Skill(val name: String, val about: String, val own: Boolean)

    private val dir = File(ctx.filesDir, "skills").apply { mkdirs() }

    fun all(): List<Skill> {
        val own = dir.listFiles { f -> f.extension == "md" }.orEmpty().map { Skill(it.nameWithoutExtension, first(it.readText()), true) }
        val built = ctx.assets.list("skills").orEmpty().map { it.removeSuffix(".md") }.filter { n -> own.none { it.name == n } }
            .map { Skill(it, first(asset(it)), false) }
        return (built + own).sortedBy { it.name }
    }

    /** [without]: guides to something this chat can't use. */
    fun index(without: Set<String> = emptySet()): String = all().filter { it.name !in without }.joinToString("\n") { "- ${it.name}: ${it.about}" }

    fun builtin(name: String): String? = runCatching { asset(clean(name)) }.getOrNull()

    fun read(name: String): String? {
        val n = clean(name)
        val f = File(dir, "$n.md")
        return if (f.exists()) f.readText() else runCatching { asset(n) }.getOrNull()
    }

    fun save(name: String, text: String): String {
        val n = clean(name)
        if (n.isEmpty() || text.isBlank()) return "error: a skill needs a name and text"
        File(dir, "$n.md").writeText(text.trim().take(MAX) + "\n")
        return "saved"
    }

    /** The agent's own skills and when each was last changed. */
    fun own(): Map<String, Long> = dir.listFiles { f -> f.extension == "md" }.orEmpty().associate { it.nameWithoutExtension to it.lastModified() }

    fun put(name: String, text: String, at: Long) {
        val f = File(dir, "${clean(name)}.md")
        f.writeText(text)
        f.setLastModified(at)
    }

    fun delete(name: String) = File(dir, "${clean(name)}.md").delete()

    private fun asset(name: String) = ctx.assets.open("skills/$name.md").bufferedReader().use { it.readText() }

    companion object {
        private const val MAX = 12_000
        internal fun clean(name: String) = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(48)
        private fun first(text: String) = text.lineSequence().first().trim().take(200)
    }
}
