package dev.mandel.layer.helm

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class ClockReading(val now: Long, val zone: ZoneId, val elapsed: Long, val boot: Int) {
    fun date(at: Long): LocalDate = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
}

internal fun localTime(at: Long): String = DateTimeFormatter.ofPattern("EEE, MMM d · h:mm:ss a z", Locale.getDefault())
    .format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()))

private fun JSONObject.number(key: String, min: Long, max: Long): Long {
    val n = get(key) as? Number ?: error("$key must be a number")
    return n.toLong().also { require(it in min..max && it.toDouble() == n.toDouble()) { "Invalid $key" } }
}

private val days = DayOfWeek.entries.associateBy { it.name.take(2) }

internal sealed interface Schedule {
    val label: String
    fun next(clock: ClockReading, consumed: Long = Long.MIN_VALUE): Long

    data class Once(val at: Long, val delay: Long = 0) : Schedule {
        override val label get() = if (delay == 0L) "Once" else "Once · after ${delay / 1000} s"
        override fun next(clock: ClockReading, consumed: Long) = if (delay > 0) clock.now + delay else at
    }

    data class Interval(val period: Long) : Schedule {
        override val label get() = if (period % 60_000 == 0L) "About every ${period / 60_000} min" else "About every ${period / 1000} s"
        override fun next(clock: ClockReading, consumed: Long) = clock.now + period
    }

    data class Wall(val time: LocalTime, val on: Set<DayOfWeek>, override val label: String) : Schedule {
        // ofLocal would move a missing time into the next hour. Skip the date instead.
        fun instant(date: LocalDate, zone: ZoneId): Long? {
            if (date.dayOfWeek !in on) return null
            val local = date.atTime(time)
            val offset = zone.rules.getValidOffsets(local).firstOrNull() ?: return null
            return local.toInstant(offset).toEpochMilli()
        }

        override fun next(clock: ClockReading, consumed: Long): Long {
            var date = clock.date(clock.now)
            if (date.toEpochDay() <= consumed) date = LocalDate.ofEpochDay(consumed + 1)
            while (true) {
                instant(date, clock.zone)?.let { if (it > clock.now) return it }
                date = date.plusDays(1)
            }
        }

        fun latest(clock: ClockReading): Long? = (0L..7L).firstNotNullOfOrNull { back ->
            instant(clock.date(clock.now).minusDays(back), clock.zone)?.takeIf { it <= clock.now }
        }
    }

    companion object {
        fun parse(o: JSONObject): Schedule {
            require(o.length() == 1) { "Choose one schedule" }
            val key = o.keys().next()
            return when (key) {
                "at" -> Once(if (o.get(key) is String) Instant.parse(o.getString(key)).toEpochMilli() else o.number(key, 1, 253402300799999L))
                "inSeconds" -> Once(0, o.number(key, 1, Int.MAX_VALUE.toLong()) * 1000)
                "everySeconds" -> Interval(o.number(key, 900, Int.MAX_VALUE.toLong()) * 1000)
                "daily", "weekdays", "weekly" -> {
                    val weekly = if (key == "weekly") o.getJSONObject(key) else null
                    val on = when (key) {
                        "daily" -> days.values.toSet()
                        "weekdays" -> days.values.take(5).toSet()
                        else -> weekly!!.getJSONArray("days").let { a ->
                            List(a.length()) { days[a.getString(it).uppercase()] ?: error("Expected MO, TU, WE, TH, FR, SA or SU") }.toSet()
                        }
                    }
                    require(on.isNotEmpty()) { "Choose a weekday" }
                    val time = LocalTime.parse(weekly?.getString("time") ?: o.getString(key))
                    val name = if (weekly == null) key.replaceFirstChar { it.uppercase() } else on.joinToString(", ") { it.name.take(2) }
                    Wall(time, on, "$name · $time")
                }
                else -> error("Unknown schedule $key")
            }
        }
    }
}

internal data class JobSpec(
    val name: String, val schedule: Schedule, val lateMs: Long, val code: String?, val prompt: String?,
    val model: ModelChoice, val off: Set<Tools.Group>, val chatId: String?, val maxSteps: Int?, val json: String,
) {
    companion object {
        fun parse(raw: JSONObject, inherited: Set<Tools.Group> = emptySet(), default: ModelChoice = ModelChoice()): JobSpec {
            val spec = JSONObject(raw.toString())
            val name = spec.getString("name").trim()
            require(name.isNotEmpty() && name.length <= 160) { "Give the job a short name" }
            val schedule = Schedule.parse(spec.getJSONObject("when"))
            val late = if (spec.has("lateSeconds")) spec.number("lateSeconds", 1, Int.MAX_VALUE.toLong()) else 60L
            require(spec.has("js") != spec.has("ask")) { "Supply either js or ask" }
            val js = spec.has("js")
            val body = spec.getJSONObject(if (js) "js" else "ask")
            val text = body.get(if (js) "code" else "prompt") as? String ?: error("Expected text")
            require(text.isNotBlank() && spec.toString().length <= 200_000) { "Empty or oversized job" }
            val m = body.optJSONObject("model")
            val model = if (m == null) default else ModelChoice(m.optString("label").ifBlank { m.optString("modelId", "Auto") },
                m.optString("accountId").ifBlank { null }, m.optString("modelId").ifBlank { null })
            require(!model.onPhone || model.modelId != null) { "Choose an on-phone model" }
            body.put("model", JSONObject().put("label", model.label).put("accountId", model.accountId).put("modelId", model.modelId))
            val off = inherited.toMutableSet()
            for (o in listOf(spec, body)) if (o.has("off")) {
                val a = o.getJSONArray("off")
                repeat(a.length()) { off += Tools.Group.valueOf(a.getString(it)) }
            }
            if (!body.optBoolean("memory", spec.optBoolean("memory", false))) off += Tools.Group.MEMORY
            body.put("off", JSONArray(off.map { it.name }))
            val max = if (body.has("maxSteps")) body.number("maxSteps", 1, Int.MAX_VALUE.toLong()).toInt() else null
            return JobSpec(name, schedule, late * 1000, text.takeIf { js }, text.takeUnless { js }, model, off,
                body.optString("chatId").ifBlank { null }, max, spec.toString())
        }
    }
}
