package dev.mandel.layer.inference.providers

import dev.mandel.layer.client.inference.ChatMessage
import dev.mandel.layer.client.inference.ToolDef
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

/**
 * Pure Kotlin single-slot conversation KV-cache matcher for [GemmaEngine].
 *
 * Keeps all prefix-matching, canonical JSON argument serialization, image hashing,
 * and caller/scope isolation logic independent of JNI so it can be exhaustively
 * unit-tested on the JVM.
 */
internal object GemmaConversationCache {
    const val SERIALIZER_VERSION = 1

    enum class Role { USER, MODEL, TOOL }

    data class MessageFingerprint(val role: Role, val digest: String)

    data class PrefaceKey(
        val callerUid: Int,
        val callerPackage: String,
        val engineGeneration: Long,
        val modelId: String,
        val contextTokens: Int,
        val systemDigest: String,
        val toolsDigest: String,
        val temperatureBits: Long,
        val topK: Int,
        val topPBits: Long,
        val maxOutputTokens: Int,
        val serializerVersion: Int = SERIALIZER_VERSION,
    )

    data class PrefaceEntry<T>(
        val key: PrefaceKey,
        val handle: T,
        val lastUsedElapsedMs: Long,
    )

    /** Single-resident slot holding at most one prefilled static-preface conversation handle. */
    class PrefaceSlot<T>(
        private val isAlive: (T) -> Boolean,
        private val closeHandle: (T) -> Unit,
    ) {
        private var current: PrefaceEntry<T>? = null

        val hasResident: Boolean get() = current != null

        fun peekMatching(key: PrefaceKey?): T? {
            if (key == null) return null
            val cached = current ?: return null
            if (!isAlive(cached.handle)) {
                current = null
                return null
            }
            return if (cached.key == key) cached.handle else null
        }

        fun put(entry: PrefaceEntry<T>) {
            val prev = current
            current = entry
            if (prev != null && prev.handle !== entry.handle) {
                runCatching { closeHandle(prev.handle) }
            }
        }

        fun clear() {
            val prev = current
            current = null
            if (prev != null) {
                runCatching { closeHandle(prev.handle) }
            }
        }
    }

    data class ConversationKey(
        val callerUid: Int,
        val callerPackage: String,
        val scope: String,
        val engineGeneration: Long,
        val modelId: String,
        val contextTokens: Int,
        val systemDigest: String,
        val toolsDigest: String,
        val temperatureBits: Long,
        val topK: Int,
        val topPBits: Long,
        val maxOutputTokens: Int,
        val serializerVersion: Int = SERIALIZER_VERSION,
    )

    data class Entry<T>(
        val key: ConversationKey,
        val handle: T,
        val prefix: List<MessageFingerprint>,
        val tokenCount: Int?,
        val lastUsedElapsedMs: Long,
    )

    sealed interface TakeResult<out T> {
        data class Hit<T>(val entry: Entry<T>) : TakeResult<T>
        data class Miss(val reason: String) : TakeResult<Nothing>
    }

    /** Single-resident slot holding at most one idle native conversation handle. */
    class Slot<T>(
        private val isAlive: (T) -> Boolean,
        private val closeHandle: (T) -> Unit,
    ) {
        private var current: Entry<T>? = null
        private var lastDiscardReason: String? = null

        val hasResident: Boolean get() = current != null

        fun takeIfReusable(
            key: ConversationKey?,
            incoming: List<MessageFingerprint>?,
        ): TakeResult<T> {
            val cached = current
            if (key == null || incoming == null) {
                if (cached != null) clear("scope")
                return TakeResult.Miss("scope")
            }
            if (cached == null) {
                val reason = lastDiscardReason ?: "cold"
                lastDiscardReason = null
                return TakeResult.Miss(reason)
            }
            if (!isAlive(cached.handle)) {
                current = null
                lastDiscardReason = null
                return TakeResult.Miss("evicted")
            }
            val mismatch = mismatchReason(cached, key, incoming)
            if (mismatch != null) {
                current = null
                lastDiscardReason = null
                runCatching { closeHandle(cached.handle) }
                return TakeResult.Miss(mismatch)
            }
            current = null
            lastDiscardReason = null
            return TakeResult.Hit(cached)
        }

        fun put(entry: Entry<T>) {
            val prev = current
            current = entry
            lastDiscardReason = null
            if (prev != null && prev.handle !== entry.handle) {
                runCatching { closeHandle(prev.handle) }
            }
        }

        fun clear(discardReason: String? = null) {
            val prev = current
            current = null
            lastDiscardReason = discardReason
            if (prev != null) {
                runCatching { closeHandle(prev.handle) }
            }
        }

        fun recordDiscardReason(reason: String) {
            if (current == null) lastDiscardReason = reason
        }

        private fun mismatchReason(
            cached: Entry<T>,
            key: ConversationKey,
            incoming: List<MessageFingerprint>,
        ): String? {
            if (cached.key.callerUid != key.callerUid ||
                cached.key.callerPackage != key.callerPackage ||
                cached.key.scope != key.scope
            ) return "scope"
            if (cached.key != key) return "config"
            if (incoming.size != cached.prefix.size + 1) return "history"
            if (incoming.last().role !in setOf(Role.USER, Role.TOOL)) return "history"
            for (i in cached.prefix.indices) {
                if (incoming[i] != cached.prefix[i]) return "history"
            }
            return null
        }
    }

    fun buildPrefaceKey(
        callerUid: Int,
        callerPackage: String,
        engineGeneration: Long,
        modelId: String,
        contextTokens: Int,
        chat: ResolvedConversation,
        temperature: Float,
        topK: Int,
        topP: Double,
        maxOutputTokens: Int,
    ): PrefaceKey? {
        val toolsDigest = digestTools(chat.chat.tools) ?: return null
        return PrefaceKey(
            callerUid = callerUid,
            callerPackage = callerPackage,
            engineGeneration = engineGeneration,
            modelId = modelId,
            contextTokens = contextTokens,
            systemDigest = sha256 { writeString(chat.chat.system) },
            toolsDigest = toolsDigest,
            temperatureBits = java.lang.Double.doubleToRawLongBits(temperature.toDouble().coerceIn(0.0, 2.0)),
            topK = topK,
            topPBits = java.lang.Double.doubleToRawLongBits(topP),
            maxOutputTokens = maxOutputTokens.coerceAtLeast(1),
        )
    }

    fun buildKey(
        callerUid: Int,
        callerPackage: String,
        scope: String?,
        engineGeneration: Long,
        modelId: String,
        contextTokens: Int,
        chat: ResolvedConversation,
        temperature: Float,
        topK: Int,
        topP: Double,
        maxOutputTokens: Int,
    ): ConversationKey? {
        val cleanScope = scope?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 } ?: return null
        val toolsDigest = digestTools(chat.chat.tools) ?: return null
        return ConversationKey(
            callerUid = callerUid,
            callerPackage = callerPackage,
            scope = cleanScope,
            engineGeneration = engineGeneration,
            modelId = modelId,
            contextTokens = contextTokens,
            systemDigest = sha256 { writeString(chat.chat.system) },
            toolsDigest = toolsDigest,
            temperatureBits = java.lang.Double.doubleToRawLongBits(temperature.toDouble().coerceIn(0.0, 2.0)),
            topK = topK,
            topPBits = java.lang.Double.doubleToRawLongBits(topP),
            maxOutputTokens = maxOutputTokens.coerceAtLeast(1),
        )
    }

    /**
     * Fingerprints the exact native message sequence that [GemmaChat.messages] constructs,
     * including grouped consecutive tool responses and resolved image bytes.
     * Returns null if any tool call arguments cannot be parsed canonically.
     */
    fun fingerprintMessages(c: ResolvedConversation): List<MessageFingerprint>? {
        val out = ArrayList<MessageFingerprint>()
        val results = ArrayList<Pair<String, String>>()
        fun flushTool() {
            if (results.isEmpty()) return
            val digest = sha256 {
                writeInt(Role.TOOL.ordinal)
                writeInt(results.size)
                for ((name, output) in results) {
                    writeString(name)
                    writeString(output)
                }
            }
            out += MessageFingerprint(Role.TOOL, digest)
            results.clear()
        }
        for (m in c.chat.messages) {
            if (m is ChatMessage.ToolResult) {
                results += m.name to m.output
                continue
            }
            flushTool()
            when (m) {
                is ChatMessage.User -> {
                    val digest = sha256 {
                        writeInt(Role.USER.ordinal)
                        val imgs = m.images.mapNotNull { idx -> c.image(idx)?.let { bytes -> bytes } }
                        writeInt(imgs.size)
                        for (bytes in imgs) {
                            writeInt(bytes.size)
                            write(bytes)
                        }
                        writeString(m.text)
                    }
                    out += MessageFingerprint(Role.USER, digest)
                }
                is ChatMessage.Assistant -> {
                    val canonicalCalls = ArrayList<Pair<String, String>>(m.calls.size)
                    for (call in m.calls) {
                        val canon = canonicalizeJsonObject(call.arguments.ifBlank { "{}" }) ?: return null
                        canonicalCalls += call.name to canon
                    }
                    out += fingerprintAssistant(m.text, canonicalCalls)
                }
                is ChatMessage.ToolResult -> Unit
            }
        }
        flushTool()
        return out
    }

    fun fingerprintAssistant(text: String, canonicalCalls: List<Pair<String, String>>): MessageFingerprint {
        val digest = sha256 {
            writeInt(Role.MODEL.ordinal)
            writeString(text)
            writeInt(canonicalCalls.size)
            for ((name, args) in canonicalCalls) {
                writeString(name)
                writeString(args)
            }
        }
        return MessageFingerprint(Role.MODEL, digest)
    }

    private fun digestTools(tools: List<ToolDef>): String? {
        val canonSchemas = ArrayList<String>(tools.size)
        for (t in tools) {
            val schema = canonicalizeJsonObject(t.parameters.ifBlank { "{}" }) ?: return null
            canonSchemas += schema
        }
        return sha256 {
            writeInt(tools.size)
            for (i in tools.indices) {
                writeString(tools[i].name)
                writeString(tools[i].description)
                writeString(canonSchemas[i])
            }
        }
    }

    /** Recursively sorts object keys and normalizes whole doubles identically to [GemmaChat.json]. */
    fun canonicalizeJsonObject(raw: String): String? = runCatching {
        val obj = JSONObject(raw)
        val sb = StringBuilder()
        appendCanonical(obj, sb)
        sb.toString()
    }.getOrNull()

    fun canonicalizeMap(map: Map<*, *>): String? = runCatching {
        val normalized = GemmaChat.json(map) as? JSONObject ?: return null
        val sb = StringBuilder()
        appendCanonical(normalized, sb)
        sb.toString()
    }.getOrNull()

    private fun appendCanonical(v: Any?, sb: StringBuilder) {
        when (v) {
            null, JSONObject.NULL -> sb.append("null")
            is Boolean -> sb.append(if (v) "true" else "false")
            is String -> sb.append(JSONObject.quote(v))
            is Number -> {
                val d = v.toDouble()
                require(d.isFinite()) { "Non-finite number" }
                if (d == Math.rint(d) && Math.abs(d) < 1e15) sb.append(d.toLong())
                else sb.append(d.toString())
            }
            is JSONArray -> {
                sb.append('[')
                for (i in 0 until v.length()) {
                    if (i > 0) sb.append(',')
                    appendCanonical(v.get(i), sb)
                }
                sb.append(']')
            }
            is JSONObject -> {
                sb.append('{')
                val keys = v.keys().asSequence().toList().sorted()
                for (i in keys.indices) {
                    if (i > 0) sb.append(',')
                    sb.append(JSONObject.quote(keys[i])).append(':')
                    appendCanonical(v.get(keys[i]), sb)
                }
                sb.append('}')
            }
            else -> throw IllegalArgumentException("Unsupported JSON value: ${v.javaClass.name}")
        }
    }

    private fun sha256(write: DataOutputStream.() -> Unit): String {
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { it.write() }
        val bytes = MessageDigest.getInstance("SHA-256").digest(baos.toByteArray())
        val hex = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val b = bytes[i].toInt() and 0xFF
            hex[i * 2] = digits[b ushr 4]
            hex[i * 2 + 1] = digits[b and 0x0F]
        }
        return String(hex)
    }

    private fun DataOutputStream.writeString(s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }
}
