package dev.mandel.layer.client.inference

import android.os.Bundle
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject

enum class Privacy(val wire: String) {
    LOCAL_ONLY("local_only"),
    ALLOW_CLOUD("allow_cloud"),
    ;

    companion object {
        fun fromWire(w: String?): Privacy = entries.firstOrNull { it.wire == w } ?: LOCAL_ONLY
    }
}

enum class Tier(val wire: String) {
    FAST_LOCAL("fast-local"),
    VISION_LOCAL("vision-local"),
    SMART_CLOUD("smart-cloud"),
    ;

    companion object {
        fun fromWire(w: String?): Tier = entries.firstOrNull { it.wire == w } ?: VISION_LOCAL
    }
}

enum class Provider(val wire: String, val label: String, val local: Boolean) {
    GEMMA("gemma", "Gemma 4", true),
    AICORE_PROMPT("aicore_prompt", "Gemini Nano", true),
    AICORE_DESCRIPTION("aicore_description", "Gemini Nano", true),
    OPENROUTER("openrouter", "OpenRouter", false),
    OPENAI_API("openai_api", "OpenAI API", false),
    GEMINI_API("gemini_api", "Gemini API", false),
    CHATGPT("chatgpt", "ChatGPT", false),
    ;

    companion object {
        fun fromWire(w: String?): Provider = entries.firstOrNull { it.wire == w } ?: GEMMA
    }
}

enum class InputModality(val wire: String) {
    TEXT("text"),
    IMAGE("image"),
    AUDIO("audio"),
    ;

    companion object {
        fun fromWire(w: String?): InputModality? = entries.firstOrNull { it.wire == w }
    }
}

enum class Availability(val wire: String) {
    READY("ready"),
    DOWNLOADABLE("downloadable"),
    DOWNLOADING("downloading"),
    LOCKED("locked"),
    SIGN_IN_REQUIRED("sign_in_required"),
    UNSUPPORTED("unsupported"),
    ;

    companion object {
        fun fromWire(w: String?): Availability = entries.firstOrNull { it.wire == w } ?: UNSUPPORTED
    }
}

enum class CostSource(val wire: String) {
    PROVIDER_REPORTED("provider_reported"),
    ESTIMATED("estimated"),
    INCLUDED_IN_PLAN("included_in_plan"),
    LOCAL("local"),
    UNKNOWN("unknown"),
    ;

    companion object {
        fun fromWire(w: String?): CostSource = entries.firstOrNull { it.wire == w } ?: UNKNOWN
    }
}

enum class FinishReason(val wire: String) {
    STOP("stop"),
    LENGTH("length"),
    CANCELLED("cancelled"),
    ERROR("error"),
    TOOL_CALLS("tool_calls"),
    ;

    companion object {
        fun fromWire(w: String?): FinishReason = entries.firstOrNull { it.wire == w } ?: STOP
    }
}

enum class InferenceErrorCode(val wire: String) {
    LAYER_UNAVAILABLE("layer_unavailable"),
    VERSION_UNSUPPORTED("version_unsupported"),
    ACCESS_REQUIRED("access_required"),
    LOCAL_ONLY("local_only"),
    MODEL_MISSING("model_missing"),
    UNSUPPORTED_INPUT("unsupported_input"),
    FOREGROUND_REQUIRED("foreground_required"),
    BUSY("busy"),
    QUOTA_EXCEEDED("quota_exceeded"),
    CONTEXT_TOO_LARGE("context_too_large"),
    ACCOUNT_LOCKED("account_locked"),
    SIGN_IN_REQUIRED("sign_in_required"),
    NETWORK("network"),
    RATE_LIMITED("rate_limited"),
    PROVIDER_ERROR("provider_error"),
    INTERRUPTED("interrupted"),
    ENGINE_FAILED("engine_failed"),
    ;

    companion object {
        fun fromWire(w: String?): InferenceErrorCode = entries.firstOrNull { it.wire == w } ?: ENGINE_FAILED
    }
}

sealed interface Target {
    data class TierTarget(val tier: Tier) : Target
    data class Profile(val id: String) : Target
    data class Model(val accountId: String, val modelId: String) : Target
}

sealed interface Part {
    data class Text(val text: String) : Part
    data class Image(val fd: ParcelFileDescriptor, val mime: String, val bytes: Long) : Part
    data class Audio(val fd: ParcelFileDescriptor, val mime: String, val bytes: Long) : Part
    data class TextFile(val fd: ParcelFileDescriptor, val bytes: Long) : Part
}

data class InferenceRequest(
    val target: Target,
    val parts: List<Part>,
    val privacy: Privacy = Privacy.LOCAL_ONLY,
    val maxOutputTokens: Int = 512,
    val temperature: Float = 0.2f,
    /** The first part is a [Conversation]; the images after it are what its messages refer to. Protocol 3. */
    val conversation: Boolean = false,
    /** Optional opaque, in-memory conversation scope used to qualify local KV-cache reuse. Never persisted by Layer. */
    val cacheScope: String? = null,
)

data class ModelInfo(
    val id: String,
    val provider: Provider,
    val accountId: String = "",
    val label: String,
    val inputs: Set<InputModality>,
    val maxImages: Int? = null,
    val contextTokens: Int? = null,
    val maxOutputTokens: Int? = null,
    val streaming: Boolean = true,
    val availability: Availability = Availability.READY,
    val upstreamModelId: String? = null,
    val optionsJson: String? = null,
    val effectiveOptionsJson: String? = null,
)

data class Profile(
    val id: String,
    val label: String,
    val accountId: String? = null,
    val modelId: String,
    val provider: Provider,
    val local: Boolean = provider.local,
    val inputs: Set<InputModality> = setOf(InputModality.TEXT),
    val availability: Availability = Availability.READY,
)

data class TranscriptionCapability(
    val modelId: String,
    val revision: String,
    val label: String,
    val languages: Set<String>,
    val availability: Availability,
    val estimatedDownloadBytes: Long,
    val segmentTimestamps: Boolean = true,
    val wordTimestamps: Boolean = false,
)

data class SynthesisCapability(
    val modelId: String,
    val label: String,
    val availability: Availability,
    val voiceCount: Int,
    val languages: Set<String> = emptySet(),
    val family: String = "",
    val isDefault: Boolean = false,
    val supportsCloning: Boolean = false,
    val savedVoiceName: String? = null,
    val savedVoiceId: String? = null,
)

data class Capabilities(
    val protocolVersion: Int,
    val models: List<ModelInfo>,
    val profiles: List<Profile>,
    val defaults: Map<Tier, String>,
    val localGranted: Boolean,
    val cloudGranted: Boolean,
    val transcription: List<TranscriptionCapability> = emptyList(),
    val liveVoiceProviders: Set<String> = emptySet(),
    val synthesis: List<SynthesisCapability> = emptyList(),
    val ttsProtocolVersion: Int = 7,
    val searchProviders: Set<String> = emptySet(),
)

data class Route(
    val provider: Provider,
    val modelId: String,
    val displayName: String,
    val local: Boolean,
    val upstream: String? = null,
)

/** Optional metadata-only execution diagnostics attached to [Usage]. */
data class InferenceMetrics(
    val loadMs: Long? = null,
    val prefillMs: Long? = null,
    val ttftMs: Long? = null,
    val totalMs: Long? = null,
    val prefillTokens: Long? = null,
    val prefillTokPerSec: Double? = null,
    val decodeTokPerSec: Double? = null,
    val backend: String? = null,
    val kvCacheHit: Boolean? = null,
    val contextTokensAfter: Long? = null,
    val cacheMissReason: String? = null,
)

data class Usage(
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val cachedTokens: Long? = null,
    val costMicrosUsd: Long? = null,
    val costSource: CostSource = CostSource.UNKNOWN,
    val metrics: InferenceMetrics? = null,
)

data class InferenceError(
    val code: InferenceErrorCode,
    val message: String,
)

/** Terminal serving metadata actually reported by the provider/router (never fabricated from requested config). */
data class ServingInfo(
    val upstream: String? = null,
    val serviceTier: String? = null,
)

sealed interface InferenceEvent {
    data class Queued(val ahead: Int) : InferenceEvent
    data class Started(val route: Route) : InferenceEvent
    data class Progress(
        val stage: String,
        val completed: Long? = null,
        val total: Long? = null,
        val unit: String? = null,
    ) : InferenceEvent
    data class Delta(val text: String) : InferenceEvent
    /** The model's summary of its thinking, as it's written. */
    data class Thinking(val text: String) : InferenceEvent
    /** A tool call taking shape: [arguments] is the next piece of its JSON. */
    data class ToolDelta(val id: String, val name: String, val arguments: String) : InferenceEvent
    /** A finished tool call. */
    data class ToolCall(val call: ToolUse) : InferenceEvent
    /** To send back unchanged with this turn, to the same model. */
    data class Carry(val json: String) : InferenceEvent
    data class Completed(
        val usage: Usage,
        val finishReason: FinishReason = FinishReason.STOP,
        val serving: ServingInfo? = null,
    ) : InferenceEvent
    data class Failed(
        val error: InferenceError,
        val usage: Usage? = null,
        val serving: ServingInfo? = null,
    ) : InferenceEvent
    data object Cancelled : InferenceEvent
}

data class CloudModelSearchQuery(
    val query: String = "",
    val accountId: String? = null,
    val refresh: Boolean = false,
    val limit: Int = 20,
)

data class CloudModelSearchMatch(
    val accountId: String,
    val provider: Provider,
    val modelId: String,
    val label: String,
    val vision: Boolean,
    val contextTokens: Int?,
    val active: Boolean,
    val offered: Boolean,
    val presetIds: List<String> = emptyList(),
)

data class CloudModelSearchAccountStatus(
    val accountId: String,
    val provider: Provider,
    val source: String,
    val updatedAtMs: Long,
    val error: String? = null,
)

data class CloudModelSearchResult(
    val results: List<CloudModelSearchMatch> = emptyList(),
    val more: Boolean = false,
    val accounts: List<CloudModelSearchAccountStatus> = emptyList(),
    val errorCode: String? = null,
    val error: String? = null,
)

data class CloudModelOfferMutation(
    val accountId: String,
    val operation: String, // "upsert" | "remove"
    val modelId: String,
    val presetId: String? = null,
    val hasLabel: Boolean = false,
    val label: String? = null,
    val hasOptions: Boolean = false,
    val optionsJson: String? = null,
)

data class CloudModelOfferResult(
    val accountId: String,
    val modelId: String,
    val offered: Boolean,
    val changed: Boolean,
    val errorCode: String? = null,
    val error: String? = null,
    val offerId: String = modelId,
    val label: String? = null,
    val optionsJson: String? = null,
    val effectiveOptionsJson: String? = null,
)

/**
 * Lossless Bundle codec shared between `:client` and `:app` (`:inference` process).
 * Binary attachments travel out-of-band in the `ParcelFileDescriptor[]` array on AIDL `submit`.
 */
object InferenceWire {
    const val PROTOCOL_VERSION = 9
    const val SEARCH_PROTOCOL_VERSION = 9
    const val TTS_PROTOCOL_VERSION = 8
    const val MODEL_PRESETS_PROTOCOL_VERSION = 6
    const val MODEL_CATALOG_PROTOCOL_VERSION = 5
    const val PREWARM_PROTOCOL_VERSION = 4
    const val CONVERSATION_PROTOCOL_VERSION = 3
    const val MIN_PROTOCOL_VERSION = 1
    const val TRANSCRIPTION_PROTOCOL_VERSION = 2

    const val KEY_TYPE = "t"
    const val KEY_JSON = "j"

    const val TYPE_CAPABILITIES = "caps"
    const val TYPE_MODEL_SEARCH = "model_search"
    const val TYPE_MODEL_OFFER = "model_offer"
    const val TYPE_QUEUED = "queued"
    const val TYPE_STARTED = "started"
    const val TYPE_PROGRESS = "progress"
    const val TYPE_DELTA = "delta"
    const val TYPE_THINKING = "thinking"
    const val TYPE_TOOL_DELTA = "tool_delta"
    const val TYPE_TOOL_CALL = "tool_call"
    const val TYPE_CARRY = "carry"
    const val TYPE_COMPLETED = "completed"
    const val TYPE_FAILED = "failed"
    const val TYPE_CANCELLED = "cancelled"

    fun encodeRequest(req: InferenceRequest): Pair<Bundle, Array<ParcelFileDescriptor>> {
        val (json, fds) = encodeRequestJson(req)
        val bundle = Bundle().apply { putString(KEY_JSON, json) }
        return bundle to fds
    }

    fun encodeRequestJson(req: InferenceRequest): Pair<String, Array<ParcelFileDescriptor>> {
        val fds = ArrayList<ParcelFileDescriptor>()
        val partsArr = JSONArray()
        for (p in req.parts) {
            when (p) {
                is Part.Text -> partsArr.put(JSONObject().put("k", "text").put("text", p.text))
                is Part.Image -> {
                    val idx = fds.size
                    fds += p.fd
                    partsArr.put(JSONObject().put("k", "image").put("fd", idx).put("mime", p.mime).put("bytes", p.bytes))
                }
                is Part.Audio -> {
                    val idx = fds.size
                    fds += p.fd
                    partsArr.put(JSONObject().put("k", "audio").put("fd", idx).put("mime", p.mime).put("bytes", p.bytes))
                }
                is Part.TextFile -> {
                    val idx = fds.size
                    fds += p.fd
                    partsArr.put(JSONObject().put("k", "text_file").put("fd", idx).put("bytes", p.bytes))
                }
            }
        }
        val targetJson = when (val t = req.target) {
            is Target.TierTarget -> JSONObject().put("k", "tier").put("tier", t.tier.wire)
            is Target.Profile -> JSONObject().put("k", "profile").put("id", t.id)
            is Target.Model -> JSONObject().put("k", "model").put("accountId", t.accountId).put("modelId", t.modelId)
        }
        val root = JSONObject()
            .put("target", targetJson)
            .put("privacy", req.privacy.wire)
            .put("maxOutputTokens", req.maxOutputTokens)
            .put("temperature", req.temperature.toDouble())
            .put("parts", partsArr)
        if (req.conversation) root.put("conversation", true)
        req.cacheScope?.takeIf { it.isNotBlank() && it.length <= 128 }?.let { root.put("cacheScope", it) }
        return root.toString() to fds.toTypedArray()
    }

    fun decodeRequest(bundle: Bundle, fds: Array<ParcelFileDescriptor>?): InferenceRequest =
        decodeRequestJson(bundle.getString(KEY_JSON) ?: "{}", fds)

    fun decodeRequestJson(json: String, fds: Array<ParcelFileDescriptor>?): InferenceRequest {
        val root = JSONObject(json)
        val tObj = root.getJSONObject("target")
        val target: Target = when (tObj.optString("k")) {
            "profile" -> Target.Profile(tObj.getString("id"))
            "model" -> Target.Model(tObj.optString("accountId"), tObj.getString("modelId"))
            else -> Target.TierTarget(Tier.fromWire(tObj.optString("tier")))
        }
        val partsArr = root.optJSONArray("parts") ?: JSONArray()
        val parts = ArrayList<Part>(partsArr.length())
        for (i in 0 until partsArr.length()) {
            val po = partsArr.getJSONObject(i)
            when (po.optString("k")) {
                "text" -> parts += Part.Text(po.optString("text"))
                "image" -> {
                    val fdIdx = po.optInt("fd", -1)
                    val fd = fds?.getOrNull(fdIdx) ?: continue
                    parts += Part.Image(fd, po.optString("mime", "image/jpeg"), po.optLong("bytes"))
                }
                "audio" -> {
                    val fdIdx = po.optInt("fd", -1)
                    val fd = fds?.getOrNull(fdIdx) ?: continue
                    parts += Part.Audio(fd, po.optString("mime", "audio/mpeg"), po.optLong("bytes"))
                }
                "text_file" -> {
                    val fdIdx = po.optInt("fd", -1)
                    val fd = fds?.getOrNull(fdIdx) ?: continue
                    parts += Part.TextFile(fd, po.optLong("bytes"))
                }
            }
        }
        val cacheScope = if (root.isNull("cacheScope")) null else root.optString("cacheScope").takeIf { it.isNotBlank() && it.length <= 128 }
        return InferenceRequest(
            target = target,
            parts = parts,
            privacy = Privacy.fromWire(root.optString("privacy")),
            maxOutputTokens = root.optInt("maxOutputTokens", 512).coerceIn(1, 32_000),
            temperature = root.optDouble("temperature", 0.2).toFloat().coerceIn(0f, 2f),
            conversation = root.optBoolean("conversation"),
            cacheScope = cacheScope,
        )
    }

    fun encodeCapabilities(caps: Capabilities): Bundle = Bundle().apply {
        putString(KEY_TYPE, TYPE_CAPABILITIES)
        putString(KEY_JSON, encodeCapabilitiesJson(caps))
    }

    fun encodeCapabilitiesJson(caps: Capabilities): String {
        val models = JSONArray().apply {
            for (m in caps.models) {
                put(
                    JSONObject()
                        .put("id", m.id)
                        .put("provider", m.provider.wire)
                        .put("accountId", m.accountId)
                        .put("label", m.label)
                        .put("inputs", JSONArray(m.inputs.map { it.wire }))
                        .put("maxImages", m.maxImages ?: JSONObject.NULL)
                        .put("contextTokens", m.contextTokens ?: JSONObject.NULL)
                        .put("maxOutputTokens", m.maxOutputTokens ?: JSONObject.NULL)
                        .put("streaming", m.streaming)
                        .put("availability", m.availability.wire)
                        .apply {
                            m.upstreamModelId?.let { put("upstreamModelId", it) }
                            m.optionsJson?.let { put("optionsJson", it) }
                            m.effectiveOptionsJson?.let { put("effectiveOptionsJson", it) }
                        },
                )
            }
        }
        val profiles = JSONArray().apply {
            for (p in caps.profiles) {
                put(
                    JSONObject()
                        .put("id", p.id)
                        .put("label", p.label)
                        .put("accountId", p.accountId ?: JSONObject.NULL)
                        .put("modelId", p.modelId)
                        .put("provider", p.provider.wire)
                        .put("local", p.local)
                        .put("inputs", JSONArray(p.inputs.map { it.wire }))
                        .put("availability", p.availability.wire),
                )
            }
        }
        val defaults = JSONObject().apply {
            for ((tier, id) in caps.defaults) put(tier.wire, id)
        }
        val transcription = JSONArray().apply {
            for (t in caps.transcription) {
                put(
                    JSONObject()
                        .put("modelId", t.modelId)
                        .put("revision", t.revision)
                        .put("label", t.label)
                        .put("languages", JSONArray(t.languages.toList()))
                        .put("availability", t.availability.wire)
                        .put("estimatedDownloadBytes", t.estimatedDownloadBytes)
                        .put("segmentTimestamps", t.segmentTimestamps)
                        .put("wordTimestamps", t.wordTimestamps),
                )
            }
        }
        return JSONObject()
            .put("protocolVersion", caps.protocolVersion)
            .put("models", models)
            .put("profiles", profiles)
            .put("defaults", defaults)
            .put("localGranted", caps.localGranted)
            .put("cloudGranted", caps.cloudGranted)
            .put("transcription", transcription)
            .put("ttsProtocolVersion", caps.ttsProtocolVersion)
            .put("synthesis", JSONArray(caps.synthesis.map {
                JSONObject()
                    .put("modelId", it.modelId)
                    .put("label", it.label)
                    .put("availability", it.availability.wire)
                    .put("voiceCount", it.voiceCount)
                    .put("family", it.family)
                    .put("isDefault", it.isDefault)
                    .put("supportsCloning", it.supportsCloning)
                    .put("savedVoiceName", it.savedVoiceName)
                    .put("savedVoiceId", it.savedVoiceId)
                    .put("languages", JSONArray(it.languages))
            }))
            .put("liveVoiceProviders", JSONArray(caps.liveVoiceProviders))
            .put("searchProviders", JSONArray(caps.searchProviders))
            .toString()
    }

    fun decodeCapabilities(bundle: Bundle): Capabilities =
        decodeCapabilitiesJson(bundle.getString(KEY_JSON) ?: "{}")

    fun decodeCapabilitiesJson(json: String): Capabilities {
        val root = JSONObject(json)
        val modelsArr = root.optJSONArray("models") ?: JSONArray()
        val models = buildList {
            for (i in 0 until modelsArr.length()) {
                val o = modelsArr.getJSONObject(i)
                add(
                    ModelInfo(
                        id = o.getString("id"),
                        provider = Provider.fromWire(o.optString("provider")),
                        accountId = o.optString("accountId"),
                        label = o.optString("label"),
                        inputs = parseInputs(o.optJSONArray("inputs")),
                        maxImages = if (o.isNull("maxImages")) null else o.optInt("maxImages"),
                        contextTokens = if (o.isNull("contextTokens")) null else o.optInt("contextTokens"),
                        maxOutputTokens = if (o.isNull("maxOutputTokens")) null else o.optInt("maxOutputTokens"),
                        streaming = o.optBoolean("streaming", true),
                        availability = Availability.fromWire(o.optString("availability")),
                        upstreamModelId = if (o.has("upstreamModelId") && !o.isNull("upstreamModelId")) o.optString("upstreamModelId").takeIf { it.isNotBlank() } else null,
                        optionsJson = if (o.has("optionsJson") && !o.isNull("optionsJson")) o.optString("optionsJson").takeIf { it.isNotBlank() } else null,
                        effectiveOptionsJson = if (o.has("effectiveOptionsJson") && !o.isNull("effectiveOptionsJson")) o.optString("effectiveOptionsJson").takeIf { it.isNotBlank() } else null,
                    ),
                )
            }
        }
        val profilesArr = root.optJSONArray("profiles") ?: JSONArray()
        val profiles = buildList {
            for (i in 0 until profilesArr.length()) {
                val o = profilesArr.getJSONObject(i)
                val prov = Provider.fromWire(o.optString("provider"))
                add(
                    Profile(
                        id = o.getString("id"),
                        label = o.optString("label"),
                        accountId = if (o.isNull("accountId")) null else o.optString("accountId"),
                        modelId = o.optString("modelId"),
                        provider = prov,
                        local = o.optBoolean("local", prov.local),
                        inputs = parseInputs(o.optJSONArray("inputs")),
                        availability = Availability.fromWire(o.optString("availability")),
                    ),
                )
            }
        }
        val defObj = root.optJSONObject("defaults") ?: JSONObject()
        val defaults = LinkedHashMap<Tier, String>()
        for (tier in Tier.entries) {
            val v = defObj.optString(tier.wire)
            if (v.isNotBlank()) defaults[tier] = v
        }
        val transcriptionArr = root.optJSONArray("transcription") ?: JSONArray()
        val transcription = buildList {
            for (i in 0 until transcriptionArr.length()) {
                val o = transcriptionArr.getJSONObject(i)
                val langsArr = o.optJSONArray("languages")
                val langs = LinkedHashSet<String>()
                if (langsArr != null) {
                    for (j in 0 until langsArr.length()) {
                        val lang = langsArr.optString(j)
                        if (lang.isNotBlank()) langs += lang
                    }
                }
                val modelId = o.optString("modelId")
                if (modelId.isBlank()) continue
                add(
                    TranscriptionCapability(
                        modelId = modelId,
                        revision = o.optString("revision", "r1"),
                        label = o.optString("label").ifBlank { modelId },
                        languages = if (langs.isEmpty()) setOf("en") else langs,
                        availability = Availability.fromWire(o.optString("availability")),
                        estimatedDownloadBytes = o.optLong("estimatedDownloadBytes", 0L).coerceAtLeast(0L),
                        segmentTimestamps = o.optBoolean("segmentTimestamps", true),
                        wordTimestamps = o.optBoolean("wordTimestamps", false),
                    ),
                )
            }
        }
        return Capabilities(
            protocolVersion = root.optInt("protocolVersion", MIN_PROTOCOL_VERSION),
            models = models,
            profiles = profiles,
            defaults = defaults,
            localGranted = root.optBoolean("localGranted", false),
            cloudGranted = root.optBoolean("cloudGranted", false),
            transcription = transcription,
            ttsProtocolVersion = root.optInt("ttsProtocolVersion", 7),
            synthesis = buildList {
                val entries = root.optJSONArray("synthesis") ?: return@buildList
                for (i in 0 until entries.length()) {
                    val item = entries.getJSONObject(i)
                    val languages = item.optJSONArray("languages") ?: JSONArray()
                    add(SynthesisCapability(
                        modelId = item.getString("modelId"),
                        label = item.getString("label"),
                        availability = Availability.fromWire(item.optString("availability")),
                        voiceCount = item.getInt("voiceCount"),
                        family = item.optString("family", ""),
                        isDefault = item.optBoolean("isDefault"),
                        supportsCloning = item.optBoolean("supportsCloning"),
                        savedVoiceName = item.opt("savedVoiceName") as? String,
                        savedVoiceId = item.opt("savedVoiceId") as? String,
                        languages = List(languages.length()) { languages.getString(it) }.toSet(),
                    ))
                }
            },
            searchProviders = buildSet {
                root.optJSONArray("searchProviders")?.let { ids ->
                    for (i in 0 until ids.length()) (ids.opt(i) as? String)?.takeIf { it.isNotBlank() }?.let(::add)
                }
            },
            liveVoiceProviders = buildSet {
                root.optJSONArray("liveVoiceProviders")?.let { providers ->
                    for (i in 0 until providers.length()) add(providers.getString(i))
                }
            },
        )
    }

    fun encodeEvent(ev: InferenceEvent): Bundle {
        val (type, payload) = encodeEventPayload(ev)
        return Bundle().apply {
            putString(KEY_TYPE, type)
            if (payload != null) putString(KEY_JSON, payload)
        }
    }

    fun encodeEventPayload(ev: InferenceEvent): Pair<String, String?> = when (ev) {
        is InferenceEvent.Queued -> TYPE_QUEUED to JSONObject().put("ahead", ev.ahead).toString()
        is InferenceEvent.Started -> TYPE_STARTED to JSONObject()
            .put("provider", ev.route.provider.wire)
            .put("modelId", ev.route.modelId)
            .put("displayName", ev.route.displayName)
            .put("local", ev.route.local)
            .put("upstream", ev.route.upstream ?: JSONObject.NULL)
            .toString()
        is InferenceEvent.Progress -> TYPE_PROGRESS to JSONObject()
            .put("stage", ev.stage)
            .put("completed", ev.completed ?: JSONObject.NULL)
            .put("total", ev.total ?: JSONObject.NULL)
            .put("unit", ev.unit ?: JSONObject.NULL)
            .toString()
        is InferenceEvent.Delta -> TYPE_DELTA to ev.text
        is InferenceEvent.Thinking -> TYPE_THINKING to ev.text
        is InferenceEvent.ToolDelta -> TYPE_TOOL_DELTA to JSONObject().put("id", ev.id).put("name", ev.name).put("args", ev.arguments).toString()
        is InferenceEvent.ToolCall -> TYPE_TOOL_CALL to JSONObject().put("id", ev.call.id).put("name", ev.call.name).put("args", ev.call.arguments).toString()
        is InferenceEvent.Carry -> TYPE_CARRY to ev.json
        is InferenceEvent.Completed -> TYPE_COMPLETED to JSONObject()
            .put("usage", encodeUsage(ev.usage))
            .put("finishReason", ev.finishReason.wire)
            .apply { ev.serving?.let { put("serving", encodeServing(it)) } }
            .toString()
        is InferenceEvent.Failed -> TYPE_FAILED to JSONObject()
            .put("code", ev.error.code.wire)
            .put("message", ev.error.message)
            .put("usage", ev.usage?.let(::encodeUsage) ?: JSONObject.NULL)
            .apply { ev.serving?.let { put("serving", encodeServing(it)) } }
            .toString()
        InferenceEvent.Cancelled -> TYPE_CANCELLED to null
    }

    fun decodeEvent(bundle: Bundle): InferenceEvent? =
        decodeEventPayload(bundle.getString(KEY_TYPE), bundle.getString(KEY_JSON))

    fun decodeEventPayload(type: String?, payload: String?): InferenceEvent? {
        if (type == null) return null
        return when (type) {
            TYPE_QUEUED -> {
                val o = JSONObject(payload ?: "{}")
                InferenceEvent.Queued(o.optInt("ahead", 0))
            }
            TYPE_STARTED -> {
                val o = JSONObject(payload ?: "{}")
                val prov = Provider.fromWire(o.optString("provider"))
                InferenceEvent.Started(
                    Route(
                        provider = prov,
                        modelId = o.optString("modelId"),
                        displayName = o.optString("displayName"),
                        local = o.optBoolean("local", prov.local),
                        upstream = if (o.isNull("upstream")) null else o.optString("upstream"),
                    ),
                )
            }
            TYPE_PROGRESS -> {
                val o = JSONObject(payload ?: "{}")
                InferenceEvent.Progress(
                    stage = o.optString("stage"),
                    completed = if (o.isNull("completed")) null else o.optLong("completed"),
                    total = if (o.isNull("total")) null else o.optLong("total"),
                    unit = if (o.isNull("unit")) null else o.optString("unit"),
                )
            }
            TYPE_DELTA -> InferenceEvent.Delta(payload ?: "")
            TYPE_THINKING -> InferenceEvent.Thinking(payload ?: "")
            TYPE_TOOL_DELTA -> JSONObject(payload ?: "{}").let { InferenceEvent.ToolDelta(it.optString("id"), it.optString("name"), it.optString("args")) }
            TYPE_TOOL_CALL -> JSONObject(payload ?: "{}").let { InferenceEvent.ToolCall(ToolUse(it.optString("id"), it.optString("name"), it.optString("args"))) }
            TYPE_CARRY -> InferenceEvent.Carry(payload ?: "")
            TYPE_COMPLETED -> {
                val o = JSONObject(payload ?: "{}")
                InferenceEvent.Completed(
                    usage = decodeUsage(o.optJSONObject("usage")),
                    finishReason = FinishReason.fromWire(o.optString("finishReason")),
                    serving = decodeServing(o.optJSONObject("serving")),
                )
            }
            TYPE_FAILED -> {
                val o = JSONObject(payload ?: "{}")
                InferenceEvent.Failed(
                    error = InferenceError(
                        code = InferenceErrorCode.fromWire(o.optString("code")),
                        message = o.optString("message", "Inference failed"),
                    ),
                    usage = if (o.isNull("usage")) null else decodeUsage(o.optJSONObject("usage")),
                    serving = decodeServing(o.optJSONObject("serving")),
                )
            }
            TYPE_CANCELLED -> InferenceEvent.Cancelled
            else -> null
        }
    }

    private fun encodeServing(s: ServingInfo): JSONObject = JSONObject().apply {
        s.upstream?.takeIf { it.isNotBlank() }?.let { put("upstream", it) }
        s.serviceTier?.takeIf { it.isNotBlank() }?.let { put("serviceTier", it) }
    }

    private fun decodeServing(o: JSONObject?): ServingInfo? {
        if (o == null) return null
        val upstream = if (o.has("upstream") && !o.isNull("upstream")) o.optString("upstream").takeIf { it.isNotBlank() } else null
        val tier = if (o.has("serviceTier") && !o.isNull("serviceTier")) o.optString("serviceTier").takeIf { it.isNotBlank() } else null
        return if (upstream == null && tier == null) null else ServingInfo(upstream = upstream, serviceTier = tier)
    }

    private fun encodeUsage(u: Usage): JSONObject = JSONObject()
        .put("in", u.inputTokens ?: JSONObject.NULL)
        .put("out", u.outputTokens ?: JSONObject.NULL)
        .put("cached", u.cachedTokens ?: JSONObject.NULL)
        .put("cost", u.costMicrosUsd ?: JSONObject.NULL)
        .put("source", u.costSource.wire)
        .apply { u.metrics?.let { put("metrics", encodeMetrics(it)) } }

    private fun encodeMetrics(m: InferenceMetrics): JSONObject = JSONObject().apply {
        fun putLong(k: String, v: Long?) { if (v != null && v >= 0L) put(k, v) }
        fun putRate(k: String, v: Double?) { if (v != null && v.isFinite() && v >= 0.0) put(k, v) }
        putLong("loadMs", m.loadMs)
        putLong("prefillMs", m.prefillMs)
        putLong("ttftMs", m.ttftMs)
        putLong("totalMs", m.totalMs)
        putLong("prefillTokens", m.prefillTokens)
        putRate("prefillTokPerSec", m.prefillTokPerSec)
        putRate("decodeTokPerSec", m.decodeTokPerSec)
        m.backend?.takeIf { it in ALLOWED_BACKENDS }?.let { put("backend", it) }
        m.kvCacheHit?.let { put("kvCacheHit", it) }
        putLong("contextTokensAfter", m.contextTokensAfter)
        m.cacheMissReason?.takeIf { it in ALLOWED_MISS_REASONS }?.let { put("cacheMissReason", it) }
    }

    private fun decodeUsage(o: JSONObject?): Usage {
        if (o == null) return Usage()
        return Usage(
            inputTokens = if (o.isNull("in")) null else o.optLong("in").takeIf { it >= 0L },
            outputTokens = if (o.isNull("out")) null else o.optLong("out").takeIf { it >= 0L },
            cachedTokens = if (o.isNull("cached")) null else o.optLong("cached").takeIf { it >= 0L },
            costMicrosUsd = if (o.isNull("cost")) null else o.optLong("cost"),
            costSource = CostSource.fromWire(o.optString("source")),
            metrics = decodeMetrics(o.optJSONObject("metrics")),
        )
    }

    private fun decodeMetrics(o: JSONObject?): InferenceMetrics? {
        if (o == null) return null
        fun optNonNegLong(k: String): Long? = if (!o.has(k) || o.isNull(k)) null else o.optLong(k, -1L).takeIf { it >= 0L }
        fun optRate(k: String): Double? = if (!o.has(k) || o.isNull(k)) null else o.optDouble(k, Double.NaN).takeIf { it.isFinite() && it >= 0.0 }
        fun optBool(k: String): Boolean? = if (!o.has(k) || o.isNull(k)) null else o.optBoolean(k)
        fun optEnum(k: String, allowed: Set<String>): String? = if (!o.has(k) || o.isNull(k)) null else o.optString(k).takeIf { it in allowed }
        val m = InferenceMetrics(
            loadMs = optNonNegLong("loadMs"),
            prefillMs = optNonNegLong("prefillMs"),
            ttftMs = optNonNegLong("ttftMs"),
            totalMs = optNonNegLong("totalMs"),
            prefillTokens = optNonNegLong("prefillTokens"),
            prefillTokPerSec = optRate("prefillTokPerSec"),
            decodeTokPerSec = optRate("decodeTokPerSec"),
            backend = optEnum("backend", ALLOWED_BACKENDS),
            kvCacheHit = optBool("kvCacheHit"),
            contextTokensAfter = optNonNegLong("contextTokensAfter"),
            cacheMissReason = optEnum("cacheMissReason", ALLOWED_MISS_REASONS),
        )
        return if (m == InferenceMetrics()) null else m
    }

    private val ALLOWED_BACKENDS = setOf("gpu", "cpu", "npu", "google_tensor")
    private val ALLOWED_MISS_REASONS = setOf("cold", "scope", "history", "config", "channels", "evicted", "unsupported", "disabled")

    private fun parseInputs(arr: JSONArray?): Set<InputModality> {
        if (arr == null) return setOf(InputModality.TEXT)
        val out = LinkedHashSet<InputModality>()
        for (i in 0 until arr.length()) {
            InputModality.fromWire(arr.optString(i))?.let(out::add)
        }
        return if (out.isEmpty()) setOf(InputModality.TEXT) else out
    }

    fun encodeModelSearchQuery(q: CloudModelSearchQuery): Bundle = Bundle().apply {
        val o = JSONObject()
            .put("query", q.query)
            .put("refresh", q.refresh)
            .put("limit", q.limit)
        if (!q.accountId.isNullOrBlank()) o.put("accountId", q.accountId.trim())
        putString(KEY_JSON, o.toString())
    }

    fun decodeModelSearchQuery(bundle: Bundle?): CloudModelSearchQuery {
        val o = runCatching { JSONObject(bundle?.getString(KEY_JSON) ?: "{}") }.getOrDefault(JSONObject())
        return CloudModelSearchQuery(
            query = o.optString("query", "").take(120),
            accountId = o.optString("accountId", "").trim().takeIf { it.isNotEmpty() },
            refresh = o.optBoolean("refresh", false),
            limit = o.optInt("limit", 20).coerceIn(1, 50),
        )
    }

    fun encodeModelSearchResult(r: CloudModelSearchResult): Bundle = Bundle().apply {
        val resultsArr = JSONArray()
        for (m in r.results) {
            val o = JSONObject()
                .put("accountId", m.accountId)
                .put("provider", m.provider.wire)
                .put("modelId", m.modelId)
                .put("label", m.label)
                .put("vision", m.vision)
                .put("active", m.active)
                .put("offered", m.offered)
            if (m.contextTokens != null && m.contextTokens > 0) o.put("contextTokens", m.contextTokens)
            if (m.presetIds.isNotEmpty()) o.put("presetIds", JSONArray(m.presetIds))
            resultsArr.put(o)
        }
        val accountsArr = JSONArray()
        for (a in r.accounts) {
            val o = JSONObject()
                .put("accountId", a.accountId)
                .put("provider", a.provider.wire)
                .put("source", a.source)
                .put("updatedAtMs", a.updatedAtMs)
            if (!a.error.isNullOrBlank()) o.put("error", a.error)
            accountsArr.put(o)
        }
        val root = JSONObject()
            .put("results", resultsArr)
            .put("more", r.more)
            .put("accounts", accountsArr)
        if (!r.errorCode.isNullOrBlank()) root.put("errorCode", r.errorCode)
        if (!r.error.isNullOrBlank()) root.put("error", r.error)
        putString(KEY_TYPE, TYPE_MODEL_SEARCH)
        putString(KEY_JSON, root.toString())
    }

    fun decodeModelSearchResult(bundle: Bundle): CloudModelSearchResult {
        val root = JSONObject(bundle.getString(KEY_JSON) ?: "{}")
        val results = buildList {
            val arr = root.optJSONArray("results") ?: return@buildList
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    CloudModelSearchMatch(
                        accountId = o.optString("accountId"),
                        provider = Provider.fromWire(o.optString("provider")),
                        modelId = o.optString("modelId"),
                        label = o.optString("label"),
                        vision = o.optBoolean("vision", true),
                        contextTokens = if (o.has("contextTokens") && !o.isNull("contextTokens")) o.optInt("contextTokens", -1).takeIf { it > 0 } else null,
                        active = o.optBoolean("active", false),
                        offered = o.optBoolean("offered", false),
                        presetIds = o.optJSONArray("presetIds")?.let { arr ->
                            List(arr.length()) { idx -> arr.optString(idx) }.filter { it.isNotBlank() }
                        }.orEmpty(),
                    ),
                )
            }
        }
        val accounts = buildList {
            val arr = root.optJSONArray("accounts") ?: return@buildList
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    CloudModelSearchAccountStatus(
                        accountId = o.optString("accountId"),
                        provider = Provider.fromWire(o.optString("provider")),
                        source = o.optString("source"),
                        updatedAtMs = o.optLong("updatedAtMs", 0L),
                        error = o.optString("error").takeIf { it.isNotBlank() },
                    ),
                )
            }
        }
        return CloudModelSearchResult(
            results = results,
            more = root.optBoolean("more", false),
            accounts = accounts,
            errorCode = root.optString("errorCode").takeIf { it.isNotBlank() },
            error = root.optString("error").takeIf { it.isNotBlank() },
        )
    }

    fun encodeModelOfferMutation(m: CloudModelOfferMutation): Bundle = Bundle().apply {
        val o = JSONObject()
            .put("accountId", m.accountId)
            .put("operation", m.operation)
            .put("modelId", m.modelId)
            .put("hasLabel", m.hasLabel)
            .put("hasOptions", m.hasOptions)
        if (m.presetId != null) o.put("presetId", m.presetId)
        if (m.hasLabel) o.put("label", m.label ?: JSONObject.NULL)
        if (m.hasOptions) o.put("optionsJson", m.optionsJson ?: JSONObject.NULL)
        putString(KEY_JSON, o.toString())
    }

    fun decodeModelOfferMutation(bundle: Bundle?): CloudModelOfferMutation {
        val o = runCatching { JSONObject(bundle?.getString(KEY_JSON) ?: "{}") }.getOrDefault(JSONObject())
        val hasLabel = o.optBoolean("hasLabel", false)
        val hasOptions = o.optBoolean("hasOptions", false)
        return CloudModelOfferMutation(
            accountId = o.optString("accountId", "").trim(),
            operation = o.optString("operation", "").trim(),
            modelId = o.optString("modelId", "").trim(),
            presetId = if (o.has("presetId") && !o.isNull("presetId")) o.optString("presetId").trim().takeIf { it.isNotEmpty() } else null,
            hasLabel = hasLabel,
            label = if (hasLabel && !o.isNull("label")) o.optString("label") else null,
            hasOptions = hasOptions,
            optionsJson = if (hasOptions && !o.isNull("optionsJson")) o.optString("optionsJson") else null,
        )
    }

    fun encodeModelOfferResult(r: CloudModelOfferResult): Bundle = Bundle().apply {
        val root = JSONObject()
            .put("accountId", r.accountId)
            .put("modelId", r.modelId)
            .put("offerId", r.offerId)
            .put("offered", r.offered)
            .put("changed", r.changed)
        if (!r.errorCode.isNullOrBlank()) root.put("errorCode", r.errorCode)
        if (!r.error.isNullOrBlank()) root.put("error", r.error)
        if (!r.label.isNullOrBlank()) root.put("label", r.label)
        if (!r.optionsJson.isNullOrBlank()) root.put("optionsJson", r.optionsJson)
        if (!r.effectiveOptionsJson.isNullOrBlank()) root.put("effectiveOptionsJson", r.effectiveOptionsJson)
        putString(KEY_TYPE, TYPE_MODEL_OFFER)
        putString(KEY_JSON, root.toString())
    }

    fun decodeModelOfferResult(bundle: Bundle): CloudModelOfferResult {
        val root = JSONObject(bundle.getString(KEY_JSON) ?: "{}")
        val modelId = root.optString("modelId")
        val offerId = if (root.has("offerId") && !root.isNull("offerId")) root.optString("offerId").ifBlank { modelId } else modelId
        return CloudModelOfferResult(
            accountId = root.optString("accountId"),
            modelId = modelId,
            offered = root.optBoolean("offered", false),
            changed = root.optBoolean("changed", false),
            errorCode = root.optString("errorCode").takeIf { it.isNotBlank() },
            error = root.optString("error").takeIf { it.isNotBlank() },
            offerId = offerId,
            label = if (root.has("label") && !root.isNull("label")) root.optString("label").takeIf { it.isNotBlank() } else null,
            optionsJson = if (root.has("optionsJson") && !root.isNull("optionsJson")) root.optString("optionsJson").takeIf { it.isNotBlank() } else null,
            effectiveOptionsJson = if (root.has("effectiveOptionsJson") && !root.isNull("effectiveOptionsJson")) root.optString("effectiveOptionsJson").takeIf { it.isNotBlank() } else null,
        )
    }
}
