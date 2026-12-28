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

private class SideToolbar(
    private val view: View, private val fallback: TextToolbar,
    private val clipboard: SelectionClipboard, private val ask: (String) -> Unit,
) : ActionMode.Callback2(), TextToolbar {
    private var mode: ActionMode? = null
    private var delegated = false
    private var bounds = Rect.Zero
    private var copy: (() -> Unit)? = null
    private var selectAll: (() -> Unit)? = null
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
        if (copy != null) menu.add(0, ASK, 2, "Ask in side chat")
        return menu.size() > 0
    }

    override fun onGetContentRect(mode: ActionMode, view: View, outRect: android.graphics.Rect) {
        outRect.set(bounds.left.toInt(), bounds.top.toInt(), bounds.right.toInt(), bounds.bottom.toInt())
    }

    override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.copy -> { copy?.invoke(); hide() }
            android.R.id.selectAll -> selectAll?.invoke()
            ASK -> {
                val selected = try { copy?.let(clipboard::capture) } finally { hide() }
                selected?.takeIf { it.isNotEmpty() }?.let(ask)
            }
            else -> return false
        }
        return true
    }

    override fun onDestroyActionMode(mode: ActionMode) {
        if (this.mode === mode) this.mode = null
    }

    override fun hide() {
        mode?.finish()
        mode = null
        if (delegated) fallback.hide()
        delegated = false
    }

    private companion object { const val ASK = 1 }
}

@Composable
internal fun SelectableChatContent(entry: Entry, content: @Composable () -> Unit) {
    val action = LocalSideChat.current
    if (action == null) {
        SelectionContainer(content = content)
        return
    }
    val open by rememberUpdatedState(action)
    val original = LocalClipboardManager.current
    val clipboard = remember(original) { SelectionClipboard(original) }
    val view = LocalView.current
    val fallback = LocalTextToolbar.current
    val id = entry.id
    val turn = entry.turn
    val toolbar = remember(view, fallback, clipboard, id, turn) {
        SideToolbar(view, fallback, clipboard) { open(SideAnchor(id, turn.ifEmpty { null }, it)) }
    }
    DisposableEffect(toolbar) { onDispose { toolbar.hide() } }
    CompositionLocalProvider(LocalClipboardManager provides clipboard, LocalTextToolbar provides toolbar) {
        SelectionContainer(content = content)
    }
}
