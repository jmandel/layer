package dev.mandel.layer.helm

import org.json.JSONObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** One monotonic clock for a job, its programs and the operations inside each program. */
internal class ProgramBudget(val ms: Long, private val now: () -> Long = { System.nanoTime() / 1_000_000 }) :
    AbstractCoroutineContextElement(Key) {
    private val start = now()
    fun left() = (ms - (now() - start)).coerceAtLeast(0)
    fun limit(maxMs: Int) = left().coerceIn(1, maxMs.toLong()).toInt()

    companion object Key : CoroutineContext.Key<ProgramBudget> {
        fun modelSeconds(args: JSONObject): Int {
            if (!args.has("seconds") || args.isNull("seconds")) return 120
            val n = args.get("seconds") as? Number ?: error("seconds must be a positive integer")
            require(n.toLong() > 0 && n.toLong().toDouble() == n.toDouble()) { "seconds must be a positive integer" }
            return n.toLong().coerceAtMost(3600).toInt()
        }
    }
}
