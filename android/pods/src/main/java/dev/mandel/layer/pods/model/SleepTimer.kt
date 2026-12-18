package dev.mandel.layer.pods.model

/**
 * Pure persistence & mutation helpers for remembered sleep-timer presets (`1..480` minutes,
 * capped at [MAX_PRESETS] unique choices). Zero Android dependencies so every edge case is
 * deterministically unit-testable on JVM.
 */
object SleepTimerPresets {
    const val MIN_MINUTES = 1
    const val MAX_MINUTES = 480
    const val MAX_PRESETS = 8
    val DEFAULT_PRESETS: List<Int> = listOf(15, 30, 45, 60)
    val DEFAULT_PRESET_SET: Set<Int> = DEFAULT_PRESETS.toSet()

    fun isValidDuration(minutes: Int): Boolean = minutes in MIN_MINUTES..MAX_MINUTES

    fun isCustomPreset(minutes: Int): Boolean = minutes !in DEFAULT_PRESET_SET

    /** Parses a comma-separated persisted preset string, falling back to [DEFAULT_PRESETS] when null. */
    fun parse(wire: String?): List<Int> {
        if (wire == null) return DEFAULT_PRESETS
        if (wire.isBlank()) return emptyList()
        return wire.split(',')
            .mapNotNull { it.trim().toIntOrNull() }
            .filter(::isValidDuration)
            .distinct()
            .sorted()
            .take(MAX_PRESETS)
    }

    /** Encodes a normalized preset list into a comma-separated string for SharedPreferences. */
    fun encode(presets: List<Int>): String =
        presets.filter(::isValidDuration)
            .distinct()
            .sorted()
            .take(MAX_PRESETS)
            .joinToString(",")

    /**
     * Remembers [minutes] in [current], deduplicating, keeping values within `1..480`,
     * capping at [MAX_PRESETS] (evicting the oldest/smallest custom preset first when full),
     * and returning the result sorted ascending.
     */
    fun rememberPreset(current: List<Int>, minutes: Int): List<Int> {
        if (!isValidDuration(minutes)) return current
        val normalized = current.filter(::isValidDuration).distinct().toMutableList()
        if (minutes in normalized) {
            return normalized.sorted().take(MAX_PRESETS)
        }
        while (normalized.size >= MAX_PRESETS) {
            val evictIdx = normalized.indexOfFirst { it !in DEFAULT_PRESET_SET }
                .takeIf { it >= 0 }
                ?: (normalized.size - 1)
            normalized.removeAt(evictIdx)
        }
        normalized.add(minutes)
        return normalized.sorted()
    }

    /** Removes [minutes] from [current]. */
    fun removePreset(current: List<Int>, minutes: Int): List<Int> =
        current.filterNot { it == minutes }
}

/**
 * Pure digit-input reducer for the on-screen 4×3 sleep-timer numeric keypad (no system IME).
 */
object SleepTimerKeypad {
    const val MAX_DIGITS = 3

    /** Appends [digit] (`'0'..'9'`), ignoring leading zeros, >3 digits, or totals >480 min. */
    fun appendDigit(digits: String, digit: Char): String {
        if (digit !in '0'..'9') return digits
        if (digits.isEmpty() && digit == '0') return ""
        if (digits.length >= MAX_DIGITS) return digits
        val candidate = digits + digit
        val parsed = candidate.toIntOrNull() ?: return digits
        if (parsed > SleepTimerPresets.MAX_MINUTES) return digits
        return candidate
    }

    /** Drops the rightmost digit, or stays empty. */
    fun backspace(digits: String): String =
        if (digits.isEmpty()) "" else digits.dropLast(1)

    /** Returns the valid duration in `1..480` minutes, or `null` when empty/out of range. */
    fun parseMinutes(digits: String): Int? =
        digits.toIntOrNull()?.takeIf(SleepTimerPresets::isValidDuration)

    /** Formatted live readout for the keypad ("45 min", "90 min · 1 h 30 m", or "Enter minutes"). */
    fun readout(digits: String): String {
        val m = parseMinutes(digits) ?: return "Enter minutes"
        return if (m < 60) {
            "$m min"
        } else {
            val h = m / 60
            val rem = m % 60
            if (rem == 0) "$m min · $h h" else "$m min · $h h $rem m"
        }
    }
}
