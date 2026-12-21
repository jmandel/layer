package dev.mandel.layer.inference.providers

import java.io.BufferedReader

data class SseEvent(
    val event: String,
    val data: String,
)

/**
 * WHATWG-compliant Server-Sent Events parser.
 *
 * - Accumulates multi-line `data:` fields joined with `\n` until a blank line.
 * - Resets `event:` back to `"message"` on every blank line.
 * - Ignores comment lines (`:...`), handles both CRLF and LF (via [BufferedReader.readLine]),
 *   and strips at most one leading space after `:`.
 * - Does not dispatch an unterminated event buffer on premature EOF.
 */
object SseReader {
    suspend fun read(
        reader: BufferedReader,
        checkActive: suspend () -> Unit = {},
        onEvent: suspend (SseEvent) -> Boolean,
    ) {
        var eventType = ""
        val dataBuf = StringBuilder()
        var hasData = false

        while (true) {
            checkActive()
            val line = reader.readLine() ?: break
            checkActive()

            if (line.isEmpty()) {
                if (hasData) {
                    val ev = SseEvent(
                        event = eventType.ifEmpty { "message" },
                        data = dataBuf.toString(),
                    )
                    eventType = ""
                    dataBuf.setLength(0)
                    hasData = false
                    if (!onEvent(ev)) return
                } else {
                    eventType = ""
                }
                continue
            }

            if (line[0] == ':') continue

            val colonIdx = line.indexOf(':')
            val field: String
            val value: String
            if (colonIdx < 0) {
                field = line
                value = ""
            } else {
                field = line.substring(0, colonIdx)
                val rawVal = line.substring(colonIdx + 1)
                value = if (rawVal.startsWith(' ')) rawVal.substring(1) else rawVal
            }

            when (field) {
                "event" -> eventType = value
                "data" -> {
                    if (hasData) dataBuf.append('\n')
                    dataBuf.append(value)
                    hasData = true
                }
            }
        }
    }
}
