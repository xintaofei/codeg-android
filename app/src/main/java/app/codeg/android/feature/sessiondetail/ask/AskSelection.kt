package app.codeg.android.feature.sessiondetail.ask

import android.graphics.Rect as AndroidRect
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import app.codeg.android.R

/**
 * Reply text the user can select, with "Ask" in the selection's menu beside Copy and Select all
 * (U12; desktop's selection bubble). Without [onAsk] it is the text as it was, unselectable.
 *
 * Compose's selection hands its text out only through Copy — to the clipboard it reads from
 * [LocalClipboardManager]. So Ask arms a clipboard that takes the very next copy for the ask
 * instead of the system clipboard, then asks the selection to copy: the user's clipboard is
 * left as it was, and what is asked about is exactly what was selected.
 */
@Composable
fun AskSelectionContainer(onAsk: ((String) -> Unit)?, content: @Composable () -> Unit) {
    if (onAsk == null) {
        content()
        return
    }
    val view = LocalView.current
    val system = LocalClipboardManager.current
    val latestAsk by rememberUpdatedState(onAsk)
    val askLabel = stringResource(R.string.ask_action)
    val clipboard = remember(system) { CapturingClipboard(system) }
    val toolbar = remember(view, clipboard, askLabel) {
        AskTextToolbar(view, askLabel) { copy ->
            clipboard.captureNext { latestAsk(it) }
            copy()
        }
    }
    DisposableEffect(toolbar) { onDispose { toolbar.hide() } }
    CompositionLocalProvider(LocalTextToolbar provides toolbar, LocalClipboardManager provides clipboard) {
        SelectionContainer { content() }
    }
}

/** The system clipboard, except for a copy armed by [captureNext], which goes to its handler. */
internal class CapturingClipboard(private val system: ClipboardManager) : ClipboardManager by system {
    private var armed: ((String) -> Unit)? = null

    fun captureNext(handler: (String) -> Unit) {
        armed = handler
    }

    override fun setText(annotatedString: AnnotatedString) {
        val handler = armed
        if (handler != null) {
            armed = null
            handler(annotatedString.text)
        } else {
            system.setText(annotatedString)
        }
    }
}

/**
 * The floating selection menu: Copy, Select all — and Ask, which hands its handler the
 * selection's own Copy to run (see [AskSelectionContainer]).
 */
internal class AskTextToolbar(
    private val view: View,
    private val askLabel: String,
    private val onAsk: (copy: () -> Unit) -> Unit,
) : TextToolbar {
    private var mode: ActionMode? = null
    private var rect: Rect = Rect.Zero
    private var onCopy: (() -> Unit)? = null
    private var onSelectAll: (() -> Unit)? = null

    override var status: TextToolbarStatus = TextToolbarStatus.Hidden
        private set

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
    ) {
        this.rect = rect
        onCopy = onCopyRequested
        onSelectAll = onSelectAllRequested
        val open = mode
        if (open == null) {
            status = TextToolbarStatus.Shown
            mode = view.startActionMode(callback, ActionMode.TYPE_FLOATING)
        } else {
            open.invalidate()
            open.invalidateContentRect()
        }
    }

    override fun hide() {
        status = TextToolbarStatus.Hidden
        mode?.finish()
        mode = null
    }

    private val callback = object : ActionMode.Callback2() {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            build(menu)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            build(menu)
            return true
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            when (item.itemId) {
                ITEM_COPY -> onCopy?.invoke()
                ITEM_SELECT_ALL -> onSelectAll?.invoke()
                ITEM_ASK -> onCopy?.let(onAsk)
                else -> return false
            }
            if (item.itemId != ITEM_SELECT_ALL) mode.finish()
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            this@AskTextToolbar.mode = null
            status = TextToolbarStatus.Hidden
        }

        override fun onGetContentRect(mode: ActionMode, view: View, outRect: AndroidRect) {
            outRect.set(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt())
        }
    }

    private fun build(menu: Menu) {
        menu.clear()
        // Ask only with something to ask about: Copy is what carries the selection out.
        if (onCopy != null) {
            menu.add(Menu.NONE, ITEM_COPY, 0, android.R.string.copy).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(Menu.NONE, ITEM_ASK, 1, askLabel).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        if (onSelectAll != null) {
            menu.add(Menu.NONE, ITEM_SELECT_ALL, 2, android.R.string.selectAll).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        }
    }

    private companion object {
        const val ITEM_COPY = android.R.id.copy
        const val ITEM_SELECT_ALL = android.R.id.selectAll
        const val ITEM_ASK = 0x00A5_C0DE
    }
}
