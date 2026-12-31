package dev.mandel.layer.helm.server

import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction

/** A place on the screen. Android's own Rect does nothing off the phone, where reading is tested. */
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top

    fun outside(o: Box) = right <= o.left || left >= o.right || bottom <= o.top || top >= o.bottom
}

/** Nothing to see in it: zero-width characters count as nothing too. */
fun blank(s: String?) = s == null || s.all { it.isWhitespace() || it.category == CharCategory.FORMAT }

/** One element as its app described it at one moment, so reading a screen asks the app only once. */
data class El(
    val at: Box,
    val type: String = "",
    val text: String? = null,
    val desc: String? = null,
    /** Chrome puts a control's name here when it comes from a label beside it. */
    val more: String? = null,
    val hint: String? = null,
    val state: String? = null,
    val canExpand: Boolean = false,
    val canCollapse: Boolean = false,
    val role: String? = null,
    val id: String? = null,
    val app: String? = null,
    val can: Boolean = false,
    val holds: Boolean = false,
    val edit: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val scrolls: Boolean = false,
    val sideways: Boolean = false,
    val selected: Boolean = false,
    val focused: Boolean = false,
    val enabled: Boolean = true,
    val password: Boolean = false,
    val sensitive: Boolean = false,
    /** Its text is only the hint. */
    val hinting: Boolean = false,
    /** Web pages list everything in them. 0: on the screen; -1: scrolled past; 1: further down. */
    val place: Int = 0,
    val visible: Boolean = true,
    /** For acting on it. */
    val node: AccessibilityNodeInfo? = null,
    val kids: List<El> = emptyList(),
) {
    /** From Java, which has no copy(kids = …). */
    fun copyWith(kids: List<El>) = copy(kids = kids)

    /** Never fold a password/sensitive value, or an editable value echo in JSON, into a control label. */
    fun redacted(json: Boolean): El = when {
        password || sensitive -> copy(text = null, desc = null, more = null, state = null,
            hint = null, role = null, kids = emptyList())
        json && edit -> {
            val typed = if (!hinting) text?.takeUnless(::blank) else null
            copy(
                text = null,
                desc = desc?.takeUnless { leaks(it, typed) },
                more = more?.takeUnless { leaks(it, typed) },
                state = state?.takeUnless { leaks(it, typed) },
                hint = hint?.takeUnless { leaks(it, typed) },
                role = role?.takeUnless { leaks(it, typed) },
                kids = kids.mapNotNull { it.scrubTyped(typed) },
            )
        }
        kids.isEmpty() -> this
        else -> copy(kids = kids.map { it.redacted(json) })
    }

    private fun scrubTyped(typed: String?): El? {
        val base = redacted(json = true)
        if (typed == null) return base
        val check: (String?) -> Boolean = if (base.control || base.scrolls) {
            { v -> !blank(v) && v!!.trim().equals(typed.trim(), ignoreCase = true) }
        } else {
            { v -> leaks(v, typed) }
        }
        val scrubbed = base.copy(
            text = base.text?.takeUnless(check),
            desc = base.desc?.takeUnless(check),
            more = base.more?.takeUnless(check),
            state = base.state?.takeUnless(check),
            hint = base.hint?.takeUnless(check),
            role = base.role?.takeUnless(check),
            kids = base.kids.mapNotNull { it.scrubTyped(typed) },
        )
        return if (!scrubbed.control && !scrubbed.scrolls && scrubbed.label == null && scrubbed.hint == null && scrubbed.kids.isEmpty()) {
            null
        } else {
            scrubbed
        }
    }

    private fun leaks(value: String?, typed: String?): Boolean {
        if (blank(value) || blank(typed)) return false
        val v = value!!.trim()
        val t = typed!!.trim()
        return v.equals(t, ignoreCase = true) || (t.length >= 4 && v.contains(t, ignoreCase = true))
    }

    val control get() = can || edit || checkable || holds

    val displayState: String?
        get() = state?.takeUnless(::blank) ?: when {
            canExpand && !canCollapse -> "collapsed"
            canCollapse && !canExpand -> "expanded"
            else -> null
        }

    val label: String?
        get() {
            val own = text.orEmpty().ifEmpty { desc.orEmpty() }
            val more = more.orEmpty()
            return (if (more.isEmpty() || more in own) own else if (own.isEmpty()) more else "$own, $more").takeUnless(::blank)
        }

    /**
     * Leaves out an element that says it's hidden, or is outside its window,
     * but not what's in it: each answers for itself. A hidden holder can have
     * a visible page in it.
     */
    fun shown(window: Box): List<El> {
        val inside = kids.flatMap { it.shown(window) }
        return if (visible && (place != 0 || !at.outside(window))) listOf(copy(kids = inside)) else inside
    }

    companion object {
        /** An element and all in it, hidden or not. */
        @JvmStatic fun of(n: AccessibilityNodeInfo): El {
            val r = Rect().also(n::getBoundsInScreen)
            val x = n.extras
            return El(
                at = Box(r.left, r.top, r.right, r.bottom),
                type = n.className?.toString().orEmpty().substringAfterLast('.'),
                text = n.text?.toString(),
                desc = n.contentDescription?.toString(),
                more = if (Build.VERSION.SDK_INT >= 36) n.supplementalDescription?.toString() else null,
                hint = n.hintText?.toString(),
                state = n.stateDescription?.toString(),
                canExpand = n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_EXPAND },
                canCollapse = n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_COLLAPSE },
                role = x.getCharSequence("AccessibilityNodeInfo.roleDescription")?.toString(),
                id = n.viewIdResourceName?.substringAfterLast('/'),
                app = n.packageName?.toString(),
                can = n.isClickable, holds = n.isLongClickable, edit = n.isEditable,
                checkable = n.isCheckable, checked = n.isChecked,
                scrolls = n.isScrollable, sideways = n.isScrollable && sideways(n),
                selected = n.isSelected, focused = n.isFocused, enabled = n.isEnabled,
                sensitive = Build.VERSION.SDK_INT >= 34 && n.isEditable && n.isAccessibilityDataSensitive,
                password = n.isPassword, hinting = n.isShowingHintText,
                place = if (!x.getBoolean("AccessibilityNodeInfo.offscreen")) 0 else if (x.getInt("AccessibilityNodeInfo.unclippedBottom", r.bottom) <= r.top) -1 else 1,
                visible = n.isVisibleToUser,
                node = n,
                kids = (0 until n.childCount).mapNotNull { n.getChild(it)?.let(::of) },
            )
        }

        private fun sideways(n: AccessibilityNodeInfo): Boolean {
            val ids = n.actionList.map { it.id }
            if (AccessibilityAction.ACTION_SCROLL_DOWN.id in ids || AccessibilityAction.ACTION_SCROLL_UP.id in ids) return false
            if (AccessibilityAction.ACTION_SCROLL_RIGHT.id in ids || AccessibilityAction.ACTION_SCROLL_LEFT.id in ids) return true
            // -1 columns: there are some, but the app hasn't counted them.
            n.collectionInfo?.let { if (it.rowCount == 1 && it.columnCount !in 0..1) return true }
            return n.className?.let { it.endsWith("HorizontalScrollView") || it.endsWith("ViewPager") } == true
        }
    }
}
