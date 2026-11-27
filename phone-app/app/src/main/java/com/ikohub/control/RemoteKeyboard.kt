package com.ikohub.control

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.Selection
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.ikohub.InputEvent
import com.ikohub.ModifierKey

// ---- Pure logic (unit tested) ----

internal data class KeyboardEdit(val backspaces: Int, val insert: String)

/** What changed at the end of the mirrored text: how many code points to erase, then what to type. */
internal fun keyboardEdit(before: String, after: String): KeyboardEdit {
    var prefix = 0
    while (prefix < before.length && prefix < after.length) {
        val codePoint = before.codePointAt(prefix)
        if (codePoint != after.codePointAt(prefix)) break
        prefix += Character.charCount(codePoint)
    }
    return KeyboardEdit(before.codePointCount(prefix, before.length), after.substring(prefix))
}

private const val TextChunk = 1000

/** One input-socket message of an edit: erases one code point ([erase]) or types [typed] on the PC. */
internal class EditStep(val event: String, val erase: Boolean, val typed: String)

/**
 * Input-socket messages that reproduce [edit] on the PC. Ctrl/Alt/Win turn letters, digits and space into
 * shortcuts. The backspaces that undo an autocorrect replacement never carry [mods] (no Ctrl+Back word wipes).
 */
internal fun editSteps(edit: KeyboardEdit, mods: Set<ModifierKey>): List<EditStep> {
    val steps = ArrayList<EditStep>()
    repeat(edit.backspaces) { steps += EditStep(InputEvent.key("Back", emptySet()), erase = true, typed = "") }
    val shortcut = mods.any { it != ModifierKey.Shift }
    val chunk = StringBuilder()
    var chunkPoints = 0
    fun flush() {
        if (chunk.isNotEmpty()) steps += EditStep(InputEvent.text(chunk.toString()), erase = false, typed = chunk.toString())
        chunk.clear()
        chunkPoints = 0
    }
    var index = 0
    val text = edit.insert
    while (index < text.length) {
        val point = text.codePointAt(index)
        index += Character.charCount(point)
        val typed = String(Character.toChars(point))
        val named = when (point) {
            '\n'.code, '\r'.code -> "Enter"
            '\t'.code -> "Tab"
            else -> null
        }
        val lower = if (point < 128) point.toChar().lowercaseChar() else null
        when {
            named != null -> { flush(); steps += EditStep(InputEvent.key(named, mods), erase = false, typed = typed) }
            shortcut && lower != null && (lower in 'a'..'z' || lower in '0'..'9') -> {
                flush()
                val shifted = point.toChar().isUpperCase()
                steps += EditStep(InputEvent.key(lower.toString(), if (shifted) mods + ModifierKey.Shift else mods),
                    erase = false, typed = typed)
            }
            shortcut && point == ' '.code -> { flush(); steps += EditStep(InputEvent.key("Space", mods), erase = false, typed = typed) }
            else -> {
                chunk.appendCodePoint(point)
                if (++chunkPoints >= TextChunk) flush()
            }
        }
    }
    flush()
    return steps
}

internal fun editEvents(edit: KeyboardEdit, mods: Set<ModifierKey>): List<String> = editSteps(edit, mods).map { it.event }

/** Android key code -> pc-agent key name, for keys the IME sends as key events (or a hardware keyboard). */
internal fun remoteKeyName(keyCode: Int): String? = when (keyCode) {
    KeyEvent.KEYCODE_DEL -> "Back"
    KeyEvent.KEYCODE_FORWARD_DEL -> "Del"
    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> "Enter"
    KeyEvent.KEYCODE_TAB -> "Tab"
    KeyEvent.KEYCODE_ESCAPE -> "Esc"
    KeyEvent.KEYCODE_DPAD_LEFT -> "Left"
    KeyEvent.KEYCODE_DPAD_RIGHT -> "Right"
    KeyEvent.KEYCODE_DPAD_UP -> "Up"
    KeyEvent.KEYCODE_DPAD_DOWN -> "Down"
    KeyEvent.KEYCODE_MOVE_HOME -> "Home"
    KeyEvent.KEYCODE_MOVE_END -> "End"
    KeyEvent.KEYCODE_PAGE_UP -> "PgUp"
    KeyEvent.KEYCODE_PAGE_DOWN -> "PgDn"
    KeyEvent.KEYCODE_INSERT -> "Ins"
    KeyEvent.KEYCODE_SPACE -> "Space"
    in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> "F${keyCode - KeyEvent.KEYCODE_F1 + 1}"
    in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> ('a' + (keyCode - KeyEvent.KEYCODE_A)).toString()
    in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> ('0' + (keyCode - KeyEvent.KEYCODE_0)).toString()
    else -> null
}

/** Modifiers held on a hardware keyboard, from [KeyEvent.getMetaState]. */
internal fun metaModifiers(meta: Int): Set<ModifierKey> = buildSet {
    if (meta and KeyEvent.META_CTRL_ON != 0) add(ModifierKey.Ctrl)
    if (meta and KeyEvent.META_ALT_ON != 0) add(ModifierKey.Alt)
    if (meta and KeyEvent.META_SHIFT_ON != 0) add(ModifierKey.Shift)
    if (meta and KeyEvent.META_META_ON != 0) add(ModifierKey.Win)
}

/**
 * Mirrors what the IME edits into the PC. The IME edits [buffer] through a normal [BaseInputConnection]
 * (so composing text, autocorrect replacements and deleteSurroundingText behave like in any text field);
 * after every edit the difference to [sent] is typed on the PC as backspaces + Unicode text.
 */
internal class RemoteTyping(
    private val send: (String) -> Boolean,
    private val modifiers: () -> Set<ModifierKey>,
    private val modifiersUsed: () -> Unit,
) {
    var sent = ""
        private set

    /**
     * Sync the PC with [text]. Returns true when the buffer should be emptied: newline/tab typed, it grew long,
     * or a latched modifier was used (Ctrl+C must not stay in the buffer). [sent] only holds what the PC actually
     * received, so a refused send is retried by the next edit's diff.
     */
    fun mirror(text: String, composing: Boolean): Boolean {
        val edit = keyboardEdit(sent, text)
        if (edit.backspaces == 0 && edit.insert.isEmpty()) return false
        val mods = modifiers()
        var mirrored = sent
        var typed = false
        for (step in editSteps(edit, mods)) {
            if (!send(step.event)) break
            typed = typed || !step.erase
            mirrored = if (step.erase) mirrored.substring(0, mirrored.offsetByCodePoints(mirrored.length, -1))
                else mirrored + step.typed
        }
        sent = mirrored
        if (typed && mods.isNotEmpty()) {
            modifiersUsed()
            sent = ""
            return true
        }
        return !composing && (text.contains('\n') || text.contains('\t') || text.length > 64)
    }

    fun key(name: String, extra: Set<ModifierKey> = emptySet()) {
        emit(listOf(InputEvent.key(name, modifiers() + extra)))
    }

    fun forget() { sent = "" }

    private fun emit(events: List<String>) {
        if (events.isEmpty()) return
        for (event in events) if (!send(event)) break
        if (modifiers().isNotEmpty()) modifiersUsed()
    }
}

// ---- Android view + input connection ----

internal class RemoteInputView(context: Context) : View(context) {
    val buffer: Editable = Editable.Factory.getInstance().newEditable("")
    var typing: RemoteTyping? = null
    /** Last [RemoteKeyboard] resetKey seen; a new value means the PC caret moved without the IME knowing. */
    var resetKey = 0
    /** Plain = no predictions/autocorrect (Samsung Keyboard only honours this through VISIBLE_PASSWORD). */
    var plain = true
        set(value) {
            if (field == value) return
            field = value
            reset(restart = true)
        }
    private val imm get() = context.getSystemService(InputMethodManager::class.java)
    private var connection: RemoteInputConnection? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = if (plain) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        outAttrs.initialSelStart = buffer.length
        outAttrs.initialSelEnd = buffer.length
        outAttrs.setInitialSurroundingText(buffer)
        return RemoteInputConnection(this).also { connection = it }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = hardwareKey(event) || super.onKeyDown(keyCode, event)

    /** Key events from a hardware keyboard or an IME's sendKeyEvent. */
    fun hardwareKey(event: KeyEvent): Boolean {
        val typing = typing ?: return false
        if (event.action != KeyEvent.ACTION_DOWN) return event.action == KeyEvent.ACTION_UP && remoteKeyName(event.keyCode) != null
        val mods = metaModifiers(event.metaState)
        val name = remoteKeyName(event.keyCode)
        when {
            event.keyCode == KeyEvent.KEYCODE_DEL && mods.isEmpty() && Selection.getSelectionEnd(buffer) > 0 -> {
                val end = buffer.length
                buffer.delete(buffer.toString().offsetByCodePoints(end, -1), end)
                sync()
            }
            name != null && (name.length > 1 || mods.any { it != ModifierKey.Shift }) -> {
                typing.key(name, mods)
                if (name != "Back" && name != "Del") reset(restart = false)
            }
            event.unicodeChar != 0 -> {
                buffer.append(String(Character.toChars(event.unicodeChar)))
                sync()
            }
            name != null -> typing.key(name, mods)
            else -> return false
        }
        return true
    }

    /** Push the buffer's current text to the PC. */
    fun sync() {
        val typing = typing ?: return
        val end = buffer.length
        if (Selection.getSelectionStart(buffer) != end || Selection.getSelectionEnd(buffer) != end) Selection.setSelection(buffer, end)
        val start = BaseInputConnection.getComposingSpanStart(buffer)
        if (typing.mirror(buffer.toString(), start >= 0)) reset(restart = false)
        else imm.updateSelection(this, end, end, start, BaseInputConnection.getComposingSpanEnd(buffer))
    }

    /** Empty the mirror buffer (after Enter, arrows, cursor moves) so the IME starts a fresh word. */
    fun reset(restart: Boolean) {
        val composing = BaseInputConnection.getComposingSpanStart(buffer) >= 0
        BaseInputConnection.removeComposingSpans(buffer)
        buffer.clear()
        Selection.setSelection(buffer, 0)
        typing?.forget()
        if (restart || composing) imm.restartInput(this) else imm.updateSelection(this, 0, 0, -1, -1)
    }

    fun showKeyboard(attempt: Int = 0) {
        if (!isAttachedToWindow) return
        if (!hasFocus()) requestFocus()
        windowInsetsController?.show(WindowInsets.Type.ime())
        imm.showSoftInput(this, 0)
        // Samsung Keyboard sometimes ignores the first request while the window is still settling focus.
        if (attempt < 6) postDelayed({
            if (rootWindowInsets?.isVisible(WindowInsets.Type.ime()) != true) showKeyboard(attempt + 1)
        }, 120L)
    }

    fun hideKeyboard() {
        windowInsetsController?.hide(WindowInsets.Type.ime())
        imm.hideSoftInputFromWindow(windowToken, 0)
        clearFocus()
    }
}

private class RemoteInputConnection(private val view: RemoteInputView) : BaseInputConnection(view, true) {
    private var batch = 0

    override fun getEditable(): Editable = view.buffer

    override fun beginBatchEdit(): Boolean {
        batch++
        return true
    }

    override fun endBatchEdit(): Boolean {
        batch = (batch - 1).coerceAtLeast(0)
        if (batch == 0) view.sync()
        return batch > 0
    }

    private inline fun edit(block: () -> Boolean): Boolean {
        val result = block()
        if (batch == 0) view.sync()
        return result
    }

    override fun commitText(text: CharSequence?, newCursorPosition: Int) = edit { super.commitText(text, newCursorPosition) }
    override fun setComposingText(text: CharSequence?, newCursorPosition: Int) =
        edit { super.setComposingText(text, newCursorPosition) }
    override fun setComposingRegion(start: Int, end: Int) = edit { super.setComposingRegion(start, end) }
    override fun finishComposingText() = edit { super.finishComposingText() }

    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
        val cursor = Selection.getSelectionEnd(view.buffer).coerceAtLeast(0)
        val missingBefore = (beforeLength - cursor).coerceAtLeast(0)
        val missingAfter = (afterLength - (view.buffer.length - cursor)).coerceAtLeast(0)
        val result = edit { super.deleteSurroundingText(beforeLength, afterLength) }
        // The PC holds text the phone never saw (an empty buffer); delete it there too.
        repeat(missingBefore) { view.typing?.key("Back") }
        repeat(missingAfter) { view.typing?.key("Del") }
        return result
    }

    override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
        val text = view.buffer.toString()
        val cursor = Selection.getSelectionEnd(view.buffer).coerceIn(0, text.length)
        val before = text.codePointCount(0, cursor)
        val after = text.codePointCount(cursor, text.length)
        val result = edit { super.deleteSurroundingTextInCodePoints(beforeLength, afterLength) }
        repeat((beforeLength - before).coerceAtLeast(0)) { view.typing?.key("Back") }
        repeat((afterLength - after).coerceAtLeast(0)) { view.typing?.key("Del") }
        return result
    }

    override fun setSelection(start: Int, end: Int): Boolean {
        // Spacebar cursor swipes: move the PC caret instead, then start a fresh buffer there.
        val cursor = view.buffer.length
        if (start == end && start != cursor) {
            val steps = start - cursor
            repeat(kotlin.math.abs(steps).coerceAtMost(200)) { view.typing?.key(if (steps < 0) "Left" else "Right") }
            view.reset(restart = true)
        }
        return true
    }

    override fun sendKeyEvent(event: KeyEvent): Boolean = view.hardwareKey(event)

    override fun performEditorAction(actionCode: Int): Boolean {
        view.typing?.key("Enter")
        view.reset(restart = false)
        return true
    }
}

/** Invisible text editor that owns the soft keyboard while [RemoteKeyboard] is in composition. */
@Composable
internal fun RemoteKeyboard(
    modifiers: Set<ModifierKey>,
    plain: Boolean,
    send: (String) -> Boolean,
    resetKey: Int,
    modifiersUsed: () -> Unit,
) {
    val currentMods by rememberUpdatedState(modifiers)
    val currentSend by rememberUpdatedState(send)
    val currentUsed by rememberUpdatedState(modifiersUsed)
    AndroidView(
        factory = { context ->
            RemoteInputView(context).apply {
                typing = RemoteTyping({ currentSend(it) }, { currentMods }, { currentUsed() })
                this.plain = plain
                this.resetKey = resetKey
                addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) { post { showKeyboard() } }
                    override fun onViewDetachedFromWindow(v: View) = Unit
                })
            }
        },
        update = {
            it.plain = plain
            // A key-row press or a click on the PC screen moved the caret: start a fresh word there.
            if (it.resetKey != resetKey) {
                it.resetKey = resetKey
                it.reset(restart = true)
            }
        },
        onRelease = { view ->
            view.hideKeyboard()
            view.typing = null
        },
        modifier = Modifier.size(1.dp).alpha(0f),
    )
}
