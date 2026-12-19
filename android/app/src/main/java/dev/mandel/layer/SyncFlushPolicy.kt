package dev.mandel.layer

/**
 * Flush urgency for writes landing in [LayerProvider].
 *
 * - [URGENT]: pushes to woodear ~3 s later (plus 60 s WorkManager fallback). Used for
 *   security/identity data (`totp.*`, `pass.*`), playback stopping points (`antennapod.ep.*`),
 *   and any write without a lazy hint.
 * - [LAZY]: writes and flushes to the local Layer store immediately (so other apps on the same
 *   phone see the change right away via ContentObserver), WITHOUT triggering an immediate
 *   `syncNow()` or radio wakeup. Piggybacks on the next [URGENT] sync, unmetered Wi-Fi sync,
 *   or periodic sweep.
 */
enum class FlushUrgency {
    URGENT,
    LAZY,
}

object SyncFlushPolicy {
    const val EXTRA_SYNC = "sync"
    const val VALUE_LAZY = "lazy"
    const val VALUE_URGENT = "urgent"

    /** Collection prefixes that default to [FlushUrgency.LAZY] unless explicitly marked urgent. */
    private val LAZY_BY_DEFAULT_PREFIXES = listOf(
        "pods.usage",
        "_meta",
    )

    /**
     * Parses an optional `?sync=lazy` / `?sync=urgent` query suffix from a `LayerProvider` `arg`,
     * returning `(cleanArg, syncHint)`.
     */
    fun stripSyncQuery(arg: String?): Pair<String?, String?> {
        if (arg == null) return null to null
        val q = arg.indexOf('?')
        if (q < 0) return arg to null
        val clean = arg.substring(0, q)
        val query = arg.substring(q + 1)
        val hint = query.split('&')
            .mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq > 0 && part.substring(0, eq) == EXTRA_SYNC) part.substring(eq + 1) else null
            }
            .lastOrNull()
        return clean to hint
    }

    fun forWrite(coll: String, syncHint: String? = null): FlushUrgency {
        when (syncHint?.trim()?.lowercase()) {
            VALUE_LAZY -> return FlushUrgency.LAZY
            VALUE_URGENT -> return FlushUrgency.URGENT
        }
        return if (LAZY_BY_DEFAULT_PREFIXES.any { coll == it || coll.startsWith("$it.") }) {
            FlushUrgency.LAZY
        } else {
            FlushUrgency.URGENT
        }
    }

    fun forBatch(colls: Collection<String>, syncHint: String? = null): FlushUrgency {
        when (syncHint?.trim()?.lowercase()) {
            VALUE_LAZY -> return FlushUrgency.LAZY
            VALUE_URGENT -> return FlushUrgency.URGENT
        }
        return if (colls.isNotEmpty() && colls.all { forWrite(it, null) == FlushUrgency.LAZY }) {
            FlushUrgency.LAZY
        } else {
            FlushUrgency.URGENT
        }
    }
}

/**
 * Pure, JVM-testable dispatcher for [Layer.onChange] flush scheduling so unit tests can verify
 * that [FlushUrgency.LAZY] writes never schedule an immediate `syncNow()` while
 * [FlushUrgency.URGENT] writes schedule both the 3 s in-process push and 60 s fallback.
 */
internal class ChangeFlushCoordinator(
    private val scheduleUrgentPush: () -> Unit,
    private val enqueueUrgentFallback: () -> Unit,
    private val enqueueLazyFlush: () -> Unit,
    private val cancelLazyFlush: () -> Unit,
) {
    fun onChange(urgency: FlushUrgency) {
        when (urgency) {
            FlushUrgency.URGENT -> {
                scheduleUrgentPush()
                enqueueUrgentFallback()
            }
            FlushUrgency.LAZY -> {
                enqueueLazyFlush()
            }
        }
    }

    fun onSyncSucceeded() {
        cancelLazyFlush()
    }
}
