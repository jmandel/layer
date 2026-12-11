package dev.mandel.layer.totp

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.exp

/**
 * How often and when each account is used, per device, stored in the layer as
 * `totp.usage / <account id>~<device tag>`. Each device writes only its own
 * records, so concurrent use on two phones never overwrites a count.
 *
 * `hist` has one bucket per hour of the week (168), decayed with a 30-day time
 * constant so habits can change; `at` is when the decay was last applied.
 */
data class Usage(val last: Long, val at: Long, val hist: DoubleArray) {
    fun toJson(): JSONObject = JSONObject().put("last", last).put("at", at)
        .put("hist", JSONArray().apply { hist.forEach { put(Math.round(it * 1000) / 1000.0) } })

    companion object {
        fun fromJson(o: JSONObject): Usage {
            val a = o.optJSONArray("hist")
            val h = DoubleArray(Suggest.BUCKETS) { i -> a?.optDouble(i, 0.0) ?: 0.0 }
            return Usage(o.optLong("last"), o.optLong("at"), h)
        }
    }
}

object Suggest {
    const val BUCKETS = 168
    private const val TAU_MS = 30.0 * 24 * 3600 * 1000
    private const val NEW_ACCOUNT_MS = 15 * 60 * 1000L

    fun hourOfWeek(ms: Long, zone: ZoneId): Int {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        return (t.dayOfWeek.value - 1) * 24 + t.hour
    }

    private fun decayed(u: Usage, now: Long): DoubleArray {
        val f = exp(-(now - u.at).coerceAtLeast(0) / TAU_MS)
        return DoubleArray(BUCKETS) { u.hist[it] * f }
    }

    /** The usage record after one more use at [now]. */
    fun record(u: Usage?, now: Long, zone: ZoneId): Usage {
        val h = u?.let { decayed(it, now) } ?: DoubleArray(BUCKETS)
        h[hourOfWeek(now, zone)] += 1.0
        return Usage(now, now, h)
    }

    /**
     * Relevance of an account right now, from its usage on all devices:
     * this hour of the week and its neighbours, the same time on other days,
     * how recently it was used, and a little for overall frequency. Accounts
     * added in the last 15 minutes come first: you usually need the code to
     * finish setting up 2FA.
     */
    fun score(usages: List<Usage>, added: Long, now: Long, zone: ZoneId, newBoost: Boolean = true): Double {
        if (newBoost && now - added in 0 until NEW_ACCOUNT_MS) return 1000.0 - (now - added) / 1000.0
        val hw = hourOfWeek(now, zone)
        val hod = hw % 24
        fun at(h: DoubleArray, i: Int) = h[((i % BUCKETS) + BUCKETS) % BUCKETS]
        var s = 0.0
        for (u in usages) {
            val h = decayed(u, now)
            s += at(h, hw) + 0.5 * (at(h, hw - 1) + at(h, hw + 1)) + 0.25 * (at(h, hw - 2) + at(h, hw + 2))
            var otherDays = 0.0
            for (d in 0 until 7) {
                val i = d * 24 + hod
                if (i != hw) otherDays += at(h, i) + 0.5 * (at(h, i - 1) + at(h, i + 1))
            }
            s += 0.3 * otherDays / 6
            s += 0.02 * h.sum()
            val dt = (now - u.last).coerceAtLeast(0).toDouble()
            s += 3 * exp(-dt / 3_600_000) + exp(-dt / 86_400_000)
        }
        return s
    }

    fun top(
        accounts: List<Account>, usage: Map<String, List<Usage>>, now: Long, zone: ZoneId, k: Int = 3,
    ): List<Account> {
        // A bulk import isn't "just set up 2FA": only boost new accounts added one or two at a time.
        val boost = accounts.count { now - it.added in 0 until NEW_ACCOUNT_MS } <= 2
        return accounts
        .map { it to score(usage[it.id].orEmpty(), it.added, now, zone, boost) }
        .filter { it.second > 0.05 }
        .sortedByDescending { it.second }
        .take(k)
        .map { it.first }
    }
}

/** Type-to-filter ranking. Lower is better; null means no match. */
object Search {
    private fun norm(s: String) = s.lowercase(Locale.ROOT)
    private fun words(s: String) = norm(s).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }

    private fun tokenRank(a: Account, t: String): Int? {
        val issuer = norm(a.issuer)
        val label = norm(a.label)
        val iw = words(a.issuer)
        val lw = words(a.label)
        return when {
            issuer.startsWith(t) -> 0
            iw.any { it.startsWith(t) } -> 1
            label.startsWith(t) || lw.any { it.startsWith(t) } -> 2
            issuer.contains(t) -> 3
            label.contains(t) -> 4
            t.length >= 2 && initials(iw + lw, t) -> 5
            t.length >= 3 && subsequence(issuer, t) -> 6
            else -> null
        }
    }

    private fun initials(ws: List<String>, t: String) = ws.joinToString("") { it.take(1) }.contains(t)

    private fun subsequence(s: String, t: String): Boolean {
        var j = 0
        for (c in s) if (j < t.length && c == t[j]) j++
        return j == t.length
    }

    /** All query tokens must match; rank by their summed rank, then name. */
    fun filter(accounts: List<Account>, query: String): List<Account> {
        val tokens = words(query)
        if (tokens.isEmpty()) return accounts
        return accounts.mapNotNull { a ->
            var total = 0
            for (t in tokens) total += tokenRank(a, t) ?: return@mapNotNull null
            a to total
        }.sortedWith(compareBy({ it.second }, { norm(it.first.title) })).map { it.first }
    }
}

/** Alphabetical order used by the full list. */
val byName: Comparator<Account> = compareBy({ it.title.lowercase(Locale.ROOT) }, { it.label.lowercase(Locale.ROOT) })
