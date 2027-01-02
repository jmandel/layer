package dev.mandel.layer.helm

import androidx.annotation.DrawableRes
import java.net.URI
import java.net.URLDecoder

/**
 * Pure, side-effect-free log-line presentation for Helm tool calls.
 *
 * Maps a [ToolRun] (args, output, state, pictures) to a semantic [ToolIcon] and a calm,
 * de-duplicated 1-line subtitle (`note`) so the user understands what Helm actually did
 * and what came back before tapping to expand.
 */
internal enum class ToolIcon(@get:DrawableRes val res: Int) {
    CALL(R.drawable.ic_helm_call),
    MAP(R.drawable.ic_helm_map),
    WATCH(R.drawable.ic_helm_watch),
    SCHEDULE(R.drawable.ic_helm_schedule),
    AGENTS(R.drawable.ic_helm_agents),
    NOTIFY(R.drawable.ic_helm_notify),
    SEARCH(R.drawable.ic_helm_search),
    WEB(R.drawable.ic_helm_web),
    LOOK(R.drawable.ic_helm_image),
    APP(R.drawable.ic_helm_app),
    LINUX(R.drawable.ic_helm_linux),
    DATA(R.drawable.ic_helm_database),
    GUIDE(R.drawable.ic_helm_guide),
    FILE(R.drawable.ic_helm_file),
    PLAN(R.drawable.ic_helm_checklist),
    SHELL(R.drawable.ic_helm_shell),
    ;

    /** Priority when choosing a single headline step for a collapsed multi-step [WorkRun]. */
    val headlineRank: Int get() = when (this) {
        CALL -> 0
        MAP -> 1
        SCHEDULE -> 2
        WATCH -> 3
        AGENTS -> 4
        NOTIFY -> 5
        APP -> 6
        SEARCH -> 7
        WEB -> 8
        LINUX -> 9
        DATA -> 10
        LOOK -> 11
        FILE -> 12
        GUIDE -> 13
        PLAN -> 14
        SHELL -> 15
    }
}

internal data class ToolLine(
    val icon: ToolIcon,
    val title: String,
    val note: String?,
)

internal object ToolLogPresentation {

    private val BARE_FAILURE = Regex("""(?:Error:\s*)?(Linux command failed \(exit -?\d+\))""")
    private val JS_FRAME = Regex("""at (?:.*<(?:input|eval|anonymous)>.*|\S+ \((?:native|\S+:\d+)\))""")
    private val WS = Regex("""\s+""")
    private val URL_RE = Regex("""https?://[^\s'"`<>)\]\\]+""")
    private val JSON_URL_RE = Regex(""""url"\s*:\s*"(https?://[^"\\]+)"""")
    private val RESULTS_ARRAY_RE = Regex(""""results"\s*:\s*\[""")
    private val MULTI_PART_TLDS = setOf("co.uk", "org.uk", "ac.uk", "com.au", "net.au", "org.au", "co.jp", "co.nz", "com.br")
    private val SECRET_KEY_RE = Regex(
        """password|passcode|passphrase|secret|api[_-]?key|access[_-]?token|refresh[_-]?token|cvv|cvc|\b(?:pin|otp|ssn)\b|bearer\s+\S+|sk-[a-z0-9_-]{8,}""",
        RegexOption.IGNORE_CASE,
    )
    private val EMAIL_RE = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val CARD_RE = Regex("""\b(?:\d[ -]?){13,19}\b""")
    private val PHONE_RE = Regex("""(?<!\d)(?:\+?1[-.\s]?)?\(?\d{3}\)?[-.\s]\d{3}[-.\s]\d{4}(?!\d)""")
    private val COORDS_RE = Regex("""-?\d{1,2}\.\d{3,}\s*,\s*-?\d{1,3}\.\d{3,}""")
    private val STREET_ZIP_RE = Regex("""\b\d{1,5}\s+[A-Za-z0-9.\s]{2,32}\b(?:St|Ave|Rd|Dr|Blvd|Ln|Ct|Way|Ter|Terrace|Pl|Pkwy)\b.*?\b\d{5}\b""", RegexOption.IGNORE_CASE)
    private val BASE64_BLOB_RE = Regex("""[A-Za-z0-9+/=_-]{40,}""")

    private val KNOWN_PACKAGES = mapOf(
        "com.instacart.client" to "Instacart",
        "com.ubercab" to "Uber",
        "me.lyft.android" to "Lyft",
        "com.spotify.music" to "Spotify",
        "com.google.android.apps.maps" to "Maps",
        "com.google.android.apps.messaging" to "Messages",
        "com.google.android.apps.dynamite" to "Google Chat",
        "org.thoughtcrime.securesms" to "Signal",
        "com.whatsapp" to "WhatsApp",
        "com.facebook.orca" to "Messenger",
        "com.amazon.mshop.android.shopping" to "Amazon",
        "com.google.android.calendar" to "Calendar",
        "com.google.android.gm" to "Gmail",
        "com.chrome.canary" to "Chrome Canary",
        "dev.mandel.layer.pods" to "Pods",
        "dev.mandel.layer.leaf" to "Leaf",
        "dev.mandel.layer.helm" to "Helm",
    )

    private val STOP_WORDS = setOf(
        "the", "a", "an", "to", "for", "of", "in", "on", "at", "and", "or", "with", "from", "into",
        "open", "opening", "read", "reading", "check", "checking", "view", "viewing", "query",
        "search", "searching", "fetch", "fetching", "tap", "tapping", "type", "typing", "typed",
        "call", "calling", "inspect", "inspecting", "verify", "verifying", "confirm", "confirming",
        "current", "latest", "recent", "using", "via", "result", "results", "schedule",
    )

    private val GENERIC_ACTIONS = setOf(
        "Call status", "Active watches", "Routines", "Recent alerts", "Inspect screenshot",
    )

    private val SIGNIFICANT_SHORT_WORDS = setOf("no", "0")

    private val BOILERPLATE_TAPS = setOf(
        "back", "close", "cancel", "dismiss", "ok", "done", "just once", "always", "navigate up",
        "close search", "clear", "clear search query",
    )

    private val BOILERPLATE_SCALARS = setOf(
        "ok", "done", "true", "false", "yes", "no", "saved", "sent", "null", "undefined",
    )

    private val KEEP_USER_VERBS = setOf("search", "send", "ask", "open", "find", "add", "put", "type")

    fun present(t: ToolRun): ToolLine {
        val body = Tools.body(t)
        val title = Tools.title(t)
        val icon = classify(body, t.output, t.pictures.size)
        val note = when (t.state) {
            ToolRun.State.FAILED -> failureNote(t.output)
            ToolRun.State.STOPPED -> cutShort(t.output)
            ToolRun.State.FORMING -> null
            ToolRun.State.RUNNING -> runningNote(body, title)
            ToolRun.State.DONE -> doneNote(body, t.output, title, t.pictures.size)
        }
        return ToolLine(icon, title, note)
    }

    /** Semantic icon classification ordered by owner-visible significance, ignoring bookkeeping. */
    fun classify(body: String, output: String = "", pictures: Int = 0): ToolIcon = when {
        hasCall(body, "call.") -> ToolIcon.CALL
        hasMapSignal(body) -> ToolIcon.MAP
        hasWatch(body) -> ToolIcon.WATCH
        hasCall(body, "schedule.") -> ToolIcon.SCHEDULE
        hasAgents(body) -> ToolIcon.AGENTS
        hasNotify(body) -> ToolIcon.NOTIFY
        hasCall(body, "web.search(") -> ToolIcon.SEARCH
        hasWeb(body) -> ToolIcon.WEB
        hasLook(body) || (pictures > 0 && !hasUiMutation(body) && !hasLinux(body)) -> ToolIcon.LOOK
        hasUi(body) -> ToolIcon.APP
        hasLinux(body) -> ToolIcon.LINUX
        hasData(body) -> ToolIcon.DATA
        hasGuide(body) -> ToolIcon.GUIDE
        hasFiles(body) -> ToolIcon.FILE
        hasStandalonePlan(body) -> ToolIcon.PLAN
        // Saved keep.<fn>() helpers with no direct primitive in this snippet: infer from output.
        "keep." in body && looksLikeScreenOutput(output) -> ToolIcon.APP
        "keep." in body && URL_RE.containsMatchIn(output) -> ToolIcon.WEB
        pictures > 0 -> ToolIcon.LOOK
        else -> ToolIcon.SHELL
    }

    private fun hasCall(body: String, token: String): Boolean {
        var i = body.indexOf(token)
        while (i >= 0) {
            if (i == 0 || !body[i - 1].isLetterOrDigit() && body[i - 1] != '_' && body[i - 1] != '.') return true
            i = body.indexOf(token, i + 1)
        }
        return false
    }

    private fun hasMapSignal(b: String) =
        "google.navigation:" in b || "geo:" in b || "dumpsys location" in b

    private fun hasWatch(b: String) =
        hasCall(b, "watch(") || hasCall(b, "watch.list(") || hasCall(b, "watch.stop(")

    private fun hasAgents(b: String) =
        hasCall(b, "agents.") || hasCall(b, "swarm.") || hasCall(b, "board.")

    private fun hasNotify(b: String) =
        hasCall(b, "notifications.") || hasCall(b, "notify(")

    private fun hasWeb(b: String) =
        hasCall(b, "web.") || hasCall(b, "http(")

    private fun hasLook(b: String) =
        hasCall(b, "ui.look(") || hasCall(b, "ui.ocr(") || hasCall(b, "ui.capture(") ||
            hasCall(b, "web.look(") || hasCall(b, "look(")

    private fun hasUiMutation(b: String) =
        hasCall(b, "ui.open(") || hasCall(b, "ui.tap(") || hasCall(b, "ui.type(") ||
            hasCall(b, "ui.setText(") || hasCall(b, "ui.keys(") || hasCall(b, "ui.scroll(") ||
            hasCall(b, "ui.drag(") || hasCall(b, "ui.set(")

    private fun hasUi(b: String) = hasCall(b, "ui.")

    private fun hasLinux(b: String) = hasCall(b, "linux(") || hasCall(b, "linux.")

    private fun hasData(b: String) =
        hasCall(b, "db(") || hasCall(b, "content.") || "content query" in b

    private fun hasGuide(b: String) =
        hasCall(b, "guide(") || hasCall(b, "guideInfo(") || hasCall(b, "learn(") || hasCall(b, "note(")

    private fun hasFiles(b: String) =
        hasCall(b, "read(") || hasCall(b, "write(") || hasCall(b, "copy(") || hasCall(b, "show(")

    private fun hasStandalonePlan(b: String) =
        Regex("""\bscratch\.put\s*\(\s*['"]plan['"]""").containsMatchIn(b)

    private fun looksLikeScreenOutput(out: String) =
        "Your screen now:" in out || "Your screen reads the same" in out ||
            Regex("""\[\d+\]\s+(?:button|field|list|on|off)\b""").containsMatchIn(out)

    // ---- Note rendering ----

    private fun runningNote(code: String, title: String): String? {
        val action = extractAction(code) ?: return null
        if (isRedundant(title, action)) return null
        return sanitize(action, maxChars = 76)
    }

    private fun doneNote(code: String, output: String, title: String, pictures: Int): String? {
        val action = extractAction(code)
        val outcome = extractOutcome(code, output, pictures)
        val parts = ArrayList<String>(2)
        val dropActionForOutcome = action != null && outcome != null && (
            action in GENERIC_ACTIONS || isRedundant(outcome, action)
        )
        if (action != null && !dropActionForOutcome && !isRedundant(title, action)) parts += action
        val filteredOutcome = outcome?.let { filterRedundantOutcomeParts(title, parts.firstOrNull(), it) }
        if (filteredOutcome != null && !isRedundant(title, filteredOutcome) &&
            (parts.isEmpty() || !isRedundant(parts[0], filteredOutcome))
        ) {
            parts += filteredOutcome
        }
        if (parts.isEmpty()) return null
        return sanitize(parts.joinToString(" · "), maxChars = 84)
    }

    internal fun failureNote(output: String): String {
        var cleaned = output.trim()
        while (true) {
            val next = cleaned.removePrefix("error:").trimStart().removePrefix("Error:").trimStart()
            if (next == cleaned) break
            cleaned = next
        }
        val lines = cleaned.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != PRINTED_NOTHING }
            .toList()
        val first = lines.firstOrNull() ?: return "Didn't finish"
        val bare = BARE_FAILURE.matchEntire(first)?.groupValues?.get(1)
        val raw = if (bare == null) first else {
            lines.drop(1).takeWhile { !JS_FRAME.matches(it) }.firstOrNull()
                ?: bare.replace("Linux command failed", "Command failed")
        }
        val friendly = when {
            raw.startsWith("Cannot read properties of null") || raw.startsWith("Cannot read property") -> "Script error"
            raw.startsWith("TypeError: not a function") -> "Script error (not a function)"
            else -> raw
        }
        return sanitize(friendly, maxChars = 120) ?: "Didn't finish"
    }

    // ---- Action extraction (code -> concise concrete target) ----

    internal fun extractAction(code: String): String? {
        // 1. Calls
        if (hasCall(code, "call.dial(")) {
            val label = propString(code, "displayLabel")
            if (label != null) return "Call ${clip(label, 34)}"
            return "Place call"
        }
        if (hasCall(code, "call.attach(")) return "Attach to active call"
        if (hasCall(code, "call.detach(")) return "Detach from call"
        if (hasCall(code, "call.hangup(")) return "Hang up call"
        if (hasCall(code, "call.transcript(")) return "Call transcript"
        if (hasCall(code, "call.status(")) return "Call status"
        if (hasCall(code, "call.note(")) return "Note to voice agent"

        // 2. Maps & Navigation
        if ("google.navigation:" in code) {
            val dest = varString(code, "dest") ?: uriQueryParam(code, "google.navigation:q=")
            return if (dest != null) "Navigate: ${clip(dest, 38)}" else "Start navigation"
        }
        if ("geo:" in code) {
            val q = encodedArg(code) ?: uriQueryParam(code, "q=")
            return if (q != null) "Maps: ${clip(q, 38)}" else "Open Maps"
        }
        if ("dumpsys location" in code) return "Cached phone location"

        // 3. Watches & Schedules
        if (hasCall(code, "watch(")) {
            if ("notification" in code) {
                val app = propString(code, "app")
                return if (app != null) "${shortApp(app)} alerts" else "Notifications"
            }
            if (Regex("""\bscreen\s*:""").containsMatchIn(code)) return "Screen changes"
            if (Regex("""\bcdp\s*:""").containsMatchIn(code)) return "Browser events"
            if (Regex("""\b(?:at|afterSeconds|everySeconds)\s*:""").containsMatchIn(code)) return "Timer"
            return "Arm watch"
        }
        if (hasCall(code, "watch.stop(")) {
            val n = Regex("""\bwatch\.stop\s*\(""").findAll(code).count()
            return if (n > 1) "Stop $n watches" else "Stop watch"
        }
        if (hasCall(code, "watch.list(")) return "Active watches"

        if (hasCall(code, "schedule.add(")) {
            val name = propString(code, "name")
            return if (name != null) "Schedule: ${clip(name, 38)}" else "Add routine"
        }
        if (hasCall(code, "schedule.pause(")) return "Pause routine"
        if (hasCall(code, "schedule.resume(")) return "Resume routine"
        if (hasCall(code, "schedule.remove(")) return "Remove routine"
        if (hasCall(code, "schedule.list(") || hasCall(code, "schedule.get(")) return "Routines"

        // 3b. Subagents & Swarm
        if (hasCall(code, "agents.spawn(") || hasCall(code, "swarm.add(")) {
            val name = propString(code, "name") ?: firstStringArg(code, "agents.spawn")
            return if (name != null) "Spawn ${clip(name, 28)}" else "Spawn helper agent"
        }
        if (hasCall(code, "agents.send(") || hasCall(code, "agents.ask(")) {
            val target = firstStringArg(code, "agents.send") ?: firstStringArg(code, "agents.ask")
            return if (target != null) "Message ${clip(target, 28)}" else "Message helper agent"
        }
        if (hasCall(code, "agents.wait(")) return "Wait for helper agent"

        // 4. Notifications
        if (hasCall(code, "notifications.reply(")) {
            val text = secondStringArg(code, "notifications.reply")
            return if (text != null && !isSensitive(text)) "Reply \"${clip(text, 34)}\"" else "Reply to notification"
        }
        if (hasCall(code, "notifications.recent(")) {
            val app = firstStringArg(code, "notifications.recent")
            return if (app != null) "${shortApp(app)} alerts" else "Recent alerts"
        }

        // 5. Web search (single or array-looped)
        if (hasCall(code, "web.search(")) {
            val direct = allFirstStringArgs(code, "web.search")
            val queries = direct.ifEmpty { loopedArrayStrings(code) }
            if (queries.isNotEmpty()) {
                val extra = if (queries.size > 1) " (+${queries.size - 1})" else ""
                return "Search \"${clip(queries.first(), 38)}\"$extra"
            }
            return "Web search"
        }

        // 6. Browser & HTTP
        if (hasCall(code, "web.open(") || hasCall(code, "web.goto(")) {
            val urls = URL_RE.findAll(code).mapNotNull { shortUrl(it.value) }.distinct().toList()
            if (urls.isNotEmpty()) {
                val extra = if (urls.size > 1) " (+${urls.size - 1})" else ""
                return "Open ${urls.first()}$extra"
            }
        }
        if (hasCall(code, "web.type(")) {
            val target = secondStringArg(code, "web.type")
            val text = thirdStringArg(code, "web.type")
            if (text != null && (target == null || !SECRET_KEY_RE.containsMatchIn(target)) && !isSensitive(text)) {
                return "Type \"${clip(text, 36)}\""
            }
        }
        if (hasCall(code, "web.click(")) {
            val target = secondStringArg(code, "web.click")
            if (target != null && !target.startsWith("@")) return "Click \"${clip(target, 32)}\""
        }
        if (hasCall(code, "web.cdp(")) {
            val method = secondStringArg(code, "web.cdp")
            if (method != null) return "CDP $method"
        }
        if (hasCall(code, "http(")) {
            val urls = URL_RE.findAll(code).mapNotNull { shortUrl(it.value) }.distinct().toList()
            if (urls.isNotEmpty()) {
                val extra = if (urls.size > 1) " (+${urls.size - 1})" else ""
                return "Fetch ${urls.first()}$extra"
            }
        }

        // 7. Phone UI actions (prioritize semantic type/open over boilerplate Back/Close taps)
        val typed = extractTypedText(code)
        if (typed != null && !isSensitive(typed)) return "Type \"${clip(typed, 38)}\""

        if (hasCall(code, "ui.open(")) {
            val target = firstStringArg(code, "ui.open")
            if (target != null) {
                return when {
                    target.startsWith("http://") || target.startsWith("https://") -> shortUrl(target)?.let { "Open $it" }
                    target.startsWith("android.settings.") ->
                        "Settings: " + target.substringAfterLast('.').removeSuffix("_SETTINGS").replace('_', ' ').lowercase()
                    else -> "Open ${shortApp(target)}"
                }
            }
        }

        // Named non-boilerplate tap (never emit opaque numeric Tap [46])
        val namedTap = allFirstStringArgs(code, "ui.tap")
            .firstOrNull { it.trim().lowercase() !in BOILERPLATE_TAPS }
        if (namedTap != null && !isSensitive(namedTap)) return "Tap \"${clip(namedTap, 36)}\""

        if (hasCall(code, "ui.scroll(")) {
            val dir = firstStringArg(code, "ui.scroll") ?: "down"
            return "Scroll $dir"
        }
        if (hasCall(code, "ui.look(")) return "Inspect screenshot"
        if (hasCall(code, "ui.ocr(")) return "Read screen text"

        // 8. Linux & Android Shell & Data
        val linuxFile = Regex("""\blinux\.(read|write|edit)\s*\(\s*(['"`])(.*?)\2""").find(code)
        if (linuxFile != null) {
            val verb = linuxFile.groupValues[1].replaceFirstChar { it.uppercase() }
            val name = linuxFile.groupValues[3].substringAfterLast('/')
            return "$verb $name"
        }
        if (hasCall(code, "linux(")) {
            val script = firstStringArg(code, "linux")
            if (script != null) {
                val verbs = extractCliVerbs(script)
                if (verbs.isNotEmpty()) return "Linux: ${verbs.joinToString(" + ")}"
            }
            return "Linux command"
        }

        val contentUri = Regex("""content://([^/'"]+(?:/[^/'"]+)?)""").find(code)?.groupValues?.get(1)
        if (contentUri != null && (hasCall(code, "content.") || "content query" in code)) {
            val provider = humanContentProvider(contentUri)
            return "Query $provider"
        }

        if (hasCall(code, "db(")) {
            return when {
                "entries_fts" in code -> "Search chat history"
                "from chats" in code.lowercase() && "entries" !in code.lowercase() -> "List past chats"
                else -> "Query chat history"
            }
        }

        if (hasCall(code, "sh(") || hasCall(code, "sh.run(")) {
            val cmd = firstStringArg(code, "sh")
            if (cmd != null) {
                return when {
                    "cmd app_function" in cmd -> "Check app functions"
                    "media_session" in cmd -> "Media playback control"
                    "settings get" in cmd -> "Read Android setting"
                    "settings put" in cmd -> "Update Android setting"
                    cmd.trim() == "date" || cmd.trim().startsWith("date ") -> "Check date & time"
                    else -> null
                }
            }
        }

        // 9. Guides, Apps, Files, Saved keep.* helpers
        if (hasCall(code, "guide(")) {
            val slugs = allFirstStringArgs(code, "guide").distinct()
            if (slugs.isNotEmpty()) {
                val prefix = if (slugs.size == 1) "Guide: " else "Guides: "
                return prefix + slugs.take(3).joinToString(", ")
            }
        }
        if (hasCall(code, "apps(")) {
            val qs = allFirstStringArgs(code, "apps").distinct()
            if (qs.isNotEmpty()) {
                val extra = if (qs.size > 1) " (+${qs.size - 1})" else ""
                return "Find app \"${qs.first()}\"$extra"
            }
        }
        if (hasCall(code, "look(")) {
            val path = firstStringArg(code, "look")
            if (path != null) return "View ${path.substringAfterLast('/')}"
        }
        val fileOp = Regex("""(?<![.\w])(read|write|show|copy)\s*\(\s*(['"`])((?:\\.|(?!\2).)+?)\2""").find(code)
        if (fileOp != null) {
            val verb = fileOp.groupValues[1].replaceFirstChar { it.uppercase() }
            val path = unescape(fileOp.groupValues[3])
            if (!isSensitive(path)) return "$verb ${clip(path.substringAfterLast('/'), 36)}"
        }

        // Saved keep.<verb>("plain string") — only human verbs with plain non-regex strings.
        val keepCall = Regex("""\bkeep\.([a-zA-Z_]\w*)\s*\(\s*(['"`])((?:\\.|(?!\2).){1,45})\2""").find(code)
        if (keepCall != null) {
            val verb = keepCall.groupValues[1].lowercase()
            val arg = unescape(keepCall.groupValues[3])
            if (verb in KEEP_USER_VERBS && !looksLikeRegex(arg) && !isSensitive(arg)) {
                val label = verb.replaceFirstChar { it.uppercase() }
                return "$label \"${clip(arg, 34)}\""
            }
        }

        return null
    }

    // ---- Outcome extraction (output -> ground-truth result) ----

    internal fun extractOutcome(code: String, output: String, pictures: Int): String? {
        val out = output.trim()
        if (out.isEmpty() || out == PRINTED_NOTHING) {
            return if (pictures > 0) pluralize(pictures, "image") else null
        }

        // 1. Soft / caught errors surfaced inside a DONE run
        val caughtErr = Regex("""Error:\s*([^\n]{6,90})""").find(out)?.groupValues?.get(1)?.trim()
        if (caughtErr != null) {
            return when {
                "owner is using that app" in caughtErr.lowercase() -> "App in use by you"
                "timeout" in caughtErr.lowercase() -> "Timed out"
                else -> clip(caughtErr, 54)
            }
        }

        // 2. Android toast / popup
        val popup = Regex("""A message popped up:\s*([^\n]+)""").find(out)?.groupValues?.get(1)?.trim()
        if (popup != null) return "\"${clip(popup, 52)}\""

        // 3. Android app chooser dialog
        if ("Open with " in out && ("Just once" in out || "Always" in out)) {
            val chooser = Regex("""(Open with [^\n]+)""").find(out)?.groupValues?.get(1)?.trim()
            if (chooser != null) return "Chooser: ${clip(chooser, 40)}"
        }

        // 4. Call status / transcript JSON
        if (hasCall(code, "call.")) {
            if ("\"AWAITING_OWNER\"" in out) return "Awaiting approval"
            val state = Regex(""""state"\s*:\s*"([A-Z_]+)"""").find(out)?.groupValues?.get(1)
            if (state != null) {
                val dur = Regex(""""duration"\s*:\s*(\d+)""").find(out)?.groupValues?.get(1)
                val end = Regex(""""end"\s*:\s*"([^"]+)"""").find(out)?.groupValues?.get(1)
                val parts = mutableListOf(state.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() })
                if (dur != null) parts += "${dur}s"
                if (end != null) parts += end
                return parts.joinToString(" · ")
            }
            val spoken = Regex(""""text"\s*:\s*"([^"]{5,90})"""").find(out)?.groupValues?.get(1)
            if (spoken != null) return "\"${clip(spoken, 52)}\""
        }

        // 5. Watch / Schedule JSON
        if (hasWatch(code)) {
            if ("\"status\":\"watching\"" in out || "\"status\": \"watching\"" in out) return "Watching"
            if ("\"stopped\":true" in out || "\"stopped\": true" in out) return "Stopped"
            if (out == "[]") return "No active watches"
        }
        if (hasCall(code, "schedule.")) {
            val st = Regex(""""state"\s*:\s*"(Active|Paused|Ended)"""").find(out)?.groupValues?.get(1)
            if (st != null) {
                val next = Regex(""""next"\s*:\s*"([^"]+)"""").find(out)?.groupValues?.get(1)
                return if (next != null && st == "Active") "$st · $next" else st
            }
        }

        // 6. Notifications
        if (hasCall(code, "notifications.recent(")) {
            val title = Regex("""\[\s*\[\s*"([^"]{2,60})"""").find(out)?.groupValues?.get(1)
                ?: Regex(""""title"\s*:\s*"([^"]{2,60})"""").find(out)?.groupValues?.get(1)
            if (title != null) return "\"${clip(title, 46)}\""
            if (out == "[]" || Regex("""^\s*0\b""").containsMatchIn(out)) return "No alerts"
        }

        // 7. Negative / empty results (high value: catches wrong store / missing items!)
        val noResultsFor = Regex("""No results for "([^"]{1,40})"""", RegexOption.IGNORE_CASE).find(out)?.groupValues?.get(1)
        if (noResultsFor != null) return "No results for \"${clip(noResultsFor, 30)}\""
        if (Regex("""Sorry, we couldn't find any products|No result found\.?""", RegexOption.IGNORE_CASE).containsMatchIn(out)) {
            val hostUrl = extractStructuredPageUrl(out)?.let(::shortUrl)
            return if (hostUrl != null) "$hostUrl · No results" else "No results"
        }
        if (out == "{}" || out == "[]" || out == "null" || out == "undefined") return "No results"

        // 8. Web search / browser URLs (strict provenance: never scrape CDN/asset URLs from raw HTML)
        if (hasCall(code, "web.search(")) {
            parseWebSearchOutcome(out)?.let { return it }
            // Only fall back to scanning stdout URLs if this snippet wasn't mixing local DB/layer search blobs.
            if (!hasCall(code, "layer.search(") && !hasCall(code, "db(")) {
                val urls = URL_RE.findAll(out).map { it.value }.distinct().toList()
                if (urls.isNotEmpty()) {
                    val topHost = urls.firstNotNullOfOrNull(::hostOf)
                    return if (topHost != null) "${pluralize(urls.size, "result")} · $topHost" else pluralize(urls.size, "result")
                }
            }
        }
        // Only surface a page URL from output when code didn't already name the opened/fetched URL(s).
        val codeHasExplicitUrl = (hasCall(code, "web.open(") || hasCall(code, "web.goto(") || hasCall(code, "http(")) &&
            URL_RE.containsMatchIn(code)
        if (hasWeb(code) && !codeHasExplicitUrl) {
            extractStructuredPageUrl(out)?.let(::shortUrl)?.let { return it }
        }

        // 9. UI landmarks & spin detection
        val playing = Regex("""Playing · ([^\n(]{2,54})""").find(out)?.groupValues?.get(1)?.trim()
        if (playing != null) return "Playing: ${clip(playing, 44)}"

        val resultsFor = Regex("""Results for "([^"]{1,36})"""").find(out)?.groupValues?.get(1)
        if (resultsFor != null) return "Results for \"${clip(resultsFor, 32)}\""

        if ("Order confirmed" in out) return "Order confirmed"
        if ("Your screen reads the same as before" in out) return "Screen unchanged"
        if (Regex(""""changed"\s*:\s*false""").containsMatchIn(out)) return "No screen change"

        // 10. Counts, apps, media
        val rowsCap = Regex("""Showing first (\d+) rows""").find(out)?.groupValues?.get(1)
        if (rowsCap != null) return "$rowsCap+ rows"

        val contentRows = Regex("""(?m)^Row:\s*\d+\b""").findAll(out).count()
        if (contentRows > 0) return pluralize(contentRows, "row")

        if (hasCall(code, "apps(")) {
            val found = Regex("""([A-Za-z0-9+ ]+?)\s*=\s*[a-z][a-z0-9_.]+\.[a-z0-9_.]+""")
                .findAll(out).map { it.groupValues[1].trim() }.distinct().toList()
            if (found.isNotEmpty()) {
                val extra = if (found.size > 3) " (+${found.size - 3})" else ""
                return "Found ${found.take(3).joinToString(", ")}$extra"
            }
        }

        if (pictures > 0) {
            return if (pictures == 1 && hasCall(code, "ui.look(")) "Screenshot" else pluralize(pictures, "image")
        }

        // 11. Short clean single-line scalar output (e.g. date, Pages: 4) — only if meaningful & not raw JSON/UI tree/key=value dump
        val lower = out.lowercase()
        if ('\n' !in out && out.length <= 44 &&
            lower !in BOILERPLATE_SCALARS && !out.all { it.isDigit() } &&
            !out.startsWith("[") && !out.startsWith("{") && !out.startsWith("@") &&
            !out.startsWith("Row:") && !Regex("""\b\w+=\S""").containsMatchIn(out) &&
            "button " !in out && "field " !in out && !isSensitive(out)
        ) {
            return out
        }

        return null
    }

    // ---- De-duplication & Privacy ----

    internal fun isRedundant(reference: String, candidate: String): Boolean {
        val ref = normalize(reference)
        val cand = normalize(candidate)
        if (cand.isEmpty() || cand in ref) return true
        if (isBareHost(candidate) && isHostRedundant(reference, candidate)) return true
        val refWords = ref.split(' ').toSet()
        val tokens = cand.split(' ').filter {
            (it.length > 2 || it in SIGNIFICANT_SHORT_WORDS || it.any(Char::isDigit)) && it !in STOP_WORDS
        }
        return tokens.isNotEmpty() && tokens.all { tok ->
            if (tok in SIGNIFICANT_SHORT_WORDS || tok.all(Char::isDigit)) tok in refWords else tok in ref
        }
    }

    /** Drops individual host-only segments (e.g. `originbreads.com`) when the title already names that brand. */
    private fun filterRedundantOutcomeParts(title: String, action: String?, outcome: String): String? {
        if (" · " !in outcome) return outcome
        val kept = outcome.split(" · ").filter { part ->
            if (!isBareHost(part)) true
            else !isHostRedundant(title, part) && (action == null || !isHostRedundant(action, part))
        }
        return kept.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private fun isBareHost(s: String): Boolean {
        val t = s.trim()
        return ' ' !in t && '/' !in t && '.' in t && t.length in 4..60
    }

    internal fun isHostRedundant(reference: String, hostOrUrl: String): Boolean {
        val host = hostOrUrl.trim().substringBefore('/').lowercase().removePrefix("www.")
        val brand = brandLabel(host) ?: return false
        if (brand.length < 4) return false
        val words = normalize(reference).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        for (start in words.indices) {
            val sb = StringBuilder()
            for (end in start until minOf(words.size, start + 3)) {
                sb.append(words[end])
                if (sb.toString() == brand) return true
            }
        }
        return false
    }

    private fun brandLabel(host: String): String? {
        val parts = host.split('.').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val tail2 = parts.takeLast(2).joinToString(".")
        val drop = if (tail2 in MULTI_PART_TLDS && parts.size >= 3) 2 else 1
        return parts.dropLast(drop).lastOrNull()?.replace(Regex("""[^a-z0-9]"""), "")?.takeIf { it.isNotEmpty() }
    }

    internal fun sanitize(text: String, maxChars: Int): String? {
        val flat = text.replace(WS, " ").trim()
        if (flat.isEmpty()) return null
        if (SECRET_KEY_RE.containsMatchIn(flat) || STREET_ZIP_RE.containsMatchIn(flat) ||
            COORDS_RE.containsMatchIn(flat) || BASE64_BLOB_RE.containsMatchIn(flat)
        ) return null
        var safe = flat
        safe = EMAIL_RE.replace(safe, "•••@•••")
        safe = CARD_RE.replace(safe, "••••")
        safe = PHONE_RE.replace(safe, "•••-••••")
        return clip(safe, maxChars)
    }

    private fun isSensitive(text: String) =
        SECRET_KEY_RE.containsMatchIn(text) || EMAIL_RE.containsMatchIn(text) ||
            CARD_RE.containsMatchIn(text) || PHONE_RE.containsMatchIn(text) ||
            COORDS_RE.containsMatchIn(text) || STREET_ZIP_RE.containsMatchIn(text) ||
            BASE64_BLOB_RE.containsMatchIn(text)

    // ---- Parsing helpers ----

    private fun extractTypedText(code: String): String? {
        val uiType = Regex("""\bui\.(?:type|setText)\s*\(([^,]+),\s*(['"`])((?:\\.|(?!\2).)*?)\2""").find(code)
        if (uiType != null) {
            if (SECRET_KEY_RE.containsMatchIn(uiType.groupValues[1])) return null
            return unescape(uiType.groupValues[3])
        }
        val elType = Regex("""\.type\s*\(\s*(['"`])((?:\\.|(?!\1).)*?)\1""").find(code)
        if (elType != null) return unescape(elType.groupValues[2])
        val keys = Regex("""\bui\.keys\s*\(\s*(['"`])((?:\\.|(?!\1).)*?)\1""").find(code)
        if (keys != null) return unescape(keys.groupValues[2])
        return null
    }

    private fun firstStringArg(code: String, fn: String): String? {
        val re = Regex("""\b${Regex.escape(fn)}\s*\(\s*(['"`])((?:\\.|(?!\1).)*?)\1""")
        return re.find(code)?.groupValues?.get(2)?.let(::unescape)
    }

    private fun allFirstStringArgs(code: String, fn: String): List<String> {
        val re = Regex("""\b${Regex.escape(fn)}\s*\(\s*(['"`])((?:\\.|(?!\1).)*?)\1""")
        return re.findAll(code).map { unescape(it.groupValues[2]) }.toList()
    }

    private fun secondStringArg(code: String, fn: String): String? {
        val re = Regex("""\b${Regex.escape(fn)}\s*\(\s*[^,)]+,\s*(['"`])((?:\\.|(?!\1).)*?)\1""")
        return re.find(code)?.groupValues?.get(2)?.let(::unescape)
    }

    private fun thirdStringArg(code: String, fn: String): String? {
        val re = Regex("""\b${Regex.escape(fn)}\s*\(\s*[^,)]+,\s*[^,)]+,\s*(['"`])((?:\\.|(?!\1).)*?)\1""")
        return re.find(code)?.groupValues?.get(2)?.let(::unescape)
    }

    private fun propString(code: String, key: String): String? {
        val re = Regex("""\b${Regex.escape(key)}\s*:\s*(['"`])((?:\\.|(?!\1).)*?)\1""")
        return re.find(code)?.groupValues?.get(2)?.let(::unescape)
    }

    private fun varString(code: String, name: String): String? {
        val re = Regex("""\b${Regex.escape(name)}\s*=\s*(['"`])((?:\\.|(?!\1).)*?)\1""")
        return re.find(code)?.groupValues?.get(2)?.let(::unescape)
    }

    private fun encodedArg(code: String): String? {
        val re = Regex("""encodeURIComponent\s*\(\s*(['"`])((?:\\.|(?!\1).)*?)\1""")
        return re.find(code)?.groupValues?.get(2)?.let(::unescape)
    }

    private fun uriQueryParam(code: String, prefix: String): String? {
        val re = Regex("""${Regex.escape(prefix)}([^'"`&)\s]+)""")
        val raw = re.find(code)?.groupValues?.get(1) ?: return null
        return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
    }

    private fun loopedArrayStrings(code: String): List<String> {
        val arr = Regex("""\[(\s*['"`][^\]\n]{3,320})\]""").find(code)?.groupValues?.get(1) ?: return emptyList()
        return Regex("""(['"`])((?:\\.|(?!\1).){3,80})\1""")
            .findAll(arr).map { unescape(it.groupValues[2]) }.toList()
    }

    private fun extractCliVerbs(script: String): List<String> {
        val skip = setOf("cd", "export", "set", "for", "if", "then", "do", "done", "fi", "echo", "true", "cat", "head", "tail", "wc", "ls")
        return script.split(Regex("""[;&|\n]+"""))
            .mapNotNull { seg ->
                val tok = seg.trim().split(WS).firstOrNull()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                if ('=' in tok || tok.startsWith("#") || tok in skip) return@mapNotNull null
                tok.substringAfterLast('/')
            }
            .distinct()
            .take(3)
    }

    private fun humanContentProvider(uri: String): String = when {
        "sms" in uri.lowercase() -> "SMS"
        "contacts" in uri.lowercase() -> "contacts"
        "calendar" in uri.lowercase() -> "calendar"
        "call_log" in uri.lowercase() -> "call log"
        "media" in uri.lowercase() -> "media"
        else -> uri.substringBefore('/').substringAfterLast('.')
    }

    private fun shortApp(raw: String): String {
        val trimmed = raw.trim()
        KNOWN_PACKAGES[trimmed.lowercase()]?.let { return it }
        if ('.' in trimmed && ' ' !in trimmed) {
            val generic = setOf("com", "org", "net", "android", "apps", "app", "client", "mobile", "google", "dev")
            val part = trimmed.split('.').lastOrNull { it.lowercase() !in generic }
            if (part != null) return part.replaceFirstChar { it.uppercase() }
        }
        return trimmed
    }

    /** Extracts a page URL only from explicit provenance (line 1 URL or structured `"url"` field), never HTML body links. */
    private fun extractStructuredPageUrl(out: String): String? {
        val firstLine = out.lineSequence().firstOrNull()?.trim().orEmpty()
        if (firstLine.startsWith("http://") || firstLine.startsWith("https://")) {
            return URL_RE.find(firstLine)?.value
        }
        return JSON_URL_RE.find(out)?.groupValues?.get(1)
    }

    /** Parses `web.search()`'s `{provider, kind, results: [...]}` payload directly so unrelated stdout URLs don't inflate counts. */
    private fun parseWebSearchOutcome(out: String): String? {
        val match = RESULTS_ARRAY_RE.find(out) ?: return null
        val arrayStart = out.indexOf('[', match.range.first)
        if (arrayStart < 0) return null
        val arr = extractBalancedJsonArray(out, arrayStart) ?: return null
        val parsed = runCatching { org.json.JSONArray(arr) }.getOrNull() ?: return null
        val count = parsed.length()
        if (count == 0) return "No results"
        var firstHost: String? = null
        for (i in 0 until count) {
            val obj = parsed.optJSONObject(i) ?: continue
            val u = obj.optString("url", "")
            firstHost = hostOf(u)
            if (firstHost != null) break
        }
        return if (firstHost != null) "${pluralize(count, "result")} · $firstHost" else pluralize(count, "result")
    }

    private fun extractBalancedJsonArray(s: String, start: Int): String? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until s.length) {
            val c = s[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return s.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun hostOf(url: String): String? = runCatching {
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        uri.host?.lowercase()?.removePrefix("www.")?.takeIf { '.' in it && it.isNotBlank() }
    }.getOrNull()

    private fun shortUrl(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase()?.removePrefix("www.")?.takeIf { '.' in it && it.isNotBlank() } ?: return null
        val segs = uri.path.orEmpty().split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty()) return host
        val tail = "/" + segs.take(2).joinToString("/")
        return if (host.length + tail.length <= 50) host + tail else clip(host + tail, 50)
    }

    private fun looksLikeRegex(s: String) =
        '|' in s || ".*" in s || "\\d" in s || "\\s" in s || (s.startsWith("^") && s.length > 2)

    private fun unescape(s: String) =
        s.replace("\\'", "'").replace("\\\"", "\"").replace("\\n", " ").trim()

    private fun normalize(s: String) =
        s.lowercase().replace(Regex("""[^a-z0-9]+"""), " ").trim()

    private fun clip(s: String, max: Int): String {
        val flat = s.replace(WS, " ").trim()
        if (flat.length <= max) return flat
        val slice = flat.take(max - 1)
        val cut = slice.lastIndexOf(' ')
        return (if (cut >= max / 2) slice.take(cut) else slice) + "…"
    }
}
