package com.ikohub.term

import androidx.activity.compose.LocalActivity
import androidx.compose.ui.platform.LocalView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.ikohub.ui.kit.*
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
    // The keyboard is the terminal's: left alone it stays up over the screen he goes back to and covers the tabs.
    val host = LocalView.current
    val activity = LocalActivity.current
    DisposableEffect(host) {
        onDispose { if (activity?.isChangingConfigurations != true) ViewCompat.getWindowInsetsController(host)?.hide(WindowInsetsCompat.Type.ime()) }
    }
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

    TerminalFrame(state, ctrl, onCtrl = { ctrl = !ctrl }, onRetry = { socket.start() }, modifier = modifier, onKey = { key ->
        when (key) {
            is ExtraKey.Text -> session.write(key.bytes, 0, key.bytes.size)
            is ExtraKey.Code -> view.handleKeyCode(key.keyCode, 0)
            ExtraKey.Paste -> SessionClient(context, view).onPasteTextFromClipboard(session)
        }
        view.requestFocus()
    }) { AndroidView(factory = { view }, modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp)) }
}

/**
 * What stands around the terminal: its state floats over it (a strip above would change the terminal's height, and with
 * it the rows of whatever runs in it, on every reconnect) and the key row under it.
 */
@Composable
internal fun TerminalFrame(state: TermConnState, ctrl: Boolean, onCtrl: () -> Unit, onRetry: () -> Unit, modifier: Modifier = Modifier,
    onKey: (ExtraKey) -> Unit, terminal: @Composable () -> Unit) {
    val ended = state is TermConnState.Exited || state is TermConnState.Failed
    val dim = animateFloatAsState(if (ended) 0.4f else 1f, HubMotion.fade(), label = "ended")
    Column(modifier.background(MaterialTheme.colorScheme.background)) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = dim.value }) { terminal() }
            StatusFloat(state, onRetry, Modifier.align(if (ended) Alignment.BottomCenter else Alignment.TopCenter))
        }
        ExtraKeys(ctrl, enabled = !ended, onCtrl = onCtrl, onKey = onKey)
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

/** A small pill while it connects, a panel with the way back once it ended; nothing while it works. */
@Composable
private fun StatusFloat(state: TermConnState, onRetry: () -> Unit, modifier: Modifier) {
    val text = statusText(state) ?: return
    val c = MaterialTheme.colorScheme
    val ended = state is TermConnState.Exited || state is TermConnState.Failed
    if (!ended) {
        Row(modifier.padding(top = 10.dp).clip(HubShape.pill).background(c.surfaceContainerHigh).padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically) {
            HubDot(HubTone.Accent, size = 7.dp, live = true)
            Text(text, Modifier.padding(start = 8.dp), style = HubType.meta, color = c.onSurface)
        }
        return
    }
    val failed = state is TermConnState.Failed
    Row(modifier.padding(12.dp).fillMaxWidth().clip(HubShape.card).background(c.surfaceContainerHigh).padding(start = 16.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Glyph(if (failed) Glyphs.Error else Glyphs.Terminal, if (failed) c.error else c.onSurfaceVariant, 19.dp)
        Text(text, Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.bodyMedium, color = c.onSurface)
        HubButton(if (failed) "Retry" else "Reattach", kind = HubButtonKind.Tonal, onClick = onRetry)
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

/** Nine keys abreast on a 360 dp phone: 48 dp high, as wide as that leaves. */
@Composable
private fun ExtraKeys(ctrl: Boolean, enabled: Boolean, onCtrl: () -> Unit, onKey: (ExtraKey) -> Unit) {
    val c = MaterialTheme.colorScheme
    var more by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().background(c.surfaceContainer).padding(horizontal = 4.dp, vertical = 4.dp)) {
        val key = Modifier.weight(1f)
        ExtraKey.row.take(2).forEach { k -> KeyButton(k.label, k.description, key, enabled = enabled) { onKey(k) } }
        KeyButton("Ctrl", if (ctrl) "Control, on" else "Control", key, active = ctrl, enabled = enabled, onClick = onCtrl)
        ExtraKey.row.drop(2).forEach { k -> KeyButton(k.label, k.description, key, enabled = enabled, icon = arrows[k.label]) { onKey(k) } }
        Box(key) {
            KeyButton("More", "More keys", Modifier.fillMaxWidth(), enabled = enabled, icon = Glyphs.More) { more = true }
            DropdownMenu(expanded = more, onDismissRequest = { more = false }, shape = HubShape.well, containerColor = c.surfaceContainerHigh) {
                for (k in ExtraKey.more) DropdownMenuItem(
                    text = { Text(k.label, style = MaterialTheme.typography.bodyLarge) },
                    onClick = { more = false; onKey(k) })
            }
        }
    }
}

private val arrows = mapOf("←" to Glyphs.ArrowLeft, "↑" to Glyphs.Up, "↓" to Glyphs.Down, "→" to Glyphs.ArrowRight)

@Composable
private fun KeyButton(label: String, description: String, modifier: Modifier, active: Boolean = false, enabled: Boolean = true,
    icon: Glyphs? = null, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val ink = (if (active) c.onPrimary else c.onSurface).copy(alpha = if (enabled) 1f else 0.38f)
    Box(modifier.height(48.dp).padding(2.dp).hubPress(HubShape.small, enabled, onClick = onClick)
        .background(if (active) c.primary else c.surfaceContainerHighest)
        .semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
        if (icon != null) Glyph(icon, ink, 17.dp)
        else Text(label, color = ink, maxLines = 1, softWrap = false, fontSize = 13.sp, fontWeight = FontWeight.Medium)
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
