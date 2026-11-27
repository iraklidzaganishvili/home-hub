package com.ikohub.term

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ikohub.HubApi
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient

private const val TRANSCRIPT_ROWS = 5000
private const val DEFAULT_TEXT_SP = 12f

/**
 * A live terminal attached to [target] on the PC (pc-agent `/api/term/ws`): a Termux [TerminalView] in an
 * [AndroidView], with one compact key row sized for a phone (Esc, Tab, Ctrl, arrows, ^C; the rest under ⋯) and a
 * status strip.
 *
 * Connects while the screen is started, detaches on stop (the PC keeps the session running) and reattaches
 * on return. Used by the Console screen and by the Claude box (K4) for its terminal view.
 */
@Composable
internal fun TerminalPane(target: TermTarget, api: HubApi, modifier: Modifier = Modifier) {
    // key(): a new target gets a fresh view, session and socket (AndroidView never swaps its view in place).
    key(target, api) { TerminalPaneContent(target, api, modifier) }
}

@Composable
private fun TerminalPaneContent(target: TermTarget, api: HubApi, modifier: Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val termApi = remember(api) { TermApi(api) }
    val socket = remember(target, termApi) {
        TermSocket(scope, { runCatching { termApi.socketRequest(target) }.getOrNull() },
            OkHttpTermSocket.factory(HubApi.client))
    }
    val state by socket.state.collectAsStateWithLifecycle()
    var ctrl by remember(target) { mutableStateOf(false) }
    val textPx = with(LocalDensity.current) { DEFAULT_TEXT_SP.sp.toPx() }
    val holder = remember(target) { TerminalHolder() }

    val view = remember(target) {
        TerminalView(context, null).apply {
            setTextSize(textPx.toInt())
            setTypeface(Typeface.MONOSPACE)
            isFocusable = true
            isFocusableInTouchMode = true
            keepScreenOn = true
        }
    }
    val session = remember(target) {
        TerminalSession(TRANSCRIPT_ROWS, SessionClient(context, view), object : TerminalSession.Remote {
            override fun write(data: ByteArray, offset: Int, count: Int) {
                socket.send(data.copyOfRange(offset, offset + count))
            }

            override fun resize(columns: Int, rows: Int) = socket.resize(columns, rows)
        })
    }
    remember(target) {
        view.setTerminalViewClient(ViewClient(context, view, holder, readCtrl = { ctrl }, clearCtrl = { ctrl = false }))
        view.attachSession(session)
        socket.onOutput = { bytes -> session.feed(bytes, 0, bytes.size) }
        socket.onOpen = {
            // The PC repaints the whole screen on attach; start from a clean emulator so no stale mode
            // (alternate screen, colours) survives a reconnect.
            session.markRunning()
            session.reset()
        }
        holder.textPx = textPx
    }

    DisposableEffect(state) {
        when (state) {
            is TermConnState.Exited -> session.markFinished((state as TermConnState.Exited).code ?: 0)
            else -> Unit
        }
        onDispose { }
    }

    // The hub's foreground is RESUMED (MainActivity); the socket follows it, not STARTED.
    LifecycleResumeEffect(socket) {
        socket.start()
        onPauseOrDispose { socket.stop() }
    }

    Column(modifier.background(Color.Black)) {
        StatusStrip(state, onRetry = { socket.start() })
        AndroidView(
            factory = { view },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
        ExtraKeys(ctrl = ctrl, onCtrl = { ctrl = !ctrl }) { key ->
            when (key) {
                is ExtraKey.Text -> session.write(key.bytes, 0, key.bytes.size)
                is ExtraKey.Code -> view.handleKeyCode(key.keyCode, 0)
                ExtraKey.Paste -> SessionClient(context, view).onPasteTextFromClipboard(session)
            }
            view.requestFocus()
        }
    }
}

/** Short label for the strip above the terminal; null when connected. */
internal fun statusText(state: TermConnState): String? = when (state) {
    TermConnState.Idle, TermConnState.Connecting -> "Connecting…"
    TermConnState.Open -> null
    is TermConnState.Reconnecting -> "Reconnecting (try ${state.attempt}) in ${"%.1f".format(state.delay)} s…"
    is TermConnState.Exited -> if (state.code == null || state.code == 0) "Session ended." else "Session ended (code ${state.code})."
    is TermConnState.Failed -> state.reason
}

@Composable
private fun StatusStrip(state: TermConnState, onRetry: () -> Unit) {
    val text = statusText(state) ?: return
    val final = state is TermConnState.Exited || state is TermConnState.Failed
    Surface(color = if (state is TermConnState.Failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant) {
        Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            if (final) TextButton(onClick = onRetry) { Text(if (state is TermConnState.Exited) "Reattach" else "Retry") }
        }
    }
}

internal sealed class ExtraKey(val label: String, val description: String = label) {
    class Text(label: String, val bytes: ByteArray, description: String = label) : ExtraKey(label, description)
    class Code(label: String, val keyCode: Int, description: String = label) : ExtraKey(label, description)
    /** The clipboard, pasted as the terminal's paste (bracketed when the program asked for it). */
    data object Paste : ExtraKey("Paste")

    companion object {
        /**
         * The one row under the terminal (after Ctrl): what a phone keyboard lacks for Claude Code and a shell. Arrows
         * go through Termux's KeyHandler (honours application cursor mode).
         */
        val row: List<ExtraKey> = listOf(
            Text("Esc", byteArrayOf(0x1b), "Escape"),
            Text("Tab", byteArrayOf(0x09)),
            Code("←", KeyEvent.KEYCODE_DPAD_LEFT, "Left"),
            Code("↑", KeyEvent.KEYCODE_DPAD_UP, "Up"),
            Code("↓", KeyEvent.KEYCODE_DPAD_DOWN, "Down"),
            Code("→", KeyEvent.KEYCODE_DPAD_RIGHT, "Right"),
            Text("^C", byteArrayOf(0x03), "Control C"),
        )

        /** Under ⋯: used now and then (Claude Code's mode switch, menu digits, Enter, paste). */
        val more: List<ExtraKey> = listOf(
            Text("⇧Tab", "\u001b[Z".toByteArray(), "Shift Tab"),
            Text("Enter", byteArrayOf(0x0d)),
            Text("1", "1".toByteArray()),
            Text("2", "2".toByteArray()),
            Text("3", "3".toByteArray()),
            Paste,
        )
    }
}

private val KeyRowBg = Color(0xFF1A1714)
private val KeyFg = Color(0xFFE6DED6)

@Composable
private fun ExtraKeys(ctrl: Boolean, onCtrl: () -> Unit, onKey: (ExtraKey) -> Unit) {
    var more by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().background(KeyRowBg).padding(horizontal = 2.dp, vertical = 2.dp)) {
        val key = Modifier.weight(1f)
        KeyButton(ExtraKey.row[0].label, ExtraKey.row[0].description, key) { onKey(ExtraKey.row[0]) }
        KeyButton(ExtraKey.row[1].label, ExtraKey.row[1].description, key) { onKey(ExtraKey.row[1]) }
        KeyButton("Ctrl", if (ctrl) "Control, on" else "Control", key, active = ctrl, onClick = onCtrl)
        for (k in ExtraKey.row.drop(2)) KeyButton(k.label, k.description, key) { onKey(k) }
        Box(key) {
            KeyButton("⋯", "More keys", Modifier.fillMaxWidth()) { more = true }
            DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                for (k in ExtraKey.more) DropdownMenuItem(
                    text = { Text(k.label, fontFamily = FontFamily.Monospace, fontSize = 15.sp) },
                    onClick = { more = false; onKey(k) })
            }
        }
    }
}

@Composable
private fun KeyButton(label: String, description: String, modifier: Modifier, active: Boolean = false, onClick: () -> Unit) {
    Box(modifier.heightIn(min = 44.dp).padding(1.dp)
        .background(if (active) MaterialTheme.colorScheme.primary else Color(0xFF2A2521), RoundedCornerShape(6.dp))
        .semantics { contentDescription = description }
        .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        Text(label, color = if (active) MaterialTheme.colorScheme.onPrimary else KeyFg, maxLines = 1,
            fontFamily = FontFamily.Monospace, fontSize = 14.sp)
    }
}

/** Mutable bits the view client needs across recompositions. */
private class TerminalHolder {
    var textPx = 0f
    var scale = 1f
}

private class SessionClient(private val context: Context, private val view: TerminalView) : TerminalSessionClient {
    override fun onTextChanged(changedSession: TerminalSession) = view.onScreenUpdated()
    override fun onTitleChanged(changedSession: TerminalSession) = Unit
    override fun onSessionFinished(finishedSession: TerminalSession) = Unit
    override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
        if (text.isNullOrEmpty()) return
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("terminal", text))
    }

    override fun onPasteTextFromClipboard(session: TerminalSession?) {
        val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return
        val text = clip.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString() ?: return
        session?.emulator?.paste(text)
    }

    override fun onBell(session: TerminalSession) = Unit
    override fun onColorsChanged(session: TerminalSession) = view.invalidate()
    override fun onTerminalCursorStateChange(state: Boolean) = Unit
    override fun getTerminalCursorStyle(): Int? = null
    override fun logError(tag: String?, message: String?) = Unit
    override fun logWarn(tag: String?, message: String?) = Unit
    override fun logInfo(tag: String?, message: String?) = Unit
    override fun logDebug(tag: String?, message: String?) = Unit
    override fun logVerbose(tag: String?, message: String?) = Unit
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) = Unit
    override fun logStackTrace(tag: String?, e: Exception?) = Unit
}

private class ViewClient(
    private val context: Context,
    private val view: TerminalView,
    private val holder: TerminalHolder,
    private val readCtrl: () -> Boolean,
    private val clearCtrl: () -> Unit,
) : TerminalViewClient {
    override fun onScale(scale: Float): Float {
        val clamped = scale.coerceIn(0.6f, 2.5f)
        if (kotlin.math.abs(clamped - holder.scale) > 0.05f) {
            holder.scale = clamped
            view.setTextSize((holder.textPx * clamped).toInt())
        }
        return clamped
    }

    override fun onSingleTapUp(e: MotionEvent?) {
        view.requestFocus()
        context.getSystemService(InputMethodManager::class.java)?.showSoftInput(view, 0)
    }

    override fun shouldBackButtonBeMappedToEscape() = false
    // Plain char-by-char input (no composing/suggestions): avoids the Samsung Keyboard problems seen in Control.
    override fun shouldEnforceCharBasedInput() = true
    override fun shouldUseCtrlSpaceWorkaround() = false
    override fun isTerminalViewSelected() = true
    override fun copyModeChanged(copyMode: Boolean) = Unit
    override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: TerminalSession?) = false
    override fun onKeyUp(keyCode: Int, e: KeyEvent?) = false
    override fun onLongPress(event: MotionEvent?) = false
    override fun readControlKey() = readCtrl()
    override fun readAltKey() = false
    override fun readShiftKey() = false
    override fun readFnKey() = false
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?): Boolean {
        if (readCtrl()) clearCtrl()
        return false
    }

    override fun onEmulatorSet() = Unit
    override fun logError(tag: String?, message: String?) = Unit
    override fun logWarn(tag: String?, message: String?) = Unit
    override fun logInfo(tag: String?, message: String?) = Unit
    override fun logDebug(tag: String?, message: String?) = Unit
    override fun logVerbose(tag: String?, message: String?) = Unit
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) = Unit
    override fun logStackTrace(tag: String?, e: Exception?) = Unit
}
