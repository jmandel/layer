package dev.mandel.layer.helm

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal data class ClockReading(val now: Long, val zone: ZoneId, val elapsed: Long, val boot: Int) {
    fun date(at: Long): LocalDate = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
}

internal fun localTime(at: Long): String =
    DateTimeFormatter.ofPattern("EEE, MMM d · h:mm:ss a z", Locale.getDefault())
        .format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()))

internal fun JSONObject.number(key: String, min: Long, max: Long): Long {
    val n = get(key) as? Number ?: error("$key must be a number")
    return n.toLong().also { require(it in min..max && it.toDouble() == n.toDouble()) { "Invalid $key" } }
}

private val days = DayOfWeek.entries.associateBy { it.name.take(2) }

internal sealed interface Schedule {
    val label: String
    val recurring: Boolean

    fun next(clock: ClockReading, consumed: Long = Long.MIN_VALUE): Long

    data class Once(val at: Long, val delay: Long = 0) : Schedule {
        override val label
            get() = if (delay == 0L) "Once" else "Once · after ${delay / 1000} s"
        override val recurring get() = false

        override fun next(clock: ClockReading, consumed: Long) = if (delay > 0) clock.now + delay else at
    }

    data class Interval(val period: Long) : Schedule {
        override val label
            get() = when {
                period == 3_600_000L -> "Every hour"
                period % 3_600_000L == 0L -> "Every ${period / 3_600_000} hr"
                period % 60_000L == 0L -> "Every ${period / 60_000} min"
                else -> "Every ${period / 1000} s"
            }
        override val recurring get() = true

        override fun next(clock: ClockReading, consumed: Long) = clock.now + period
    }

    data class Wall(val time: LocalTime, val on: Set<DayOfWeek>, override val label: String) : Schedule {
        override val recurring get() = true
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

        fun latest(clock: ClockReading): Long? =
            (0L..7L).firstNotNullOfOrNull { back -> instant(clock.date(clock.now).minusDays(back), clock.zone)?.takeIf { it <= clock.now } }
    }

    companion object {
        fun parse(o: JSONObject): Schedule {
            require(o.length() == 1) { "Choose one schedule" }
            val key = o.keys().next()
            return when (key) {
                "at" ->
                    Once(if (o.get(key) is String) Instant.parse(o.getString(key)).toEpochMilli() else o.number(key, 1, 253402300799999L))
                "inSeconds" -> Once(0, o.number(key, 1, Int.MAX_VALUE.toLong()) * 1000)
                "everySeconds" -> Interval(o.number(key, 900, Int.MAX_VALUE.toLong()) * 1000)
                "daily",
                "weekdays",
                "weekly" -> {
                    val weekly = if (key == "weekly") o.getJSONObject(key) else null
                    weekly?.only("days", "time")
                    val on =
                        when (key) {
                            "daily" -> days.values.toSet()
                            "weekdays" -> days.values.take(5).toSet()
                            else ->
                                weekly!!.getJSONArray("days").let { a ->
                                    List(a.length()) { days[a.getString(it).uppercase()] ?: error("Expected MO, TU, WE, TH, FR, SA or SU") }
                                        .toSet()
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


internal fun JSONObject.only(vararg fields: String) {
    keys().forEach { require(it in fields) { "Unknown field $it" } }
}

internal fun JSONObject.text(key: String) = (get(key) as? String)?.takeIf { it.isNotBlank() } ?: error("Expected nonempty $key")

internal enum class ConversationMode {
    THIS_CHAT,
    NEW_CHAT
}

internal sealed interface Trigger {
    data class Time(val schedule: Schedule) : Trigger

    data class Notification(val filter: NotificationFilter) : Trigger
}

internal data class NotificationFilter(
    val packageName: String,
    val channelId: String?,
    val category: String?,
    val titleContains: String?,
    val textContains: String?,
    val exclude: List<String>,
    val ignoreOngoing: Boolean,
    val ignoreGroupSummary: Boolean,
) {
    fun json() =
        JSONObject()
            .put("packageName", packageName)
            .put("channelId", channelId)
            .put("category", category)
            .put("titleContains", titleContains)
            .put("textContains", textContains)
            .put("exclude", JSONArray(exclude))
            .put("ignoreOngoing", ignoreOngoing)
            .put("ignoreGroupSummary", ignoreGroupSummary)

    companion object {
        fun parse(o: JSONObject, resolve: ((String) -> String)? = null): NotificationFilter {
            val match =
                if (resolve == null) {
                    o.only(
                        "packageName",
                        "channelId",
                        "category",
                        "titleContains",
                        "textContains",
                        "exclude",
                        "ignoreOngoing",
                        "ignoreGroupSummary")
                    o
                } else {
                    o.only("app", "channel", "category", "match", "ignoreOngoing", "ignoreGroupSummary")
                    if (o.has("match")) o.getJSONObject("match").apply { only("titleContains", "textContains", "exclude") }
                    else JSONObject()
                }
            val pkg = resolve?.invoke(o.text("app")) ?: o.text("packageName")
            require(pkg.matches(Regex("""[a-zA-Z]\w*(\.[a-zA-Z]\w*)+""")))
            fun JSONObject.term(k: String) = if (has(k)) text(k).also { require(it.length <= 128) } else null
            fun flag(k: String) = if (o.has(k)) o.get(k) as Boolean else true
            val exclude = if (match.has("exclude")) match.getJSONArray("exclude") else JSONArray()
            require(exclude.length() <= 8)
            return NotificationFilter(
                pkg,
                o.term(if (resolve == null) "channelId" else "channel"),
                o.term("category"),
                match.term("titleContains"),
                match.term("textContains"),
                List(exclude.length()) { (exclude.get(it) as String).also { s -> require(s.isNotBlank() && s.length <= 128) } },
                flag("ignoreOngoing"),
                flag("ignoreGroupSummary"))
        }
    }
}

internal data class Binding(
    val type: String,
    val id: String,
    val name: String,
    val revision: String?,
    val sha256: String,
    val mime: String,
    val size: Long
) {
    fun json() =
        JSONObject()
            .put("type", type)
            .put("id", id)
            .put("name", name)
            .put("revision", revision)
            .put("sha256", sha256)
            .put("mime", mime)
            .put("size", size)

    companion object {
        fun parse(o: JSONObject): Binding {
            o.only("type", "id", "name", "revision", "sha256", "mime", "size")
            return Binding(
                    o.text("type"),
                    o.text("id"),
                    o.text("name"),
                    o.opt("revision") as? String,
                    o.text("sha256"),
                    o.text("mime"),
                    o.number("size", 0, 16L shl 20))
                .also { require(it.type in setOf("file", "skill") && it.sha256.matches(Regex("[a-f0-9]{64}"))) }
        }
    }
}

private fun ModelChoice.json() = JSONObject().put("label", label).put("accountId", accountId).put("modelId", modelId)

private fun JSONObject.choice(default: ModelChoice): ModelChoice {
    if (!has("model")) return default
    val m = getJSONObject("model")
    for (key in listOf("label", "accountId", "modelId")) if (m.has(key)) require(m.get(key) is String)
    m.only("label", "accountId", "modelId")
    return ModelChoice(
            m.optString("label").ifBlank { m.optString("modelId", "Auto") },
            m.optString("accountId").ifBlank { null },
            m.optString("modelId").ifBlank { null })
        .also { require(!it.onPhone || it.modelId != null) }
}

private fun JSONObject.disabled() =
    if (!has("off")) emptySet()
    else getJSONArray("off").let { a -> List(a.length()) { Tools.Group.fromName(a.getString(it)) ?: error("Unknown tool group") }.toSet() }

internal data class PhaseSpec(val notification: NotificationFilter? = null, val afterSeconds: Long? = null) {
    val requiresExactAlarm get() = afterSeconds != null
    fun json() = JSONObject().put("notification", notification?.json()).put("afterSeconds", afterSeconds)

    companion object {
        fun parse(o: JSONObject, resolve: ((String) -> String)? = null): PhaseSpec {
            o.only("notification", "afterSeconds")
            require(o.length() > 0) { "A phase needs a notification or afterSeconds" }
            return PhaseSpec(
                if (o.has("notification")) NotificationFilter.parse(o.getJSONObject("notification"), resolve) else null,
                if (o.has("afterSeconds")) o.number("afterSeconds", 30, 2592000) else null)
        }
    }
}

internal data class JobSpec(
    val name: String,
    val trigger: Trigger?,
    val lateMs: Long,
    val code: String?,
    val prompt: String?,
    val model: ModelChoice,
    val off: Set<Tools.Group>,
    val chatId: String?,
    val maxSteps: Int?,
    val json: String,
    val threadMode: ConversationMode? = null,
    val bindings: List<Binding> = emptyList(),
    val triage: Boolean = false,
    val phases: Map<String, PhaseSpec> = emptyMap(),
    val initialPhase: String? = null,
) {
    val phased get() = phases.isNotEmpty()
    val notificationPackages get() = phases.values.mapNotNull { it.notification?.packageName }.toSet()
    fun phase(name: String) = requireNotNull(phases[name]) { "Unknown phase: $name" }

    val time
        get() = (trigger as? Trigger.Time)?.schedule

    val schedule
        get() = requireNotNull(time)

    fun resetScratch(next: JobSpec) = prompt != next.prompt || code != next.code || bindings != next.bindings || off != next.off

    val label
        get() = if (phased) "${phases.size} phases" else time?.label ?: (trigger as? Trigger.Notification)?.filter?.packageName ?: error("Missing routine trigger")

    val recurring: Boolean
        get() = (phased || time?.recurring == true || trigger is Trigger.Notification)

    val cadenceTag: String
        get() = when {
            phased -> "Multi-phase"
            trigger is Trigger.Notification -> "Recurring · on notification"
            time?.recurring == true -> "Recurring"
            else -> "One-time"
        }

    val cadenceSummary: String
        get() = when {
            phased -> "Multi-phase · $label"
            trigger is Trigger.Notification -> "Recurring · on $label notification"
            time is Schedule.Once -> "One-time"
            time != null -> "Recurring · ${time!!.label}"
            else -> label
        }

    val requiresExactAlarm
        get() = phases.values.any { it.requiresExactAlarm } || time is Schedule.Once || time is Schedule.Wall

    init {
        require(notificationPackages.size <= 8)
        if (phased) require(initialPhase in phases && trigger == null)
        require(json.length <= 200_000) { "Oversized job" }
    }

    companion object {
        fun parse(
            raw: JSONObject,
            inherited: Set<Tools.Group> = emptySet(),
            default: ModelChoice = ModelChoice(),
            source: String? = null,
            legacyId: String? = null,
        ): JobSpec {
            val o = JSONObject(raw.toString())
            require(o.toString().length <= 200000)
            if (o.has("v")) o.number("v", 1, 1)
            require(o.has("initialPhase") == o.has("phases"))
            o.only(
                "name",
                "v",
                "kind",
                "when",
                "trigger",
                "initialPhase", "phases", "threadMode",
                "bindings",
                "lateSeconds",
                "ask",
                "js",
                "agent",
                "triage",
                "model",
                "off",
                "memory")
            require(o.optString("kind", "ROUTINE") == "ROUTINE")
            val name = o.text("name").trim().also { require(it.length <= 160) }
            require(listOf("when", "trigger", "phases").count(o::has) == 1 && o.has("js") != o.has("ask"))
            val phases = sortedMapOf<String, PhaseSpec>()
            val initial = if (o.has("phases")) {
                val definitions = o.getJSONObject("phases")
                require(definitions.length() in 1..16)
                for (key in definitions.keys()) {
                    require(key.matches(Regex("[A-Za-z][A-Za-z0-9_-]{0,39}")) && key !in setOf("constructor", "prototype"))
                    phases[key] = PhaseSpec.parse(definitions.getJSONObject(key))
                }
                o.text("initialPhase").also { require(it in phases) }
            } else null
            val t = when {
                initial != null -> null
                o.has("when") -> JSONObject().put("time", o.get("when"))
                else -> o.getJSONObject("trigger").also { require(it.length() == 1) }
            }
            val trigger = when {
                t == null -> null
                t.has("time") -> Trigger.Time(Schedule.parse(t.getJSONObject("time")))
                else -> Trigger.Notification(NotificationFilter.parse(t.getJSONObject("notification")))
            }
            val exact = phases.values.any { it.requiresExactAlarm } || trigger is Trigger.Time && trigger.schedule !is Schedule.Interval
            require(exact || !o.has("lateSeconds") || legacyId != null) {
                "lateSeconds only applies to exact schedules (at, inSeconds, daily, weekdays, weekly), not everySeconds or notifications"
            }
            val late = if (exact && o.has("lateSeconds")) o.number("lateSeconds", 1, Int.MAX_VALUE.toLong()) else 60L
            val js = o.has("js")
            val agent = if (o.has("agent")) o.getJSONObject("agent") else null
            require(js || agent == null && !o.has("triage"))
            val triage = agent != null || o.optBoolean("triage")
            if (agent != null) o.getJSONObject("js").only("code")
            val key = if (agent != null) "agent" else if (js) "js" else "ask"
            val body = o.getJSONObject(key)
            val field = if (js && agent == null) "code" else "prompt"
            body.only(field, "model", "off", "memory", "maxSteps", "chatId")
            require(!body.has("chatId") || legacyId != null)
            body.remove("chatId")
            val text = body.text(field)
            val model = body.choice(o.choice(default))
            val off = (inherited + o.disabled() + body.disabled()).toMutableSet()
            val memory = body.opt("memory") ?: o.opt("memory") ?: false
            if (!(memory as Boolean)) off += Tools.Group.MEMORY
            body.put("model", model.json()).put("off", JSONArray(off.map { it.name })).put("memory", Tools.Group.MEMORY !in off)
            val max = if (body.has("maxSteps")) body.number("maxSteps", 1, Int.MAX_VALUE.toLong()).toInt() else null
            val prompt = text.takeIf { field == "prompt" }
            val requested = if (o.has("threadMode")) {
                ConversationMode.entries.firstOrNull { it.name == o.getString("threadMode") }
                    ?: error("threadMode must be THIS_CHAT or NEW_CHAT")
            } else null
            val mode = if (prompt == null) null else requested ?: ConversationMode.THIS_CHAT
            val chatId =
                if (mode == ConversationMode.THIS_CHAT) {
                    requireNotNull(source?.takeIf { it.isNotBlank() }) { "THIS_CHAT requires the originating conversation" }
                } else null
            val pins = if (o.has("bindings")) o.getJSONArray("bindings") else JSONArray()
            require(pins.length() <= 8)
            val bindings = List(pins.length()) { Binding.parse(pins.getJSONObject(it)) }
            require(bindings.sumOf { it.size } <= 16L shl 20)
            if (trigger is Trigger.Notification) t!!.put("notification", trigger.filter.json())
            val json =
                JSONObject()
                    .put("v", 1)
                    .put("kind", "ROUTINE")
                    .put("name", name)
                    .put("trigger", t)
                    .put("initialPhase", initial)
                    .put("phases", initial?.let { JSONObject().apply { phases.forEach { (k, v) -> put(k, v.json()) } } })
                    .put("threadMode", mode?.name)
                    .put("bindings", pins)
                    .put("lateSeconds", late.takeIf { exact })
                    .put(key, body)
            if (agent != null) json.put("js", o.getJSONObject("js"))
            if (triage) json.put("triage", true)
            return JobSpec(
                name,
                trigger,
                late * 1000,
                if (js) o.getJSONObject("js").text("code") else null,
                prompt,
                model,
                off,
                chatId,
                max,
                json.toString(),
                threadMode = mode,
                bindings = bindings,
                triage = triage, phases = phases, initialPhase = initial)
        }
    }
}
