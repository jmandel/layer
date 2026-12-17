package dev.mandel.antennapod.layer

/** A record's fields: values are Long, Boolean or String. A missing field reads as its default. */
typealias Fields = Map<String, Any>

/**
 * Three-way merges between AntennaPod's database (local), the layer (remote)
 * and what both agreed at the last sync (base, kept on this device). Whatever
 * the app changed since base goes to the layer; everything else comes from the
 * layer. Applying the layer's value locally makes local equal base again, so
 * nothing is written back: that's what keeps changes from echoing.
 */
object Merge {
    /**
     * [toLayer]: fields to write to the layer; [toLocal]: fields to apply to the app; [result]: the new base.
     * [held]: a remote position was not applied because it belongs to a different-length file.
     */
    data class Outcome(val result: Fields, val toLayer: Fields, val toLocal: Fields, val held: Boolean = false)

    /** Field of an episode record: the duration (ms) of the file the record's `pos` was measured in. */
    const val DURATION = "dur"

    /** Two files whose durations differ by more than this don't share positions. */
    const val DURATION_TOLERANCE_MS = 60_000L

    /**
     * Whether a position measured in a file of [remoteDuration] ms can be applied to this
     * device's file of [localDuration] ms. Unknown durations (null, 0: records from older
     * versions, episodes not downloaded and without a feed duration) don't block it.
     */
    fun sameTimeline(localDuration: Long, remoteDuration: Long?): Boolean =
        remoteDuration == null || remoteDuration <= 0 || localDuration <= 0 ||
            kotlin.math.abs(localDuration - remoteDuration) <= DURATION_TOLERANCE_MS

    /**
     * Merge an episode record. Like [fields], plus the [DURATION] guard: hosts that insert
     * ads at download time give each device a different file, so a position only crosses
     * between files of about the same length. A remote position from a different-length
     * file is neither applied nor overwritten (unless this device's position changed, which
     * goes to the layer as usual), so two devices with different files don't ping-pong.
     * Whenever `pos` goes to the layer, [DURATION] goes with it ([localDuration], 0 if unknown).
     * [DURATION] is never applied locally and isn't kept in the base.
     */
    fun episode(
        local: Fields,
        localDuration: Long,
        base: Fields?,
        remote: Fields?,
        defaults: Fields,
        first: Boolean,
        keepLocal: Set<String> = emptySet(),
        remoteNewer: Boolean = false,
    ): Outcome {
        val remoteDuration = remote?.get(DURATION) as? Long
        val r = remote?.minus(DURATION)
        val mismatch = r != null && r.containsKey("pos") && !sameTimeline(localDuration, remoteDuration)
        val o = fields(local, base?.minus(DURATION), r, defaults, first, keepLocal, remoteNewer,
            ignoreRemote = if (mismatch) setOf("pos") else emptySet())
        val toLayer = if ("pos" in o.toLayer) o.toLayer + (DURATION to localDuration.coerceAtLeast(0L)) else o.toLayer
        val held = mismatch && (r.orEmpty()["pos"] ?: defaults["pos"]) != (local["pos"] ?: defaults["pos"])
        return Outcome(o.result, toLayer, o.toLocal, held)
    }

    /**
     * Merge one record field by field. [remote] null means the layer has no
     * such record (never written, or the layer was reset): the app's values
     * stand and are written. On a collection's [first] sync the layer wins
     * wherever it has a value, so importing old data on a second phone can't
     * overwrite newer progress. Fields in [keepLocal] always keep the app's
     * value (e.g. the position of the episode that is playing). Fields in
     * [ignoreRemote] keep the app's value too, but are written only if the app
     * changed them since base.
     */
    fun fields(
        local: Fields,
        base: Fields?,
        remote: Fields?,
        defaults: Fields,
        first: Boolean,
        keepLocal: Set<String> = emptySet(),
        remoteNewer: Boolean = false,
        ignoreRemote: Set<String> = emptySet(),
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
                f in keepLocal || f in ignoreRemote || remote == null -> l
                first -> if (remote.containsKey(f)) r else l
                // Both sides changed since they last agreed: the newer one wins
                // (for episodes, the later playedAt), not automatically this device.
                l != b && r != b -> if (remoteNewer) r else l
                l != b -> l
                else -> r
            } ?: continue
            if (v != d) result[f] = v
            if (v != r && (f !in ignoreRemote || (!first && l != b))) toLayer[f] = v
            if (v != l) toLocal[f] = v
        }
        return Outcome(result, toLayer, toLocal)
    }

    /** Whether a record (subscription, queue entry) exists after merging: the side that changed since base wins. */
    fun present(local: Boolean, base: Boolean, remote: Boolean, first: Boolean): Boolean = when {
        first -> local || remote
        local != base -> local
        else -> remote
    }
}

/**
 * Sort keys for ordered lists: strings over 0-9a-z compared as plain strings,
 * never ending in '0', so there is always room for another key between two.
 */
object SortKeys {
    private const val DIGITS = "0123456789abcdefghijklmnopqrstuvwxyz"

    /** A key strictly between [a] and [b]; null means open-ended. */
    fun between(a: String?, b: String?): String {
        require(b == null || (a ?: "") < b) { "no key between $a and $b" }
        return mid(a ?: "", b)
    }

    /** [n] increasing keys between [a] and [b], kept short by splitting the gap evenly. */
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

/** Ordering of a synced list (the queue): one record per member, ordered by (sort key, id). */
object ListOrder {
    /**
     * Sort keys for every id in [members].
     * - [localOrder]: the app's order (ids the app knows).
     * - [keys]: current keys, from the layer, else from base.
     * - [baseKeys]: keys as of the last sync.
     * If the app reordered since base, its order wins: the longest run of
     * items whose keys already increase keeps them and only the rest get new
     * keys (so a move rewrites one key, not the list). Otherwise the layer's
     * order stands and items new in the app go right after the item they
     * follow locally.
     */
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

    /** Ids in list order. */
    fun order(keys: Map<String, String>): List<String> = keys.keys.sortedWith(compareBy({ keys[it] }, { it }))

    /** Indices of a longest strictly increasing subsequence. */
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
