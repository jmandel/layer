package dev.mandel.layer.helm

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest

internal const val CHART_DATA_LIMIT = 2 * 1024 * 1024
private const val SPEC_LIMIT = 64 * 1024

internal fun isVegaLiteLanguage(language: String?) = language?.lowercase() in listOf("vega-lite", "vegalite", "vl")

private fun descriptor(text: String): JSONObject {
    require(text.length <= SPEC_LIMIT && text.toByteArray().size <= SPEC_LIMIT) { "Keep the chart spec under 64 KiB." }
    return JSONObject(text)
}

internal fun extractVegaSummary(specText: String): String = runCatching {
    val spec = descriptor(specText)
    val title = spec.optJSONObject("title")?.opt("text") ?: spec.opt("title")
    val label = when (title) {
        is JSONArray -> title.optString(0)
        is String -> title
        else -> ""
    }.ifBlank { spec.optString("description") }.trim().replace(Regex("\\s+"), " ").take(100)
    if (label.isBlank()) "Chart" else "Chart: $label"
}.getOrDefault("Chart")

internal data class ChartDataSource(
    val branch: List<Entry> = emptyList(),
    val scratch: (String) -> String? = { null },
    val read: (Attached) -> ByteArray = { error("File unavailable") },
)

internal data class ResolvedChartSpec(val spec: JSONObject, val datasets: Map<String, String>, val contentHash: String)

private fun walkData(value: Any?, depth: Int = 0, inline: (Any) -> Unit = {}, visit: (JSONObject, String) -> Unit) {
    require(depth < 80) { "Chart nesting is too deep." }
    when (value) {
        is JSONArray -> for (i in 0 until value.length()) walkData(value.get(i), depth + 1, inline, visit)
        is JSONObject -> for (key in value.keys().asSequence().toList().sorted()) {
            val child = value.get(key)
            if (key == "data" && child is JSONObject) {
                child.opt("values")?.let(inline)
                val rows = child.optJSONArray("values")
                require((rows?.length() ?: 0) <= 10000) { "Use at most 10,000 rows." }
                if (child.has("url")) visit(child, child.getString("url"))
                else if (!child.has("values") && child.has("name")) visit(child, child.getString("name"))
            } else if (key == "datasets" && child is JSONObject) {
                inline(child)
                for (name in child.keys()) require((child.optJSONArray(name)?.length() ?: 0) <= 10000) {
                    "Use at most 10,000 rows."
                }
            } else walkData(child, depth + 1, inline, visit)
        }
    }
}

internal fun ResolvedChartSpec.dataPreview(): String {
    val chunks = mutableListOf<String>()
    walkData(spec, inline = { chunks.add(it.toString()) }) { _, _ -> }
    for ((key, text) in datasets) {
        val preview = if (text.length <= 65536) text else text.take(65536) + "\n… (preview truncated)"
        chunks.add("$key\n$preview")
    }
    return chunks.joinToString("\n\n").ifEmpty { "No source rows. This chart generates its data." }
}

internal fun chartScratchRefs(text: String): List<String> {
    if (!text.contains("```") && !text.contains("~~~")) return emptyList()
    val refs = linkedSetOf<String>()
    parseMarkdown(text).asSequence().filterIsInstance<Block.Code>().filter {
        it.closed && isVegaLiteLanguage(it.language)
    }.take(6).forEach { block ->
        runCatching {
            walkData(descriptor(block.text)) { _, ref ->
                if (ref.startsWith("scratch:") && ref.length > 8 && refs.size < 8) refs.add(ref)
            }
        }
    }
    return refs.toList()
}

internal fun freezeChartData(
    chat: Chat, entry: Entry, read: (Chat, String) -> String?, deliver: (String, ByteArray) -> Attached,
): List<Attached> {
    if (entry.kind != Entry.Kind.SAY) return emptyList()
    val branch by lazy { chat.copy(leaf = entry.id) }
    return chartScratchRefs(entry.text).mapNotNull { ref ->
        // An unavailable dataset must not roll back the assistant's answer.
        runCatching {
            val bytes = read(branch, ref.removePrefix("scratch:"))?.toByteArray() ?: return@mapNotNull null
            if (bytes.size <= CHART_DATA_LIMIT) deliver(ref, bytes) else null
        }.getOrNull()
    }
}

private fun canonical(value: Any?): String = when (value) {
    is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
        JSONObject.quote(it) + ":" + canonical(value.get(it))
    }
    is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
    is String -> JSONObject.quote(value)
    else -> value.toString()
}

private fun digest(parts: List<ByteArray>): String {
    val hash = MessageDigest.getInstance("SHA-256")
    for (part in parts) {
        hash.update("${part.size}:".toByteArray())
        hash.update(part)
    }
    return hash.digest().joinToString("") { "%02x".format(it) }
}

internal fun chartCacheKey(contentHash: String, themeKey: String, widthBucket: Int, fontScale: Float, rendererVersion: Int = 1) =
    digest(listOf(contentHash, themeKey, widthBucket, fontScale, rendererVersion).map { it.toString().toByteArray() })

internal fun resolveVegaSpec(rawSpec: String, source: ChartDataSource): Result<ResolvedChartSpec> = runCatching {
    val spec = descriptor(rawSpec)
    val datasets = linkedMapOf<String, String>()
    val parts = mutableListOf<ByteArray>()
    val bound = mutableMapOf<Pair<String, String>, Pair<String, JSONObject>>()
    walkData(spec) { data, ref ->
        val format = data.optJSONObject("format") ?: JSONObject()
        if (!data.has("url") && ':' !in ref && !ref.startsWith("//")) return@walkData
        val (name, resolvedFormat) = bound.getOrPut(ref to canonical(format)) {
            require(bound.size < 8) { "Use at most eight chart datasets." }
            val scratch = ref.startsWith("scratch:")
            val file = when {
                scratch -> source.branch.lastOrNull()?.files?.find { it.purpose == FilePurpose.CHART_DATA && it.ref == ref }
                ref.startsWith("file:") || parseHelmFileLink(ref) != null -> {
                    val id = parseHelmFileLink(ref) ?: ref.removePrefix("file:")
                    val files = source.branch.asReversed().flatMap { it.files }.filter { it.purpose != FilePurpose.CHART_DATA }
                    files.find { it.id == id } ?: files.find { ref.startsWith("file:") && it.name == id }
                        ?: error("Attach $id before this chart.")
                }
                else -> error("Offline chart. Use scratch:<key>, file:<name> or helm:file/<id> instead of ${ref.take(60)}.")
            }
            val type = if (scratch) "json" else file!!.name.substringAfterLast('.').lowercase()
            require(type in listOf("json", "csv", "tsv")) { "Use a JSON, CSV or TSV file." }
            require((file?.size ?: 0) <= CHART_DATA_LIMIT) { "Dataset exceeds 2 MiB." }
            val bytes = if (file != null) source.read(file) else
                source.scratch(ref.removePrefix("scratch:"))?.toByteArray() ?: error("No data for $ref on this branch.")
            require(bytes.size <= CHART_DATA_LIMIT) { "Dataset exceeds 2 MiB." }
            val text = bytes.decodeToString(throwOnInvalidSequence = true)
            if (!format.has("type")) format.put("type", type)
            require(format.getString("type") == type) { "Expected $type format for $ref." }
            if (type == "json") {
                var rows: Any? = JSONTokener(text).nextValue()
                if (scratch && rows is JSONObject && !format.has("property")) {
                    val obj = rows
                    listOf("values", "rows", "data", "items").find { obj.optJSONArray(it) != null }?.let { format.put("property", it) }
                }
                if (format.has("property")) for (key in format.getString("property").split('.')) rows = (rows as? JSONObject)?.opt(key)
                require(rows is JSONArray) { "Expected a JSON array for $ref. Set format.property for nested rows." }
                require(rows.length() <= 10000) { "Use at most 10,000 rows." }
            }
            val key = "ds_${datasets.size}"
            require(spec.optJSONObject("datasets")?.has(key) != true) { "Reserved dataset name $key." }
            datasets[key] = text
            parts.add(bytes)
            key to format
        }
        data.remove("url")
        data.put("name", name).put("format", resolvedFormat)
    }
    ResolvedChartSpec(spec, datasets, digest(listOf(canonical(spec).toByteArray()) + parts))
}

internal fun Agent.resolveChart(chat: Chat, entry: Entry, raw: String): Result<ResolvedChartSpec> {
    val branch = chat.copy(leaf = entry.id)
    return resolveVegaSpec(raw, ChartDataSource(branch.path, { chatScratchKey(branch, it) }, {
        val file = chats.attachment(it.id)
        require(file.length() <= CHART_DATA_LIMIT) { "Dataset exceeds 2 MiB." }
        file.readBytes()
    }))
}
