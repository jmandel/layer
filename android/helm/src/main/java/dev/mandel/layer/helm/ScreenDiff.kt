package dev.mandel.layer.helm

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure sequence diff and bounded observation builder for default screen-change watches.
 * Keeps comparison exact (ordered LCS over full lines) and filters only whole-line UI churn
 * such as clocks, countdowns, and typing indicators unless the caller disables or overrides it.
 */
internal object ScreenDiff {
    private const val MAX_OBSERVATION_BYTES = 4096
    private const val MAX_LINE_CHARS = 400

    private val DEFAULT_NOISE = listOf(
        // Pure wall clocks or timers: "12:04", "12:04 PM", "0:42", "1:02:03"
        Regex("""^(?:\d{1,2}:\d{2}(?::\d{2})?(?:\s*[ap]\.?m\.?)?)$""", RegexOption.IGNORE_CASE),
        // Pure relative ages / countdowns: "just now", "2m ago", "45s left", "3 min remaining"
        Regex("""^(?:just now|now|\d+\s*(?:s|sec|secs|second|seconds|m|min|mins|minute|minutes|h|hr|hrs|hour|hours|d|day|days)\s*(?:ago|left|remaining))$""", RegexOption.IGNORE_CASE),
        // Pure typing / transient activity banners
        Regex("""^(?:typing\.{0,3}|is typing\.{0,3}|.{1,48}\s+is\s+typing\.{0,3}|agent\s+is\s+(?:typing|responding)\.{0,3}|waiting\s+for\s+(?:an?\s+)?agent\.{0,3}|connecting\.{0,3}|loading\.{0,3})$""", RegexOption.IGNORE_CASE),
    )

    internal data class Diff(val added: List<String>, val removed: List<String>) {
        val changed get() = added.isNotEmpty() || removed.isNotEmpty()
    }

    internal fun compileIgnore(patterns: List<String>?): List<(String) -> Boolean> {
        if (patterns == null) return DEFAULT_NOISE.map { re -> { s: String -> re.matches(s) } }
        return patterns.map { raw ->
            val regex = parseRegex(raw)
            if (regex != null) { s: String -> regex.containsMatchIn(s) }
            else { s: String -> s.equals(raw, ignoreCase = true) || s.contains(raw, ignoreCase = true) }
        }
    }

    private fun parseRegex(raw: String): Regex? {
        if (!raw.startsWith("/") || raw.length < 2) return null
        val slash = raw.lastIndexOf('/')
        if (slash <= 0) return null
        val body = raw.substring(1, slash)
        val flags = raw.substring(slash + 1)
        if (flags.any { it !in "ims" }) return null
        val opts = buildSet {
            if ('i' in flags) add(RegexOption.IGNORE_CASE)
            if ('m' in flags) add(RegexOption.MULTILINE)
            if ('s' in flags) add(RegexOption.DOT_MATCHES_ALL)
        }
        return Regex(body, opts)
    }

    internal fun validateIgnore(patterns: List<String>?) {
        if (patterns == null) return
        require(patterns.size <= 16) { "Use at most 16 ignore patterns" }
        for (p in patterns) {
            require(p.isNotEmpty() && p.length <= 256) { "Each ignore pattern must be 1–256 characters" }
            if (p.startsWith("/")) {
                require(parseRegex(p) != null) { "Invalid regex in screen ignore: $p" }
            }
        }
    }

    internal fun linesOf(sample: JSONObject): List<String> {
        val arr = sample.optJSONArray("lines") ?: return emptyList()
        return List(arr.length()) { arr.optString(it) }.filter { it.isNotEmpty() }
    }

    internal fun filterLines(lines: List<String>, matchers: List<(String) -> Boolean>): List<String> {
        if (matchers.isEmpty()) return lines
        return lines.filter { line -> matchers.none { it(line) } }
    }

    /** Ordered LCS line diff, preserving duplicate counts and detecting reordering. */
    internal fun diff(before: List<String>, after: List<String>): Diff {
        var prefix = 0
        val minLen = minOf(before.size, after.size)
        while (prefix < minLen && before[prefix] == after[prefix]) prefix++
        var bEnd = before.size
        var aEnd = after.size
        while (bEnd > prefix && aEnd > prefix && before[bEnd - 1] == after[aEnd - 1]) {
            bEnd--
            aEnd--
        }
        if (prefix == bEnd && prefix == aEnd) return Diff(emptyList(), emptyList())
        if (prefix == bEnd) return Diff(after.subList(prefix, aEnd).toList(), emptyList())
        if (prefix == aEnd) return Diff(emptyList(), before.subList(prefix, bEnd).toList())

        val b = before.subList(prefix, bEnd)
        val a = after.subList(prefix, aEnd)
        val n = b.size
        val m = a.size
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                dp[i][j] = if (b[i] == a[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
        val removed = ArrayList<String>()
        val added = ArrayList<String>()
        var i = 0
        var j = 0
        while (i < n && j < m) {
            when {
                b[i] == a[j] -> { i++; j++ }
                dp[i + 1][j] >= dp[i][j + 1] -> removed.add(b[i++])
                else -> added.add(a[j++])
            }
        }
        while (i < n) removed.add(b[i++])
        while (j < m) added.add(a[j++])
        return Diff(added, removed)
    }

    /** Evaluates a default (no custom check) screen watch step against [storedState]. */
    internal fun evaluate(
        trigger: WatchTrigger.Screen,
        event: JSONObject,
        sample: JSONObject,
        storedState: String,
    ): Pair<String, String?> {
        val app = sample.optString("app")
        val current = linesOf(sample)
        val sampleTruncated = sample.optBoolean("truncated", false)
        val matchers = compileIgnore(trigger.ignore)
        val baselineState = encodeBaseline(app, current)
        val kind = event.optString("kind")

        if (kind == "start") {
            val since = trigger.sinceLines ?: return baselineState to null
            val d = diff(filterLines(since, matchers), filterLines(current, matchers))
            if (!d.changed && (trigger.sinceApp == null || trigger.sinceApp == app)) {
                return baselineState to null
            }
            return baselineState to buildObservation(app, d, sampleTruncated, appChanged = trigger.sinceApp != null && trigger.sinceApp != app)
        }

        val prev = runCatching { JSONObject(storedState) }.getOrNull()
        val prevApp = prev?.optString("app").orEmpty()
        val prevLines = prev?.let(::linesOf) ?: emptyList()
        val d = diff(filterLines(prevLines, matchers), filterLines(current, matchers))
        val appChanged = prevApp.isNotEmpty() && prevApp != app
        if (!d.changed && !appChanged) {
            return storedState to null
        }
        return baselineState to buildObservation(app, d, sampleTruncated, appChanged)
    }

    internal fun appSwitchedObservation(fromApp: String, toApp: String): String =
        JSONObject()
            .put("app", toApp)
            .put("previousApp", fromApp)
            .put("appChanged", true)
            .put("added", JSONArray())
            .put("removed", JSONArray())
            .put("addedCount", 0)
            .put("truncated", false)
            .toString()

    private fun encodeBaseline(app: String, lines: List<String>): String =
        JSONObject().put("app", app).put("lines", JSONArray(lines)).toString()

    private fun clipLine(s: String): Pair<String, Boolean> {
        if (s.length <= MAX_LINE_CHARS) return s to false
        var cut = s.substring(0, MAX_LINE_CHARS)
        if (cut.isNotEmpty() && Character.isHighSurrogate(cut.last())) cut = cut.dropLast(1)
        return "$cut…" to true
    }

    /**
     * Builds an observation JSON guaranteed to fit within 4 KiB UTF-8.
     * Prioritizes the newest added lines (tail of [Diff.added], where chat replies appear),
     * then includes removed lines if space remains.
     */
    internal fun buildObservation(
        app: String,
        diff: Diff,
        sampleTruncated: Boolean,
        appChanged: Boolean = false,
    ): String {
        var truncated = sampleTruncated
        val clippedAdded = diff.added.map { line ->
            val (c, wasClipped) = clipLine(line)
            if (wasClipped) truncated = true
            c
        }
        val clippedRemoved = diff.removed.map { line ->
            val (c, wasClipped) = clipLine(line)
            if (wasClipped) truncated = true
            c
        }

        fun encode(added: List<String>, removed: List<String>, trunc: Boolean): String =
            JSONObject()
                .put("app", app)
                .apply { if (appChanged) put("appChanged", true) }
                .put("added", JSONArray(added))
                .put("removed", JSONArray(removed))
                .put("addedCount", diff.added.size)
                .put("truncated", trunc)
                .toString()

        // Try everything first.
        val full = encode(clippedAdded, clippedRemoved, truncated)
        if (full.toByteArray().size <= MAX_OBSERVATION_BYTES) return full

        // Keep newest added lines first (from the tail, preserving their order).
        val keptAdded = ArrayList<String>()
        for (idx in clippedAdded.indices.reversed()) {
            val candidate = listOf(clippedAdded[idx]) + keptAdded
            if (encode(candidate, emptyList(), true).toByteArray().size <= MAX_OBSERVATION_BYTES) {
                keptAdded.add(0, clippedAdded[idx])
            } else {
                break
            }
        }
        val keptRemoved = ArrayList<String>()
        for (idx in clippedRemoved.indices.reversed()) {
            val candidate = listOf(clippedRemoved[idx]) + keptRemoved
            if (encode(keptAdded, candidate, true).toByteArray().size <= MAX_OBSERVATION_BYTES) {
                keptRemoved.add(0, clippedRemoved[idx])
            } else {
                break
            }
        }
        return encode(keptAdded, keptRemoved, true)
    }

    /**
     * In-turn screen-change wait shared by `ui.wait(...)`, using the exact same LCS diff and
     * whole-line noise filter as default screen watches. Never throws on timeout.
     */
    internal suspend fun waitForChange(
        args: JSONObject,
        budgetLeftMs: () -> Long,
        snapshot: suspend () -> JSONObject,
        sleep: suspend (Long) -> Unit,
    ): JSONObject {
        args.only("seconds", "since", "stableMs", "ignore")
        val seconds = if (args.has("seconds")) {
            val raw = args.get("seconds")
            require(raw is Number && raw.toDouble().isFinite() && raw.toDouble() >= 0.0) { "seconds must be a finite nonnegative number" }
            raw.toDouble()
        } else 10.0
        val stableMs = if (args.has("stableMs")) {
            val raw = args.get("stableMs")
            require(raw is Number && raw.toDouble().isFinite() && raw.toDouble() >= 0.0) { "stableMs must be a finite nonnegative number" }
            raw.toLong().coerceIn(0L, 3_000L)
        } else 600L
        val ignorePatterns = if (args.has("ignore")) {
            val arr = args.optJSONArray("ignore") ?: error("ignore must be an array of strings or regexes")
            List(arr.length()) { arr.opt(it) as? String ?: error("ignore entries must be strings or regexes") }
                .also(::validateIgnore)
        } else null
        val matchers = compileIgnore(ignorePatterns)

        val reserveMs = 3_500L
        val startLeft = budgetLeftMs()
        val maxWaitMs = minOf(Math.round(seconds * 1000.0), maxOf(0L, startLeft - reserveMs)).coerceAtLeast(0L)
        val deadlineLeft = startLeft - maxWaitMs
        val maxChurnMs = minOf(3_000L, maxOf(stableMs * 5, 1_500L))

        suspend fun snapSafe(): JSONObject {
            var tries = 0
            while (true) {
                try {
                    return snapshot()
                } catch (e: Exception) {
                    val msg = e.message.orEmpty()
                    if (msg.contains("phone control is off", true) ||
                        msg.contains("turned off phone", true) ||
                        msg.contains("Open an app on a connected hidden screen", true) ||
                        ++tries >= 3
                    ) throw e
                    val nap = minOf(250L, maxOf(0L, budgetLeftMs() - 2_000L))
                    if (nap > 0) sleep(nap)
                }
            }
        }

        val hasSince = args.has("since")
        val base = if (hasSince) {
            val s = args.optJSONObject("since") ?: error("since must be a snapshot from ui.snapshot() or a prior ui.wait().screen")
            require(s.optJSONArray("lines") != null) { "since must include a lines array" }
            s
        } else snapSafe()

        val baseApp = base.optString("app")
        val baseFiltered = filterLines(linesOf(base), matchers)

        var last = base
        var candidate: JSONObject? = null
        var candidateFiltered: List<String>? = null
        var candidateAt = 0L
        var firstChangeAt = 0L
        var sampledOnce = false

        fun result(changed: Boolean, snap: JSONObject, d: Diff, waitedMs: Long): JSONObject =
            JSONObject()
                .put("changed", changed)
                .put("app", snap.optString("app"))
                .put("added", JSONArray(d.added))
                .put("removed", JSONArray(d.removed))
                .put("truncated", snap.optBoolean("truncated", false))
                .put("waitedMs", waitedMs)
                .put("screen", snap)

        while (true) {
            val cur = if (!sampledOnce && !hasSince && maxWaitMs == 0L) base else snapSafe()
            sampledOnce = true
            last = cur
            val elapsed = maxOf(0L, startLeft - budgetLeftMs())
            val curFiltered = filterLines(linesOf(cur), matchers)
            val d = diff(baseFiltered, curFiltered)
            val changed = d.changed || (baseApp.isNotEmpty() && cur.optString("app") != baseApp)

            if (changed) {
                if (candidate == null) {
                    candidate = cur
                    candidateFiltered = curFiltered
                    candidateAt = elapsed
                    firstChangeAt = elapsed
                } else if (candidateFiltered != curFiltered || candidate.optString("app") != cur.optString("app")) {
                    candidate = cur
                    candidateFiltered = curFiltered
                    candidateAt = elapsed
                }
                val settled = stableMs == 0L || (elapsed - candidateAt) >= stableMs || (elapsed - firstChangeAt) >= maxChurnMs
                if (settled || budgetLeftMs() <= deadlineLeft) {
                    return result(true, cur, d, elapsed)
                }
            } else {
                candidate = null
                candidateFiltered = null
                if (budgetLeftMs() <= deadlineLeft) {
                    return result(false, cur, Diff(emptyList(), emptyList()), elapsed)
                }
            }
            val nap = minOf(250L, maxOf(0L, budgetLeftMs() - deadlineLeft))
            if (nap <= 0L) {
                val c = candidate
                val waited = maxOf(0L, startLeft - budgetLeftMs())
                return if (c != null) {
                    val cf = filterLines(linesOf(c), matchers)
                    result(true, c, diff(baseFiltered, cf), waited)
                } else {
                    result(false, last, Diff(emptyList(), emptyList()), waited)
                }
            }
            sleep(nap)
        }
    }
}
