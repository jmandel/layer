package dev.mandel.layer.helm

import android.database.sqlite.SQLiteDatabase
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

internal data class HourlyActivity(val startedAt: Long, val turns: Int, val modelCalls: Int, val toolCalls: Int)
internal data class DailyModelTokens(val day: LocalDate, val tokens: List<Long>)
internal data class ModelShare(val label: String, val tokens: Long, val percent: Int)

internal data class ActivitySnapshot(
    val hourly: List<HourlyActivity> = emptyList(),
    val turns24h: Int = 0,
    val activeChats24h: Int = 0,
    val tools24h: Int = 0,
    val dailyTokens7d: List<DailyModelTokens> = emptyList(),
    val tokens7dTotal: Long = 0,
    val inputTokens7d: Long = 0,
    val cachedInputTokens7d: Long = 0,
    val topModels7d: List<ModelShare> = emptyList(),
    val cachePercent: Int? = null,
    val hasHistory: Boolean = false,
    val today: List<HourlyActivity> = emptyList(),
)

internal const val ACTIVITY_SQL = """
    SELECT chat_id, turn_id, kind, started_at, model_id, input_tokens, output_tokens, cached_tokens
    FROM turn_traces WHERE started_at BETWEEN ? AND ? ORDER BY started_at"""

internal fun SQLiteDatabase.readActivity(now: Long): ActivitySnapshot {
    val zone = ZoneId.systemDefault()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val days = List(7) { today.minusDays(6L - it) }
    val starts = days.map { it.atStartOfDay(zone).toInstant().toEpochMilli() }
    val since = now - 24 * HOUR
    val rolling = HourBuckets(since, 24)
    val midnight = starts.last()
    val local = HourBuckets(midnight, ((now - midnight) / HOUR).toInt() + 1)
    val chats = mutableSetOf<String>()
    val byModel = mutableMapOf<String?, LongArray>()
    var input = 0L
    var reportedInput = 0L
    var cached = 0L
    var day = 0
    var hasHistory = false
    rawQuery(ACTIVITY_SQL, arrayOf(starts.first().toString(), now.toString())).use { c ->
        while (c.moveToNext()) {
            hasHistory = true
            val tool = c.getString(2) == "tool"
            val at = c.getLong(3)
            if (at >= since || at >= midnight) {
                val chat = c.getString(0)
                val turn = chat to c.getString(1)
                if (at >= since) {
                    chats += chat
                    rolling.record(at, turn, tool)
                }
                if (at >= midnight) local.record(at, turn, tool)
            }
            if (tool) continue
            while (day < 6 && at >= starts[day + 1]) day++
            val prompt = c.getLong(5).coerceAtLeast(0)
            input += prompt
            if (!c.isNull(7)) {
                reportedInput += prompt
                cached += c.getLong(7).coerceIn(0, prompt)
            }
            val tokens = prompt + c.getLong(6).coerceAtLeast(0)
            val model = c.getString(4)?.takeIf { it.isNotBlank() }
            if (tokens > 0) byModel.getOrPut(model) { LongArray(7) }[day] += tokens
        }
    }
    val totals = byModel.mapValues { it.value.sum() }
    val total = totals.values.sum()
    val top = totals.keys.filterNotNull().sortedWith(compareByDescending<String> { totals[it] }.thenBy { it }).take(2)
    val other = byModel.filterKeys { it !in top }.values
    val daily = days.mapIndexed { i, date ->
        DailyModelTokens(date, buildList {
            for (model in top) add(byModel.getValue(model)[i])
            if (other.isNotEmpty()) add(other.sumOf { it[i] })
        })
    }
    fun share(label: String, n: Long) = ModelShare(label, n, (100.0 * n / total).roundToInt())
    val shares = buildList {
        for (model in top) add(share(model, totals.getValue(model)))
        if (other.isNotEmpty()) add(share("Other", other.sumOf { it.sum() }))
    }
    val hours = rolling.snapshot()
    return ActivitySnapshot(hours, hours.sumOf { it.turns }, chats.size, hours.sumOf { it.toolCalls },
        daily, total, input, cached, shares,
        if (reportedInput > 0) (100.0 * cached / reportedInput).roundToInt() else null, hasHistory, local.snapshot())
}

// Count a multi-call turn in the hour of its first visible call, even across retries.
private class HourBuckets(private val start: Long, size: Int) {
    private val seen = mutableSetOf<Pair<String, String>>()
    private val turns = IntArray(size)
    private val models = IntArray(size)
    private val tools = IntArray(size)

    fun record(at: Long, turn: Pair<String, String>, tool: Boolean) {
        val i = ((at - start) / HOUR).toInt().coerceAtMost(turns.lastIndex)
        if (seen.add(turn)) turns[i]++
        if (tool) tools[i]++ else models[i]++
    }

    fun snapshot() = turns.indices.map { HourlyActivity(start + it * HOUR, turns[it], models[it], tools[it]) }
}

internal data class RoutineCounts(val ok: Int = 0, val failed: Int = 0, val missed: Int = 0) {
    val total get() = ok + failed + missed

    fun add(kind: ResultKind) = when (kind) {
        ResultKind.Success -> copy(ok = ok + 1)
        ResultKind.Failed -> copy(failed = failed + 1)
        ResultKind.Missed -> copy(missed = missed + 1)
        ResultKind.Running, ResultKind.Stopped -> this
    }
}

internal data class RoutineActivitySnapshot(
    val runs24h: Map<String, List<PastRun>> = emptyMap(),
    val counts24h: RoutineCounts = RoutineCounts(),
    val counts7d: RoutineCounts = RoutineCounts(),
)
