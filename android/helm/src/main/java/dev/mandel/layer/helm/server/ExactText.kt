package dev.mandel.layer.helm.server

import android.text.Spanned

internal object ExactText {
    @JvmStatic fun change(before: CharSequence?, start: Int, end: Int, text: String, mode: String): String? {
        if (mode == "replace") return text
        if (mode != "selection" || before == null) return null
        if (before is Spanned && before.getSpans(0, before.length, Any::class.java).isNotEmpty()) return null
        fun boundary(i: Int) = i in 0..before.length && (i == before.length || !before[i].isLowSurrogate())
        if (!boundary(start) || !boundary(end)) return null
        return before.toString().replaceRange(minOf(start, end), maxOf(start, end), text)
    }

    @JvmStatic fun verify(expected: String, actual: CharSequence?) =
        if (actual != null && actual.toString() == expected) "verified" else "uncertain"
}
