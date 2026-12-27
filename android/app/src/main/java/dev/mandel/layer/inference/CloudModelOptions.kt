package dev.mandel.layer.inference

import dev.mandel.layer.client.inference.Provider
import org.json.JSONArray
import org.json.JSONObject

enum class ServiceTier(val wire: String) {
    DEFAULT("default"),
    FAST("fast"),
    PRIORITY("priority"),
    FLEX("flex"),
    ;

    companion object {
        fun fromWire(raw: String): ServiceTier? = entries.firstOrNull { it.wire == raw }
    }
}

enum class DataCollection(val wire: String) {
    ALLOW("allow"),
    DENY("deny"),
    ;

    companion object {
        fun fromWire(raw: String): DataCollection? = entries.firstOrNull { it.wire == raw }
    }
}

enum class ProviderSort(val wire: String) {
    PRICE("price"),
    THROUGHPUT("throughput"),
    LATENCY("latency"),
    ;

    companion object {
        fun fromWire(raw: String): ProviderSort? = entries.firstOrNull { it.wire == raw }
    }
}

enum class Quantization(val wire: String) {
    INT4("int4"),
    INT8("int8"),
    FP4("fp4"),
    FP6("fp6"),
    FP8("fp8"),
    FP16("fp16"),
    BF16("bf16"),
    FP32("fp32"),
    ;

    companion object {
        fun fromWire(raw: String): Quantization? = entries.firstOrNull { it.wire == raw }
    }
}

enum class ReasoningEffort(val wire: String) {
    NONE("none"),
    MINIMAL("minimal"),
    LOW("low"),
    MEDIUM("medium"),
    HIGH("high"),
    XHIGH("xhigh"),
    MAX("max"),
    ;

    companion object {
        fun fromWire(raw: String): ReasoningEffort? = entries.firstOrNull { it.wire == raw }
        val OPENAI_ALLOWED = setOf(LOW, MEDIUM, HIGH, XHIGH)
    }
}

data class ProviderRouting(
    val only: List<String>? = null,
    val order: List<String>? = null,
    val ignore: List<String>? = null,
    val allowFallbacks: Boolean? = null,
    val zdr: Boolean? = null,
    val dataCollection: DataCollection? = null,
    val sort: ProviderSort? = null,
    val quantizations: List<Quantization>? = null,
) {
    val isEmpty: Boolean
        get() = only == null && order == null && ignore == null && allowFallbacks == null &&
            zdr == null && dataCollection == null && sort == null && quantizations == null
}

data class ReasoningOptions(
    val effort: ReasoningEffort? = null,
    val exclude: Boolean? = null,
) {
    val isEmpty: Boolean get() = effort == null && exclude == null
}

data class CloudModelOptions(
    val serviceTier: ServiceTier? = null,
    val provider: ProviderRouting? = null,
    val reasoning: ReasoningOptions? = null,
) {
    val isEmpty: Boolean get() = serviceTier == null && (provider == null || provider.isEmpty) && (reasoning == null || reasoning.isEmpty)
}

/**
 * One persisted account-scoped model offer or named preset.
 * - Ordinary offers have `id == modelId`.
 * - Named variants have `id == "preset:<slug>"` and point at upstream `modelId`.
 * - A configured ordinary offer removed from the picker can remain with `offered = false`
 *   so existing chats referencing that raw `modelId` retain their routing/privacy config.
 */
data class CloudModelOffer(
    val id: String,
    val modelId: String,
    val label: String? = null,
    val options: CloudModelOptions = CloudModelOptions(),
    val offered: Boolean = true,
) {
    val isPreset: Boolean get() = id.startsWith(PRESET_PREFIX)

    companion object {
        const val PRESET_PREFIX = "preset:"
    }
}

class InvalidModelOptionException(val field: String, message: String) : IllegalArgumentException("INVALID_OPTIONS: $field ($message)")

/**
 * Authoritative strict validator, JSON codec, account-policy floor, and provider payload translator
 * for [CloudModelOptions] and [CloudModelOffer].
 */
object CloudModelOptionsCodec {
    const val MAX_OPTIONS_BYTES = 4 * 1024
    const val MAX_LABEL_CHARS = 80
    const val MAX_PROVIDER_SLUGS = 16
    const val MAX_SLUG_CHARS = 96
    const val MAX_QUANTIZATIONS = 12

    private val PRESET_SLUG_RE = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
    private val PROVIDER_SLUG_RE = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]*(/[a-zA-Z0-9][a-zA-Z0-9._-]*)*$")

    fun normalizePresetId(raw: String): String {
        val trimmed = raw.trim().removePrefix(CloudModelOffer.PRESET_PREFIX)
        if (!PRESET_SLUG_RE.matches(trimmed)) {
            throw InvalidModelOptionException("presetId", "must match [a-z0-9][a-z0-9._-]{0,63}")
        }
        return CloudModelOffer.PRESET_PREFIX + trimmed
    }

    fun validateLabel(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_LABEL_CHARS || trimmed.any { it.code < 0x20 || it.code == 0x7f }) {
            throw InvalidModelOptionException("label", "must be 1-$MAX_LABEL_CHARS printable characters")
        }
        return trimmed
    }

    fun parseStrict(rawJson: String, provider: Provider): CloudModelOptions {
        if (rawJson.toByteArray(Charsets.UTF_8).size > MAX_OPTIONS_BYTES) {
            throw InvalidModelOptionException("options", "exceeds $MAX_OPTIONS_BYTES bytes")
        }
        val root = try {
            JSONObject(rawJson)
        } catch (_: Throwable) {
            throw InvalidModelOptionException("options", "must be a JSON object")
        }
        return parseStrict(root, provider)
    }

    fun parseStrict(root: JSONObject, provider: Provider): CloudModelOptions {
        val allowedTop = setOf("serviceTier", "provider", "reasoning")
        val keys = root.keys().asSequence().toList()
        for (k in keys) {
            if (k !in allowedTop) throw InvalidModelOptionException(k, "unknown option field")
        }

        val serviceTier = if (root.has("serviceTier")) {
            if (provider == Provider.CHATGPT) {
                throw InvalidModelOptionException("serviceTier", "not supported on ChatGPT plan")
            }
            if (provider != Provider.OPENROUTER && provider != Provider.OPENAI_API) {
                throw InvalidModelOptionException("serviceTier", "not supported on ${provider.wire}")
            }
            val v = requireStrictString(root, "serviceTier")
            ServiceTier.fromWire(v) ?: throw InvalidModelOptionException("serviceTier", "unsupported value '$v'")
        } else null

        val routing = if (root.has("provider")) {
            if (provider != Provider.OPENROUTER) {
                throw InvalidModelOptionException("provider", "only supported on OpenRouter")
            }
            val pObj = requireStrictObject(root, "provider")
            parseProviderRouting(pObj)
        } else null

        val reasoning = if (root.has("reasoning")) {
            if (provider !in setOf(Provider.OPENROUTER, Provider.OPENAI_API, Provider.CHATGPT)) {
                throw InvalidModelOptionException("reasoning", "not supported on ${provider.wire}")
            }
            val rObj = requireStrictObject(root, "reasoning")
            parseReasoning(rObj, provider)
        } else null

        return CloudModelOptions(
            serviceTier = serviceTier,
            provider = routing,
            reasoning = reasoning,
        )
    }

    private fun parseProviderRouting(obj: JSONObject): ProviderRouting {
        val allowed = setOf("only", "order", "ignore", "allowFallbacks", "zdr", "dataCollection", "sort", "quantizations")
        val keys = obj.keys().asSequence().toList()
        if (keys.isEmpty()) throw InvalidModelOptionException("provider", "must not be empty")
        for (k in keys) {
            if (k !in allowed) throw InvalidModelOptionException("provider.$k", "unknown provider field")
        }
        val only = if (obj.has("only")) parseSlugList(obj, "only") else null
        val order = if (obj.has("order")) parseSlugList(obj, "order") else null
        val ignore = if (obj.has("ignore")) parseSlugList(obj, "ignore") else null
        val allowFallbacks = if (obj.has("allowFallbacks")) requireStrictBoolean(obj, "allowFallbacks", "provider.allowFallbacks") else null
        val zdr = if (obj.has("zdr")) requireStrictBoolean(obj, "zdr", "provider.zdr") else null
        val dataCollection = if (obj.has("dataCollection")) {
            val v = requireStrictString(obj, "dataCollection", "provider.dataCollection")
            DataCollection.fromWire(v) ?: throw InvalidModelOptionException("provider.dataCollection", "unsupported value '$v'")
        } else null
        val sort = if (obj.has("sort")) {
            val v = requireStrictString(obj, "sort", "provider.sort")
            ProviderSort.fromWire(v) ?: throw InvalidModelOptionException("provider.sort", "unsupported value '$v'")
        } else null
        val quantizations = if (obj.has("quantizations")) {
            val arr = requireStrictArray(obj, "quantizations", "provider.quantizations")
            if (arr.length() !in 1..MAX_QUANTIZATIONS) {
                throw InvalidModelOptionException("provider.quantizations", "must contain 1-$MAX_QUANTIZATIONS items")
            }
            val seen = LinkedHashSet<Quantization>(arr.length())
            for (i in 0 until arr.length()) {
                val raw = arr.get(i)
                if (raw !is String) throw InvalidModelOptionException("provider.quantizations[$i]", "must be a string")
                val q = Quantization.fromWire(raw) ?: throw InvalidModelOptionException("provider.quantizations[$i]", "unsupported quantization '$raw'")
                if (!seen.add(q)) throw InvalidModelOptionException("provider.quantizations[$i]", "duplicate quantization '$raw'")
            }
            seen.toList()
        } else null

        if (only != null && ignore != null && only.any { it in ignore }) {
            throw InvalidModelOptionException("provider.ignore", "conflicts with provider.only")
        }
        if (only != null && order != null && order.any { it !in only }) {
            throw InvalidModelOptionException("provider.order", "entries must be a subset of provider.only")
        }
        if (order != null && sort != null) {
            throw InvalidModelOptionException("provider.sort", "cannot combine provider.sort with provider.order")
        }
        return ProviderRouting(
            only = only,
            order = order,
            ignore = ignore,
            allowFallbacks = allowFallbacks,
            zdr = zdr,
            dataCollection = dataCollection,
            sort = sort,
            quantizations = quantizations,
        )
    }

    private fun parseReasoning(obj: JSONObject, provider: Provider): ReasoningOptions {
        val allowed = setOf("effort", "exclude")
        val keys = obj.keys().asSequence().toList()
        if (keys.isEmpty()) throw InvalidModelOptionException("reasoning", "must not be empty")
        for (k in keys) {
            if (k !in allowed) throw InvalidModelOptionException("reasoning.$k", "unknown reasoning field")
        }
        val effort = if (obj.has("effort")) {
            val v = requireStrictString(obj, "effort", "reasoning.effort")
            val parsed = ReasoningEffort.fromWire(v) ?: throw InvalidModelOptionException("reasoning.effort", "unsupported value '$v'")
            if (provider != Provider.OPENROUTER && parsed !in ReasoningEffort.OPENAI_ALLOWED) {
                throw InvalidModelOptionException("reasoning.effort", "'$v' is not supported on ${provider.wire}")
            }
            parsed
        } else null
        val exclude = if (obj.has("exclude")) {
            if (provider != Provider.OPENROUTER) {
                throw InvalidModelOptionException("reasoning.exclude", "only supported on OpenRouter")
            }
            requireStrictBoolean(obj, "exclude", "reasoning.exclude")
        } else null
        return ReasoningOptions(effort = effort, exclude = exclude)
    }

    private fun parseSlugList(parent: JSONObject, key: String): List<String> {
        val field = "provider.$key"
        val arr = requireStrictArray(parent, key, field)
        if (arr.length() !in 1..MAX_PROVIDER_SLUGS) {
            throw InvalidModelOptionException(field, "must contain 1-$MAX_PROVIDER_SLUGS items")
        }
        val seen = LinkedHashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val raw = arr.get(i)
            if (raw !is String) throw InvalidModelOptionException("$field[$i]", "must be a string")
            if (raw.length > MAX_SLUG_CHARS || !PROVIDER_SLUG_RE.matches(raw)) {
                throw InvalidModelOptionException("$field[$i]", "invalid provider slug '$raw'")
            }
            if (!seen.add(raw)) throw InvalidModelOptionException("$field[$i]", "duplicate provider slug '$raw'")
        }
        return seen.toList()
    }

    private fun requireStrictString(obj: JSONObject, key: String, path: String = key): String {
        val v = obj.get(key)
        if (v !is String) throw InvalidModelOptionException(path, "must be a string")
        return v
    }

    private fun requireStrictBoolean(obj: JSONObject, key: String, path: String = key): Boolean {
        val v = obj.get(key)
        if (v !is Boolean) throw InvalidModelOptionException(path, "must be a boolean")
        return v
    }

    private fun requireStrictObject(obj: JSONObject, key: String, path: String = key): JSONObject {
        val v = obj.get(key)
        if (v !is JSONObject) throw InvalidModelOptionException(path, "must be a JSON object")
        return v
    }

    private fun requireStrictArray(obj: JSONObject, key: String, path: String = key): JSONArray {
        val v = obj.get(key)
        if (v !is JSONArray) throw InvalidModelOptionException(path, "must be a JSON array")
        return v
    }

    fun encode(options: CloudModelOptions): JSONObject {
        val root = JSONObject()
        options.serviceTier?.let { root.put("serviceTier", it.wire) }
        options.provider?.takeUnless { it.isEmpty }?.let { p ->
            val po = JSONObject()
            p.only?.let { po.put("only", JSONArray(it)) }
            p.order?.let { po.put("order", JSONArray(it)) }
            p.ignore?.let { po.put("ignore", JSONArray(it)) }
            p.allowFallbacks?.let { po.put("allowFallbacks", it) }
            p.zdr?.let { po.put("zdr", it) }
            p.dataCollection?.let { po.put("dataCollection", it.wire) }
            p.sort?.let { po.put("sort", it.wire) }
            p.quantizations?.let { po.put("quantizations", JSONArray(it.map { q -> q.wire })) }
            root.put("provider", po)
        }
        options.reasoning?.takeUnless { it.isEmpty }?.let { r ->
            val ro = JSONObject()
            r.effort?.let { ro.put("effort", it.wire) }
            r.exclude?.let { ro.put("exclude", it) }
            root.put("reasoning", ro)
        }
        return root
    }

    fun encodeJsonOrNull(options: CloudModelOptions): String? =
        if (options.isEmpty) null else encode(options).toString()

    /**
     * Account-level ZDR is an immutable privacy floor: presets may tighten routing/privacy,
     * never weaken an account-level `zdr_only` lock.
     */
    fun enforceAccountPolicy(account: CloudAccount, options: CloudModelOptions): CloudModelOptions {
        if (account.provider != Provider.OPENROUTER || !account.meta.optBoolean("zdr_only", false)) {
            return options
        }
        val routing = options.provider ?: ProviderRouting()
        return options.copy(
            provider = routing.copy(
                zdr = true,
                dataCollection = DataCollection.DENY,
                allowFallbacks = false,
            ),
        )
    }

    /** Translates allowlisted options into OpenRouter Chat Completions wire fields. */
    fun applyOpenRouterOptions(payload: JSONObject, options: CloudModelOptions) {
        options.serviceTier?.let { payload.put("service_tier", it.wire) }
        options.provider?.takeUnless { it.isEmpty }?.let { p ->
            val po = JSONObject()
            p.only?.let { po.put("only", JSONArray(it)) }
            p.order?.let { po.put("order", JSONArray(it)) }
            p.ignore?.let { po.put("ignore", JSONArray(it)) }
            p.allowFallbacks?.let { po.put("allow_fallbacks", it) }
            p.zdr?.let { po.put("zdr", it) }
            p.dataCollection?.let { po.put("data_collection", it.wire) }
            p.sort?.let { po.put("sort", it.wire) }
            p.quantizations?.let { po.put("quantizations", JSONArray(it.map { q -> q.wire })) }
            payload.put("provider", po)
        }
        options.reasoning?.takeUnless { it.isEmpty }?.let { r ->
            val ro = JSONObject()
            r.effort?.let { ro.put("effort", it.wire) }
            r.exclude?.let { ro.put("exclude", it) }
            payload.put("reasoning", ro)
        }
    }

    /** Translates allowlisted options into OpenAI Responses wire fields. */
    fun applyOpenAiOptions(payload: JSONObject, options: CloudModelOptions, isChatGptPlan: Boolean) {
        options.reasoning?.effort?.let { effort ->
            val reasoning = payload.optJSONObject("reasoning") ?: JSONObject()
            reasoning.put("effort", effort.wire)
            payload.put("reasoning", reasoning)
        }
        if (!isChatGptPlan) {
            options.serviceTier?.let { payload.put("service_tier", it.wire) }
        } else {
            payload.remove("service_tier")
        }
    }
}
