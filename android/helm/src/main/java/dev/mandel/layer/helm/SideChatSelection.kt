package dev.mandel.layer.helm

import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.text.AnnotatedString

internal val LocalSideChat = compositionLocalOf<((SideAnchor?) -> Unit)?> { null }

/** Coordinates clearing active text selections when a turn-level menu opens. */
internal class SelectionClearController {
    private val clearers = linkedSetOf<() -> Boolean>()
    fun register(clear: () -> Boolean): () -> Unit {
        clearers.add(clear)
        return { clearers.remove(clear) }
    }
    fun clearAll(): Boolean {
        var cleared = false
        for (clear in clearers.toList()) if (clear()) cleared = true
        return cleared
    }
}

internal val LocalSelectionClear = compositionLocalOf<SelectionClearController?> { null }

/** Foundation 1.7.3 delivers Copy synchronously via setText, even across Markdown nodes. */
internal class SelectionClipboard(private val original: ClipboardManager) : ClipboardManager by original {
    private var intercept: ((String) -> Unit)? = null

    override fun setText(annotatedString: AnnotatedString) {
        val capture = intercept
        if (capture == null) original.setText(annotatedString) else capture(annotatedString.text)
    }

    fun capture(copy: () -> Unit): String? {
        var selected: String? = null
        intercept = { selected = it }
        try { copy() } finally { intercept = null }
        return selected
    }
}

private class SelectionToolbar(
    private val view: View, private val fallback: TextToolbar,
    private val clipboard: SelectionClipboard, private val label: String, private val action: (String, Rect) -> Unit,
) : ActionMode.Callback2(), TextToolbar {
    private var mode: ActionMode? = null
    private var delegated = false
    private var bounds = Rect.Zero
    private var copy: (() -> Unit)? = null
    private var selectAll: (() -> Unit)? = null
    var shownOnce: Boolean = false
        private set
    override val status get() = when {
        delegated -> fallback.status
        mode != null -> TextToolbarStatus.Shown
        else -> TextToolbarStatus.Hidden
    }

    override fun showMenu(
        rect: Rect, onCopyRequested: (() -> Unit)?, onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?, onSelectAllRequested: (() -> Unit)?,
    ) {
        bounds = rect
        copy = onCopyRequested
        selectAll = onSelectAllRequested
        shownOnce = true
        if (!delegated && mode == null) mode = runCatching {
            view.startActionMode(this, ActionMode.TYPE_FLOATING)
        }.getOrNull()
        val active = mode
        if (active == null) {
            delegated = true
            fallback.showMenu(rect, onCopyRequested, onPasteRequested, onCutRequested, onSelectAllRequested)
        } else {
            active.invalidate()
            active.invalidateContentRect()
        }
    }

    override fun onCreateActionMode(mode: ActionMode, menu: Menu) = onPrepareActionMode(mode, menu)

    override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
        menu.clear()
        if (copy != null) menu.add(0, android.R.id.copy, 0, android.R.string.copy)
        if (selectAll != null) menu.add(0, android.R.id.selectAll, 1, android.R.string.selectAll)
        if (copy != null) menu.add(0, ACTION, 2, label)
        return menu.size() > 0
    }

    override fun onGetContentRect(mode: ActionMode, view: View, outRect: android.graphics.Rect) {
        outRect.set(bounds.left.toInt(), bounds.top.toInt(), bounds.right.toInt(), bounds.bottom.toInt())
    }

    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.copy -> { copy?.invoke(); hide() }
            android.R.id.selectAll -> selectAll?.invoke()
            ACTION -> {
                val rect = bounds
                val selected = try { copy?.let(clipboard::capture) } finally { hide() }
                selected?.takeIf { it.isNotEmpty() }?.let { action(it, rect) }
            }
            else -> return false
        }
        return true
    }

    override fun onDestroyActionMode(mode: ActionMode) {
        if (this.mode === mode) this.mode = null
        shownOnce = false
    }

    override fun hide() {
        mode?.finish()
        mode = null
        if (delegated) fallback.hide()
        delegated = false
    }

    fun clearSelectionFlag() {
        shownOnce = false
    }

    private companion object { const val ACTION = 1 }
}

@Composable
internal fun SelectableChatContent(entry: Entry, content: @Composable () -> Unit) {
    val action = LocalSideChat.current
    if (action == null) {
        val controller = LocalSelectionClear.current
        val fallback = LocalTextToolbar.current
        var reset by remember(entry.id) { mutableIntStateOf(0) }
        DisposableEffect(controller, fallback, entry.id) {
            val unregister = controller?.register {
                if (fallback.status == TextToolbarStatus.Shown) {
                    fallback.hide()
                    reset++
                    true
                } else false
            }
            onDispose { unregister?.invoke() }
        }
        key(reset) { SelectionContainer(content = content) }
        return
    }
    key(entry.id, entry.turn) {
        SelectableContent("Side chat", { text, _ -> action(SideAnchor(entry.id, entry.turn.ifEmpty { null }, text)) }, content)
    }
}

@Composable
internal fun SelectableContent(label: String, action: (String, Rect) -> Unit, content: @Composable () -> Unit) {
    val open by rememberUpdatedState(action)
    val original = LocalClipboardManager.current
    val clipboard = remember(original) { SelectionClipboard(original) }
    val view = LocalView.current
    val fallback = LocalTextToolbar.current
    val controller = LocalSelectionClear.current
    var reset by remember { mutableIntStateOf(0) }
    val toolbar = remember(view, fallback, clipboard, label) {
        SelectionToolbar(view, fallback, clipboard, label) { text, rect -> open(text, rect) }
    }
    DisposableEffect(toolbar, controller) {
        val unregister = controller?.register {
            val active = toolbar.shownOnce || toolbar.status == TextToolbarStatus.Shown
            toolbar.hide()
            if (active) {
                toolbar.clearSelectionFlag()
                reset++
                true
            } else false
        }
        onDispose {
            unregister?.invoke()
            toolbar.hide()
        }
    }
    CompositionLocalProvider(LocalClipboardManager provides clipboard, LocalTextToolbar provides toolbar) {
        key(reset) { SelectionContainer(content = content) }
    }
}
