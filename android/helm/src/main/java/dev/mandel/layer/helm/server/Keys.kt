package dev.mandel.layer.helm.server

import android.view.KeyEvent
import java.util.Locale

/** Keys by name, and whether typing worked. */
object Keys {
    private val named = linkedMapOf(
        "enter" to KeyEvent.KEYCODE_ENTER, "tab" to KeyEvent.KEYCODE_TAB, "escape" to KeyEvent.KEYCODE_ESCAPE, "back" to KeyEvent.KEYCODE_BACK,
        "backspace" to KeyEvent.KEYCODE_DEL, "delete" to KeyEvent.KEYCODE_FORWARD_DEL,
        "up" to KeyEvent.KEYCODE_DPAD_UP, "down" to KeyEvent.KEYCODE_DPAD_DOWN, "left" to KeyEvent.KEYCODE_DPAD_LEFT, "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
        "home" to KeyEvent.KEYCODE_MOVE_HOME, "end" to KeyEvent.KEYCODE_MOVE_END, "page_up" to KeyEvent.KEYCODE_PAGE_UP, "page_down" to KeyEvent.KEYCODE_PAGE_DOWN,
    )
    // No alt or meta: Android keeps some of those for itself, and shows recents or home on the owner's screen.
    private val held = mapOf("ctrl" to (KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON), "shift" to (KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON))

    /** A key's code, and what's held down with it. */
    @JvmStatic fun parse(name: String): IntArray {
        val parts = name.trim().lowercase(Locale.ROOT).split('+')
        val key = parts.last()
        val code = named[key] ?: key.singleOrNull()?.let {
            when (it) {
                in 'a'..'z' -> KeyEvent.KEYCODE_A + (it - 'a')
                in '0'..'9' -> KeyEvent.KEYCODE_0 + (it - '0')
                else -> null
            }
        }
        val with = parts.dropLast(1).map { held[it] }
        require(code != null && null !in with) { "there's no key called $name. There are ${named.keys.joinToString()}, a to z and 0 to 9, each also with ctrl+ or shift+ in front" }
        return intArrayOf(code, with.fold(0) { all, m -> all or m!! })
    }

    /**
     * Whether a field took what was typed. Some space and punctuate it their
     * own way, and some complete it. [before] is what it held, so that one
     * that ignored it doesn't pass.
     */
    @JvmStatic fun took(typed: String, before: String, holds: String): Boolean {
        val t = letters(typed)
        val h = letters(holds)
        return if (t.isEmpty()) holds.trim() == typed.trim() else t == h || (holds != before && h.startsWith(t))
    }

    private val OTHER = Regex("[^\\p{L}\\p{N}]")
    private fun letters(s: String) = s.lowercase(Locale.ROOT).replace(OTHER, "")
}
