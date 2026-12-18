package dev.mandel.layer.pods.sync

import kotlin.math.abs

/** A record's fields: values are Long, Boolean or String. A missing field reads as its default. */
typealias Fields = Map<String, Any>

/**
 * Three-way merges between local SQLite, Layer remote state, and the per-collection base.
 * Compatible with AntennaPod L (`forks/antennapod/layer/sync/.../Merge.kt`).
 */
object Merge {
    data class Outcome(val result: Fields, val toLayer: Fields, val toLocal: Fields)

    fun fields(
        local: Fields,
        base: Fields?,
        remote: Fields?,
        defaults: Fields,
        first: Boolean,
        keepLocal: Set<String> = emptySet(),
        remoteNewer: Boolean = false,
    ): Outcome {
        val names = defaults.keys + local.keys + base.orEmpty().keys + remote.orEmpty().keys
        val result = mutableMapOf<String, Any>()
        val toLayer = mutableMapOf<String, Any>()
        val toLocal = mutableMapOf<String, Any>()
        for (f in names) {
            val d = defaults[f]
            val l = local[f] ?: d
            val b = base?.get(f) ?: d
            val r = remote?.get(f) ?: d
            val v = when {
                f in keepLocal || remote == null -> l
                first -> if (remote.containsKey(f)) r else l
                l != b && r != b -> if (remoteNewer) r else l
                l != b -> l
                else -> r
            } ?: continue
            if (v != d) result[f] = v
            if (v != r) toLayer[f] = v
            if (v != l) toLocal[f] = v
        }
        return Outcome(result, toLayer, toLocal)
    }

    fun present(local: Boolean, base: Boolean, remote: Boolean, first: Boolean): Boolean = when {
        first -> local || remote
        local != base -> local
        else -> remote
    }

    /**
     * Rules-timeline cross-device handoff safety:
     * If remote and local programme durations differ by 5..60 s (e.g. dynamic ad splice
     * difference between two devices), back up by `|Δdur|` so the user never misses audio.
     */
    fun adjustPositionForDurationDelta(
        remotePosMs: Long,
        remoteDurMs: Long,
        localDurMs: Long,
    ): Long {
        if (remotePosMs <= 0L) return 0L
        if (remoteDurMs <= 0L || localDurMs <= 0L) return remotePosMs
        val delta = abs(remoteDurMs - localDurMs)
        return if (delta in 5_000L..60_000L) {
            (remotePosMs - delta).coerceAtLeast(0L)
        } else {
            remotePosMs
        }
    }
}

/**
 * Sort keys for ordered lists: strings over 0-9a-z compared lexicographically,
 * never ending in '0', so there is always a key strictly between any two.
 */
object SortKeys {
    private const val DIGITS = "0123456789abcdefghijklmnopqrstuvwxyz"

    fun between(a: String?, b: String?): String {
        require(b == null || (a ?: "") < b) { "no key between $a and $b" }
        return mid(a ?: "", b)
    }

    fun spread(a: String?, b: String?, n: Int): List<String> {
        if (n <= 0) return emptyList()
        val m = between(a, b)
        val left = (n - 1) / 2
        return spread(a, m, left) + m + spread(m, b, n - 1 - left)
    }

    private fun mid(a: String, b: String?): String {
        if (b != null) {
            var n = 0
            while (n < b.length && (a.getOrNull(n) ?: '0') == b[n]) n++
            if (n > 0) return b.substring(0, n) + mid(if (n < a.length) a.substring(n) else "", b.substring(n))
        }
        val da = if (a.isNotEmpty()) DIGITS.indexOf(a[0]) else 0
        val db = if (b != null) DIGITS.indexOf(b[0]) else DIGITS.length
        if (db - da > 1) return DIGITS[(da + db) / 2].toString()
        if (b != null && b.length > 1) return b.substring(0, 1)
        return DIGITS[da] + mid(if (a.isNotEmpty()) a.substring(1) else "", null)
    }
}

object ListOrder {
    fun keys(
        localOrder: List<String>,
        members: Set<String>,
        keys: Map<String, String>,
        baseKeys: Map<String, String>,
        first: Boolean,
    ): Map<String, String> {
        val local = localOrder.filter { it in members }.distinct()
        val out = HashMap(keys.filterKeys { it in members })
        val agreed = local.filter { it in baseKeys }
        val reordered = !first && agreed != agreed.sortedWith(compareBy({ baseKeys[it] }, { it }))
        if (reordered) {
            val keyed = local.indices.filter { local[it] in out }
            val keep = longestIncreasing(keyed.map { out.getValue(local[it]) }).map { keyed[it] }.toSet()
            var i = 0
            while (i < local.size) {
                if (i in keep) { i++; continue }
                var j = i
                while (j < local.size && j !in keep) j++
                val lo = if (i > 0) out[local[i - 1]] else null
                val hi = if (j < local.size) out[local[j]] else null
                SortKeys.spread(lo, hi, j - i).forEachIndexed { k, key -> out[local[i + k]] = key }
                i = j
            }
        } else {
            val ordered = out.keys.sortedWith(compareBy({ out[it] }, { it })).toMutableList()
            var i = 0
            while (i < local.size) {
                if (local[i] in out) { i++; continue }
                var j = i
                while (j < local.size && local[j] !in out) j++
                val pred = local.subList(0, i).lastOrNull { it in out }
                val pos = if (pred == null) 0 else ordered.indexOf(pred) + 1
                val lo = if (pos > 0) out[ordered[pos - 1]] else null
                val hi = ordered.getOrNull(pos)?.let { out[it] }?.takeIf { lo == null || it > lo }
                val run = local.subList(i, j)
                SortKeys.spread(lo, hi, run.size).forEachIndexed { k, key -> out[run[k]] = key }
                ordered.addAll(pos, run)
                i = j
            }
        }
        for (m in members.sorted()) if (m !in out) out[m] = SortKeys.between(out.values.maxOrNull(), null)
        return out
    }

    fun order(keys: Map<String, String>): List<String> = keys.keys.sortedWith(compareBy({ keys[it] }, { it }))

    internal fun longestIncreasing(xs: List<String>): List<Int> {
        if (xs.isEmpty()) return emptyList()
        val tails = mutableListOf<Int>()
        val prev = IntArray(xs.size) { -1 }
        for (i in xs.indices) {
            var lo = 0
            var hi = tails.size
            while (lo < hi) {
                val m = (lo + hi) / 2
                if (xs[tails[m]] < xs[i]) lo = m + 1 else hi = m
            }
            if (lo > 0) prev[i] = tails[lo - 1]
            if (lo == tails.size) tails.add(i) else tails[lo] = i
        }
        val out = mutableListOf<Int>()
        var k = tails.last()
        while (k >= 0) { out.add(k); k = prev[k] }
        return out.reversed()
    }
}
