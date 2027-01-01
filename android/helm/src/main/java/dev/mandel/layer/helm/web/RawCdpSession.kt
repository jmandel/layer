package dev.mandel.layer.helm.web

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Tab-scoped raw CDP session with a bounded event ring buffer for synchronous QuickJS callers.
 * Runs on its own dedicated WebSocket so [WebPage]'s internal DOM/Page state never collides with
 * model-driven CDP inspection or automation, and closes cleanly on owner takeover or tab sleep.
 * Numbering goes on from [startSeq], so a cursor from before a reconnect never hides newer events.
 */
internal class RawCdpSession(private val session: CdpSession, startSeq: Long = 1L) : Closeable {
    private data class BufferedEvent(val seq: Long, val method: String, val params: JSONObject, val raw: String, val bytes: Int)

    private class Subscriber(val methods: List<String>, val matcher: ((String) -> Boolean)?, val onEvent: (CdpMatchEvent) -> Unit) {
        fun wants(method: String, raw: String) = named(methods, method) && (matcher == null || matcher.invoke(raw))
    }

    private val lock = Any()
    private val ring = ArrayDeque<BufferedEvent>()
    private var ringBytes = 0
    private var nextSeq = startSeq
    private var dropped = 0L
    /** The last event that can't be read back: evicted, oversized or from an earlier session. */
    private var lostThrough = startSeq - 1
    private val subscribers = mutableListOf<Subscriber>()
    private val closed = AtomicBoolean(false)
    /** Keeps the newest number, so a waiter that comes late still sees what landed before it. */
    private val latestSeq = MutableStateFlow(startSeq - 1)

    val isOpen: Boolean get() = !closed.get() && session.isOpen

    /** The number the next event gets. */
    val currentSeq: Long get() = synchronized(lock) { nextSeq }

    fun onEvent(method: String, params: JSONObject) {
        if (closed.get() || method.isBlank()) return
        // Android writes a slash as \/, and a pattern for a URL wouldn't find it.
        val raw = json("method" to method, "params" to params).toString().replace("\\/", "/")
        val bytes = raw.toByteArray().size
        val (event, interested) = synchronized(lock) {
            if (closed.get()) return
            val id = nextSeq++
            if (bytes > MAX_EVENT_BYTES) {
                dropped++
                lostThrough = id
            } else {
                ring.addLast(BufferedEvent(id, method, params, raw, bytes))
                ringBytes += bytes
                while (ring.size > MAX_EVENTS || ringBytes > MAX_BUFFER_BYTES) {
                    val evicted = ring.removeFirst()
                    ringBytes -= evicted.bytes
                    dropped++
                    lostThrough = maxOf(lostThrough, evicted.seq)
                }
            }
            latestSeq.value = id
            CdpMatchEvent(id, method, if (bytes > MAX_EVENT_BYTES) trimCdpParams(params) else params) to
                subscribers.filter { it.wants(method, raw) }
        }
        interested.forEach { it.onEvent(event) }
    }

    /**
     * Reads what's buffered from [since] on and follows what comes next, with nothing lost or repeated in between.
     * [onEvent] runs on the thread that reads the socket.
     */
    fun subscribe(since: Long, methods: List<String>, match: String?, onEvent: (CdpMatchEvent) -> Unit): CdpSubscription {
        val subscriber = Subscriber(methods, compileMatch(match), onEvent)
        return synchronized(lock) {
            check(isOpen) { "CDP session closed" }
            val initial = ring.filter { it.seq >= since && subscriber.wants(it.method, it.raw) }
                .map { CdpMatchEvent(it.seq, it.method, it.params) }
            subscribers += subscriber
            // A cursor ahead of the count is from before a restart, and says nothing of what came since.
            val missed = since > 0 && (lostThrough >= since || since > nextSeq)
            CdpSubscription(initial, missed) { synchronized(lock) { subscribers -= subscriber } }
        }
    }

    suspend fun call(
        method: String,
        params: JSONObject = JSONObject(),
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): JSONObject {
        check(isOpen) { "CDP session closed" }
        require(method.isNotBlank() && '.' in method) { "Expected CDP method like Domain.command" }
        val boundedTimeout = timeoutMs.coerceIn(100L, MAX_TIMEOUT_MS)
        val limit = maxBytes.coerceIn(MIN_MAX_BYTES, MAX_INLINE_BYTES)
        val result = session.call(method, params, boundedTimeout)
        val size = result.toString().toByteArray().size
        check(size <= limit) {
            "CDP result for $method is $size bytes (limit $limit) — pass {maxBytes: ${minOf(MAX_INLINE_BYTES, size)}} or narrow the request"
        }
        return result
    }

    suspend fun events(
        methods: List<String> = emptyList(),
        since: Long = 0L,
        match: String? = null,
        seconds: Double = 0.0,
        limit: Int = DEFAULT_EVENT_LIMIT,
    ): JSONObject {
        check(isOpen) { "CDP session closed" }
        val cappedLimit = limit.coerceIn(0, MAX_EVENT_LIMIT)
        if (cappedLimit == 0) {
            val (next, drop) = synchronized(lock) { nextSeq to dropped }
            return json("events" to JSONArray(), "next" to next, "dropped" to drop)
        }
        val matcher = compileMatch(match)
        fun matches(e: BufferedEvent): Boolean {
            if (e.seq < since) return false
            if (!named(methods, e.method)) return false
            return matcher == null || matcher(e.raw)
        }

        fun snapshot(): Triple<List<BufferedEvent>, Long, Long> = synchronized(lock) {
            val picked = ArrayList<BufferedEvent>(minOf(cappedLimit, ring.size))
            for (e in ring) {
                if (matches(e)) {
                    picked += e
                    if (picked.size >= cappedLimit) break
                }
            }
            val cursor = if (picked.isNotEmpty()) picked.last().seq + 1 else maxOf(since, nextSeq)
            Triple(picked, cursor, dropped)
        }

        var (picked, cursor, drop) = snapshot()
        val waitMs = (seconds.coerceIn(0.0, MAX_WAIT_SECONDS) * 1000.0).toLong()
        if (picked.isEmpty() && waitMs > 0L) {
            withTimeoutOrNull(waitMs) {
                while (picked.isEmpty()) {
                    check(isOpen) { "CDP session closed" }
                    val seen = synchronized(lock) { nextSeq }
                    val refreshed = snapshot()
                    if (refreshed.first.isNotEmpty()) {
                        picked = refreshed.first
                        cursor = refreshed.second
                        drop = refreshed.third
                        break
                    }
                    latestSeq.first { it >= seen || !isOpen }
                    check(isOpen) { "CDP session closed" }
                    val nextSnap = snapshot()
                    picked = nextSnap.first
                    cursor = nextSnap.second
                    drop = nextSnap.third
                }
            }
        }
        val out = JSONArray()
        for (e in picked) {
            out.put(json("seq" to e.seq, "method" to e.method, "params" to e.params))
        }
        return json("events" to out, "next" to cursor, "dropped" to drop)
    }

    /** Takes no more events, without waiting for the socket. [close] still has to follow. */
    fun retire() {
        synchronized(lock) {
            if (!closed.compareAndSet(false, true)) return
            ring.clear()
            ringBytes = 0
            subscribers.clear()
            latestSeq.value = Long.MAX_VALUE
        }
    }

    override fun close() {
        retire()
        runCatching { session.close() }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 15_000L
        const val MAX_TIMEOUT_MS = 60_000L
        const val MIN_MAX_BYTES = 1_024
        const val DEFAULT_MAX_BYTES = 256 * 1024
        const val MAX_INLINE_BYTES = 4 * 1024 * 1024
        const val DEFAULT_EVENT_LIMIT = 50
        const val MAX_EVENT_LIMIT = 200
        const val MAX_WAIT_SECONDS = 60.0
        const val MAX_EVENTS = 1_000
        const val MAX_BUFFER_BYTES = 4 * 1024 * 1024
        const val MAX_EVENT_BYTES = 512 * 1024

        private val REGEX_LITERAL = Regex("^/(.+)/([a-z]*)$", RegexOption.DOT_MATCHES_ALL)

        /** Names are exact, or a domain such as "Network.". None means any. */
        private fun named(methods: List<String>, method: String) = methods.isEmpty() ||
            methods.any { if (it.endsWith(".")) method.startsWith(it) else method == it }

        internal fun compileMatch(raw: String?): ((String) -> Boolean)? {
            val s = raw?.takeIf { it.isNotEmpty() } ?: return null
            val m = REGEX_LITERAL.matchEntire(s)
            if (m != null) {
                val opts = buildSet {
                    val flags = m.groupValues[2]
                    if ('i' in flags) add(RegexOption.IGNORE_CASE)
                    if ('m' in flags) add(RegexOption.MULTILINE)
                    if ('s' in flags) add(RegexOption.DOT_MATCHES_ALL)
                }
                val regex = Regex(m.groupValues[1], opts)
                return { text -> regex.containsMatchIn(text) }
            }
            return { text -> text.contains(s, ignoreCase = true) }
        }
    }
}
