package com.ikohub.claude

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.disabled
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.ikohub.ui.pressShape
import com.ikohub.ui.rememberPress
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.draw.clip
import com.ikohub.ui.kit.HubMotion

// The Claude box composer row (1.6.4 K8: moved out of ClaudeBoxScreen.kt, then ported from reference app 0.10.1 CBoxComposer).

/** The composer row's round controls (reference app `CBoxComposer.control`). */
private val CONTROL = 40.dp

/**
 * Claude Code's prompt box, laid out like reference app 0.10.1's `CBoxComposer` (colours + font are the user's): one line of
 * attach · message · send, the reason Send is off above it, picked files as chips above that, and the "/" command
 * popup above everything while the draft is a "/" command being typed. No Stop key and no key bar here: Interrupt
 * sits by ⋮ (the chat's controls) and the only key bar is the raw screen's. A read-only (Discord) session shows one
 * line instead of the composer.
 *
 * the user's own behaviour kept from 1.6.3: the keyboard's Send key (or a hardware Enter) sends; a new line is a long-press
 * on send (or Shift+Enter on a hardware keyboard); while voice typing, its "new line" is a new line (see
 * [EnterReader]). Picked files go out with the message as its `attachment_ids` (the PC adds the `[attached: …]` lines).
 * [onPaste] gets copied files pasted into the field, and those the keyboard sends (CBoxPaste.kt); null = text only.
 *
 * A sent "/" command whose menu comes up on the PC (/model …) opens that menu as a sheet ([CBoxSlashMenuSheet]), only
 * for known menu commands; a menu without options is the raw screen's job. [model] feeds the popup and the sheet
 * (null in previews: no popup). [onStop] / [onResume] are kept for the call site; reference app has neither in the composer
 * (sending to a stopped session resumes it).
 */
@Suppress("UNUSED_PARAMETER")
@Composable
internal fun Composer(s: CBoxSession, ui: ClaudeBoxUi, files: List<CBoxDraftFile>, onDraft: (String) -> Unit,
                     onStop: () -> Unit, onResume: () -> Unit, onAttach: () -> Unit, onRemoveFile: (String) -> Unit,
                     model: ClaudeBoxModel? = null, onRawScreen: (() -> Unit)? = {}, onAttachMedia: (() -> Unit)? = null,
                     onRetryFile: ((String) -> Unit)? = null, canStop: Boolean = false, stopping: Boolean = false,
                     state: @Composable () -> Unit = {}, onPaste: ((List<CBoxIncoming>) -> Unit)? = null,
                     onSend: (String, List<CBoxFile>) -> Boolean) {
    val slash = model?.slash
    val slashState by (slash?.state ?: remember { MutableStateFlow(CBoxSlashState()) }).collectAsState()
    var showMenuSheet by remember(s.id) { mutableStateOf(false) }
    // Open the menu sheet when a "/" command's menu came up; close it once that prompt is gone.
    LaunchedEffect(s.id, s.state, s.prompt, slashState.arm) {
        if (slash == null) return@LaunchedEffect
        if (showMenuSheet) {
            if (!CBoxSlashMenuArm.showsSheet(s)) showMenuSheet = false
        } else if (slash.shouldPresent(s)) {
            slash.disarm(s.id)
            showMenuSheet = true
        }
    }
    if (showMenuSheet && model != null) {
        CBoxSlashMenuSheet(s, picking = chooseKey(s.id) in ui.busy, slash = model.slash,
            onChoose = { p, o -> model.choose(s.id, p, o) }, onKey = { model.key(s.id, it) },
            onRawScreen = onRawScreen?.let { open -> { showMenuSheet = false; open() } }, onClose = { showMenuSheet = false },
            notes = ui.promptNotes, error = ui.error, onDismissError = model::dismissError)
    }

    if (s.isReadOnly) {
        CBoxDock { CBoxPcReadOnlyBar("Continues in Discord. Read-only here.") }
        return
    }

    // Local value for smooth typing (and the cursor, for the long-press newline); the model keeps the draft (tab
    // switches, failed sends) and can replace it (edit).
    var value by remember(s.id, ui.draftEpoch) { ui.draft(s.id).let { mutableStateOf(TextFieldValue(it, TextRange(it.length))) } }
    // Voice typing's "new line" types the same "\n" as such a keyboard's Enter: this tells them apart.
    val enterReader = remember(s.id, ui.draftEpoch) { EnterReader() }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    var typing by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val clipboard = remember(context) { CBoxClipboard(context) }
    val block = ui.sendBlock(s)
    val reason = composerReason(s, block)
    val uploading = files.any { it.uploading }
    val canSend = composerCanSend(value.text, files, composerGate(s, reason, block))
    // 1.8.2: a send in flight only spins the key; another message can be sent (it queues behind it).
    val sending = ui.isSending(s.id)
    val query = if (slash != null) CBoxSlash.query(value.text) else null
    LaunchedEffect(query == null, s.id) { if (query != null) slash?.load(s.id) }
    fun apply(v: TextFieldValue) {
        val changed = v.text != value.text
        value = v
        if (changed) onDraft(v.text)
    }
    // reference app's in-field mic: the system speech recognizer (no RECORD_AUDIO here); what it heard is added to the draft.
    // the one-time on-device voice model download (LocalWhisper), shown in the empty field's placeholder
    val voiceModel = com.ikohub.voice.LocalWhisper.download.collectAsState().value
    val dictation = rememberCBoxDictation(s.id) { heard ->
        val t = dictationAppend(value.text, heard)
        apply(TextFieldValue(t, TextRange(t.length)))
    }
    // The draft is cleared only when the message was accepted for sending; a refusal keeps it. It reads the text as it
    // is now, not [canSend] from the last frame: an Enter in the same frame as the first character must still send.
    // Trailing new lines and spaces never go out. Only a known menu command (/model, /config …) arms the menu sheet.
    fun send() {
        // 1.8.1: Send (or a Samsung-style Enter) on an empty draft puts the keyboard away instead of doing nothing.
        if (value.text.isBlank() && files.isEmpty()) { keyboard?.hide(); focusManager.clearFocus(); return }
        val gate = ui.sendBlock(s).let { composerGate(s, composerReason(s, it), it) }
        if (!composerCanSend(value.text, files, gate)) return
        val command = slash != null && CBoxSlash.armsMenu(value.text, slash.commands(s.id))
        if (onSend(value.text.trimEnd(), readyAttachments(files))) {
            enterReader.reset()
            apply(TextFieldValue(""))
            if (command) slash.arm(s.id)
        }
    }
    // Every intended new line comes through here (long-press send, Shift+Enter), never through the keyboard's text.
    fun newline() {
        val sel = value.selection
        apply(TextFieldValue(value.text.replaceRange(sel.min, sel.max, "\n"), TextRange(sel.min + 1)))
    }
    // Keyboards that ignore the Send action (Samsung's, some others) type a "\n" at the cursor instead: that is Send
    // too (a no-op while sending is blocked, like the Send action). An autocorrect fired by that Enter is kept, without
    // the "\n"; with a selection the whole draft goes, untouched. While voice typing, a "\n" is its "new line".
    fun update(v: TextFieldValue) {
        when (val e = composerEdit(enterReader, value, v)) {
            is ComposerEdit.Text -> apply(e.value)
            is ComposerEdit.Send -> { apply(e.value); send() }
        }
    }
    // A row in the "/" popup: run it now through the normal send path (queued by the PC while a turn runs), or put
    // "/name " in the field. With files attached it always goes to the field, so a command never carries them off.
    fun pick(c: CBoxSlashCommand, insert: Boolean) {
        when (val a = CBoxSlash.action(c, insert || files.isNotEmpty())) {
            is CBoxSlash.Action.Insert -> {
                apply(TextFieldValue(a.text, TextRange(a.text.length)))
                runCatching { focus.requestFocus() }
            }
            is CBoxSlash.Action.Send -> { apply(TextFieldValue(a.text, TextRange(a.text.length))); send() }
        }
    }
    if (query != null && slash != null && cboxShowSlashPopup(s, slashState.commands(s.id))) Box(Modifier.padding(horizontal = 12.dp).padding(top = 8.dp)) {
        CBoxSlashPopup(slashState.commands(s.id), query, loading = s.id in slashState.loading, failed = s.id in slashState.failed,
            onPick = ::pick, onRetry = { slash.load(s.id, force = true) })
    }
    // Right after a send the key under the user's thumb may turn into Stop: a second tap of the same press must not stop Claude.
    var justSent by remember(s.id) { mutableStateOf(false) }
    LaunchedEffect(justSent) { if (justSent) { kotlinx.coroutines.delay(800); justSent = false } }
    // One bottom unit: what Claude is doing, why Send is off, the picked files, then attach · message · Stop / Send.
    CBoxDock {
        state()
        // The state line above already says "Starting Claude…" (R1 1.2), and a failed end has its own line with
        // Try again above the chat (R1 1.5): no second line for either (the send gate still holds).
        // R3 2.4: a send key dimmed by the attachments says why ("1 file failed — Retry or remove it").
        val filesWhy = composerFilesReason(files).takeIf { reason == null && (value.text.isNotBlank() || files.isNotEmpty()) }
        // While a card waits, its height matters more: the empty field itself says to answer it first.
        val inField = s.state == CBoxState.Waiting && value.text.isEmpty() && files.isEmpty() && !dictation.listening && !dictation.transcribing
        (reason?.takeUnless { s.state == CBoxState.Starting || s.canRetryClose || inField } ?: filesWhy)?.let {
            Text(it, style = Term.small, color = if (s.state == CBoxState.Waiting || it == filesWhy && files.any { f -> f.error != null })
                Term.waiting else TermColors.dim, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 20.dp, end = 16.dp, top = 12.dp))
        }
        // R3 2.4: chips wrap onto more rows (a failed one with its error and Retry was off screen in a sideways row).
        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
        if (files.isNotEmpty()) androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            files.forEach { f -> FileChip(f, onRetry = onRetryFile?.let { r -> { r(f.key) } }) { onRemoveFile(f.key) } }
        }
        val hasDraft = value.text.isNotBlank() || files.isNotEmpty()
        Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.Bottom) {
            AttachKey(onAttach, onAttachMedia, clipboard, onPaste)
            Row(Modifier.weight(1f).heightIn(min = 44.dp).padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                val field = Modifier.weight(1f).let { m ->
                    if (onPaste == null) m else m.pasteFilesMenu(clipboard, context.getString(android.R.string.paste), onPaste)
                }
                KeyboardFiles(onPaste) { BasicTextField(value, ::update,
                    field.padding(vertical = 10.dp).focusRequester(focus).onFocusChanged { typing = it.isFocused }.onPreviewKeyEvent { e ->
                        // Hardware keyboard: Enter sends, Shift+Enter is a new line (handled here: the field's own newline
                        // would look like a keyboard's Enter to update()).
                        if (e.key == Key.Enter || e.key == Key.NumPadEnter) {
                            if (e.type == KeyEventType.KeyDown) { if (e.isShiftPressed) newline() else send() }
                            true
                        } else if (onPaste != null && e.type == KeyEventType.KeyDown && (e.key == Key.V && e.isCtrlPressed ||
                                e.key == Key.Insert && e.isShiftPressed || e.key == Key.Paste)) {
                            // Ctrl+V, Shift+Insert, or Paste on a keyboard's editing panel, with files copied. Words are
                            // the field's own paste, also those copied along with a file.
                            clipboard.files().takeIf { it.isNotEmpty() }?.let(onPaste) != null && !clipboard.hasText()
                        } else false
                    },
                    maxLines = 8,
                    textStyle = Term.body.copy(color = TermColors.text), cursorBrush = SolidColor(TermColors.accent),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                    decorationBox = { inner ->
                        Box {
                            if (value.text.isEmpty()) Text(when {
                                inField && reason != null -> reason
                                dictation.listening -> "Listening…"
                                dictation.transcribing -> "Transcribing…"
                                voiceModel != null && voiceModel.error == null -> "Message · voice model ${voiceModel.percent}%"
                                else -> "Message"
                            }, style = Term.body,
                                color = if (inField && reason != null) TermColors.dim else TermColors.faint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            inner()
                        }
                    }) }
                if (dictation.available) MicKey(dictation.listening, dictation::toggle)
            }
            // While Claude works the key at the edge is Stop. Send joins it as soon as there is something to send, and stays
            // while the user types (on an empty draft it puts the keyboard away, so it must not turn into Stop under his thumb).
            SwapKey(canStop) { StopKey(enabled = !stopping && !justSent, onStop) }
            SwapKey(!canStop || hasDraft || typing || sending) {
                SendKey(canSend, busy = sending || uploading,
                    label = composerFilesReason(files)?.let { "Send, off: $it" } ?: if (uploading) "Waiting for uploads" else "Send",
                    onNewline = ::newline,
                    onEmpty = if (typing && value.text.isBlank() && files.isEmpty()) ({ keyboard?.hide(); focusManager.clearFocus() }) else null,
                    onSend = { justSent = true; send() })
            }
        }
    }
}

/** The bottom of a chat: one soft surface that holds Claude's state line and the message row, and glides as they change. */
@Composable
internal fun CBoxDock(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 8.dp).clip(DOCK_SHAPE).background(TermColors.raised)
        .animateContentSize(HubMotion.move()), content = content)
}

private val DOCK_SHAPE = RoundedCornerShape(28.dp)

/** Stop and Send trade places: one grows in as the other shrinks away, so the row never jumps. */
@Composable
private fun androidx.compose.foundation.layout.RowScope.SwapKey(visible: Boolean, key: @Composable () -> Unit) {
    AnimatedVisibility(visible, enter = expandHorizontally(HubMotion.move()) + scaleIn(HubMotion.snap(), 0.6f) + fadeIn(HubMotion.fade()),
        exit = shrinkHorizontally(HubMotion.move()) + scaleOut(HubMotion.snap(), 0.6f) + fadeOut(HubMotion.fadeOut()), label = "key") { key() }
}

/** Stop: a light circle with the stop square, 44 dp to touch like Send beside it. */
@Composable
private fun StopKey(enabled: Boolean, onClick: () -> Unit) {
    val press = rememberPress()
    Box(Modifier.size(48.dp, 44.dp).semantics { contentDescription = "Stop"; if (!enabled) disabled() }
        .clickable(interactionSource = press, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(CONTROL).pressShape(press, CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape),
            contentAlignment = Alignment.Center) {
            Box(Modifier.size(13.dp).background(if (enabled) TermColors.text else TermColors.faint, RoundedCornerShape(3.dp)))
        }
    }
}

/** 1.9.2: a PC chat whose tab on the PC couldn't be matched (`attach: read_only`): nothing can be typed into it. */
internal const val PC_TAB_NOT_MATCHED = "This PC chat can't be controlled from the phone"

/**
 * Why the user can't write to PC chat [s] at all (the composer is replaced by this one line, its cards are read-only); null
 * = he can (or [s] is a phone chat). [computerSend] = the PC's `computer_send` switch as last listed.
 */
internal fun computerSendBlock(s: CBoxSession, computerSend: Boolean): String? = when {
    !s.isComputer -> null
    s.isEndedComputer -> CHAT_ENDED_ON_PC
    s.attachReadOnly -> PC_TAB_NOT_MATCHED
    !computerSend -> PC_SEND_OFF
    else -> null
}

/**
 * Why Send is off, shown above the field (reference app `CBoxComposerGate.reason`); null = the state allows sending (a send in
 * flight shows on the send key instead). [block] = [ClaudeBoxUi.sendBlock], the model's own gate, for what reference app doesn't
 * name (a prompt still on screen outside `waiting`).
 */
internal fun composerReason(s: CBoxSession, block: String?): String? = when {
    s.isReadOnly -> "Continues in Discord"
    s.state == CBoxState.Starting -> "Claude is starting…"
    s.state == CBoxState.Waiting ->
        if (s.prompt != null) "Answer the prompt above first" else "Claude is waiting — answer its card above"
    s.canRetryClose -> "Claude didn't stop. Retry close"
    s.state == CBoxState.Closing -> "Closing on the PC…"
    s.state == CBoxState.Archived -> "Archived — reopen it from History"
    block == "Sending…" -> null
    else -> block
}

/**
 * The draft with dictated [heard] text added at its end (reference app appends): a space between them unless the draft is empty
 * or already ends in whitespace.
 */
internal fun dictationAppend(draft: String, heard: String): String {
    val h = heard.trim()
    if (h.isEmpty()) return draft
    return if (draft.isEmpty() || draft.last().isWhitespace()) draft + h else "$draft $h"
}

/**
 * The composer's mic: [available] = a speech recognizer activity resolves or on-device whisper can run; [listening]
 * while it is up. 12-07: on-device whisper ([com.ikohub.voice.LocalWhisper], the S24's NPU) once its model is
 * downloaded: tap to record, tap again to stop, then [transcribing] until the text lands. Before that, or when it
 * fails, Google's recognizer as before.
 */
@androidx.compose.runtime.Stable
internal class CBoxDictation(val available: Boolean) {
    var listening by mutableStateOf(false)
    var transcribing by mutableStateOf(false)
    /** Opens the recognizer or starts recording (set by [rememberCBoxDictation] on every composition). */
    internal var start: () -> Unit = {}
    /** Ends an on-device recording and transcribes it; unset for the system recognizer. */
    internal var finish: (() -> Unit)? = null
    /** "Dictate" opens the recognizer; "Stop dictation" ends a recording, or (system recognizer) stops waiting on it. */
    fun toggle() {
        when {
            transcribing -> Unit
            listening -> finish?.invoke() ?: run { listening = false }
            else -> start()
        }
    }

    companion object {
        fun intent(): android.content.Intent = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)

        /** Some recognizer activity can take [intent] (needs the manifest's `<queries>` on Android 11+). */
        @Suppress("DEPRECATION")
        fun available(context: android.content.Context): Boolean =
            runCatching { context.packageManager.queryIntentActivities(intent(), 0).isNotEmpty() }.getOrDefault(false)
    }
}

/** The mic's state and launcher; [onHeard] gets the recognised text (also when it lands after a rotation). */
@Composable
private fun rememberCBoxDictation(key: String, onHeard: (String) -> Unit): CBoxDictation {
    val context = androidx.compose.ui.platform.LocalContext.current
    val system = remember(context) { CBoxDictation.available(context) }
    val local = remember(context) { com.ikohub.voice.LocalWhisper.supported() }
    val dictation = remember(key, system, local) { CBoxDictation(system || local) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val recorder = remember(key) { com.ikohub.voice.MicRecorder() }
    val currentOnHeard = androidx.compose.runtime.rememberUpdatedState(onHeard)
    androidx.compose.runtime.DisposableEffect(recorder) {
        onDispose { recorder.cancel(); dictation.listening = false }
    }
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        dictation.listening = false
        val heard = r.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (r.resultCode == android.app.Activity.RESULT_OK && !heard.isNullOrBlank()) onHeard(heard)
    }
    fun systemRecognizer() {
        dictation.finish = null
        if (!system) return
        try {
            dictation.listening = true
            launcher.launch(CBoxDictation.intent())
        } catch (_: android.content.ActivityNotFoundException) {
            dictation.listening = false
        }
    }
    fun record() {
        if (!recorder.start()) { systemRecognizer(); return }
        dictation.listening = true
        dictation.finish = {
            val pcm = recorder.stop()
            dictation.listening = false
            dictation.transcribing = true
            scope.launch {
                val heard = try { com.ikohub.voice.LocalWhisper.transcribe(context, pcm) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
                dictation.transcribing = false
                when {
                    heard == null -> {
                        android.widget.Toast.makeText(context, "On-device dictation failed: using Google's", android.widget.Toast.LENGTH_SHORT).show()
                        systemRecognizer()
                    }
                    heard.isNotBlank() -> currentOnHeard.value(heard)
                }
            }
        }
        // the model loads while the user talks (about 2 s), as pc's dictate starts its server on key-down
        scope.launch { runCatching { com.ikohub.voice.LocalWhisper.preload(context) } }
    }
    val askMic = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) record() else systemRecognizer()
    }
    dictation.start = start@{
        if (!com.ikohub.voice.LocalWhisper.usable(context)) {
            if (local && com.ikohub.voice.LocalWhisper.download.value == null) {
                com.ikohub.voice.LocalWhisper.ensureDownloaded(context)
                android.widget.Toast.makeText(context, "Downloading the on-device voice model (870 MB); Google's recognizer until then",
                    android.widget.Toast.LENGTH_LONG).show()
            } else if (local) {
                com.ikohub.voice.LocalWhisper.ensureDownloaded(context)   // retries after a failed attempt
            }
            systemRecognizer()
            return@start
        }
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) record() else askMic.launch(android.Manifest.permission.RECORD_AUDIO)
    }
    return dictation
}

/**
 * reference app `mic` / `stop.fill` in the field's right end, muted, accent while listening. 12-03: 48 wide (was 36); 44 tall so
 * the field doesn't grow, and Compose's minimum touch size takes the hit area to 48 above and below.
 */
@Composable
private fun MicKey(listening: Boolean, onClick: () -> Unit) {
    val tint = if (listening) TermColors.accent else TermColors.dim
    // 12-08 (the user): the press showed as the whole 48x44 touch box, a square spilling past the field's rounded border;
    // now it is a 36 dp circle inside the field, the touch box unchanged (ui/Press.kt).
    val press = rememberPress()
    Box(Modifier.size(width = 48.dp, height = 44.dp)
        .semantics { contentDescription = if (listening) "Stop dictation" else "Dictate" }
        .clickable(interactionSource = press, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(36.dp).pressShape(press, CircleShape))
        androidx.compose.foundation.Canvas(Modifier.size(18.dp)) {
            val w = size.width
            if (listening) {
                drawRoundRect(tint, topLeft = androidx.compose.ui.geometry.Offset(w * 0.2f, w * 0.2f),
                    size = androidx.compose.ui.geometry.Size(w * 0.6f, w * 0.6f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.1f))
            } else {
                val sw = w * 0.1f
                val stroke = androidx.compose.ui.graphics.drawscope.Stroke(sw, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                drawRoundRect(tint, topLeft = androidx.compose.ui.geometry.Offset(w * 0.34f, w * 0.06f),
                    size = androidx.compose.ui.geometry.Size(w * 0.32f, w * 0.54f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.16f), style = stroke)
                drawArc(tint, 0f, 180f, false, topLeft = androidx.compose.ui.geometry.Offset(w * 0.2f, w * 0.26f),
                    size = androidx.compose.ui.geometry.Size(w * 0.6f, w * 0.5f), style = stroke)
                drawLine(tint, androidx.compose.ui.geometry.Offset(w * 0.5f, w * 0.76f),
                    androidx.compose.ui.geometry.Offset(w * 0.5f, w * 0.94f), sw, androidx.compose.ui.graphics.StrokeCap.Round)
            }
        }
    }
}

/**
 * Paperclip in a 42 dp circle. With [onMedia] it opens reference app's menu (Photos & videos / Files, and Paste while a file is
 * copied); else it picks files.
 */
@Composable
private fun AttachKey(onFiles: () -> Unit, onMedia: (() -> Unit)?, clipboard: CBoxClipboard, onPaste: ((List<CBoxIncoming>) -> Unit)?) {
    var open by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    Box {
        CBoxRoundKey(CBoxIcon.Attach, "Attach", tint = TermColors.dim, fill = Color.Transparent,
            diameter = CONTROL) { if (onMedia != null) open = true else onFiles() }
        if (onMedia != null) DropdownMenu(open, onDismissRequest = { open = false }, shape = CBoxShape.card, containerColor = TermColors.raisedHigh) {
            // R3 2.4: each choice with its icon.
            DropdownMenuItem(text = { Text("Photos & videos", style = Term.body, color = TermColors.text) },
                leadingIcon = { CBoxGlyph(CBoxIcon.Photo, TermColors.dim, CBoxIconSize.key) },
                onClick = { open = false; onMedia() }, modifier = Modifier.heightIn(min = 48.dp))
            DropdownMenuItem(text = { Text("Files", style = Term.body, color = TermColors.text) },
                leadingIcon = { CBoxGlyph(CBoxIcon.File, TermColors.dim, CBoxIconSize.key) },
                onClick = { open = false; onFiles() }, modifier = Modifier.heightIn(min = 48.dp))
            // Looked at when the menu opens; the clip itself is read only on the tap (Android then says it was pasted).
            if (onPaste != null && remember(open) { clipboard.mayHaveFiles() }) DropdownMenuItem(
                text = { Text("Paste", style = Term.body, color = TermColors.text) },
                leadingIcon = { CBoxGlyph(CBoxIcon.Paste, TermColors.dim, CBoxIconSize.key) },
                onClick = {
                    open = false
                    clipboard.files().takeIf { it.isNotEmpty() }?.let(onPaste)
                        ?: android.widget.Toast.makeText(context, "No file to paste", android.widget.Toast.LENGTH_SHORT).show()
                }, modifier = Modifier.heightIn(min = 48.dp))
        }
    }
}

/** the reference app's send circle: accent when it can send, a spinner while sending or uploading; long-press = new line (user). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SendKey(enabled: Boolean, busy: Boolean, label: String, onNewline: () -> Unit, onEmpty: (() -> Unit)? = null,
                    onSend: () -> Unit) {
    // 12-03: the press shows on the send circle, not on the square touch box around it.
    val press = rememberPress()
    Box(Modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp)
        .semantics { contentDescription = label; if (!enabled) disabled() }
        .combinedClickable(interactionSource = press, indication = null, role = Role.Button, onLongClickLabel = "New line", onLongClick = onNewline,
            // 1.8.1: the arrow on an empty, focused draft puts the keyboard away (the real send gates stay as they were).
            onClick = { if (enabled) onSend() else onEmpty?.invoke() }),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(CONTROL).pressShape(press, CircleShape).background(if (enabled) TermColors.accent else TermColors.raisedHigh, CircleShape),
            contentAlignment = Alignment.Center) {
            if (busy) CircularProgressIndicator(Modifier.size(16.dp), color = if (enabled) TermColors.bg else TermColors.dim, strokeWidth = 2.dp)
            else CBoxGlyph(CBoxIcon.Send, if (enabled) TermColors.bg else TermColors.faint, CBoxIconSize.composer)
        }
    }
}

/**
 * Something to send (text, or an uploaded file), nothing still uploading or failed (a failed file is never dropped
 * silently: the user removes it first), and nothing blocking the send.
 */
/** 1.9.2: while starting, "Claude is starting…" is a hint only: a message typed then waits for Claude. */
internal fun composerGate(s: CBoxSession, reason: String?, block: String?) = if (s.state == CBoxState.Starting) block else reason ?: block

/** Why the attachments hold Send back, or null: "1 file failed — Retry or remove it", "Waiting for 2 uploads…". */
internal fun composerFilesReason(files: List<CBoxDraftFile>): String? {
    val failed = files.count { it.error != null }
    val uploading = files.count { it.uploading && it.error == null }
    return when {
        failed == 1 -> "1 file failed — Retry or remove it"
        failed > 1 -> "$failed files failed — Retry or remove them"
        uploading == 1 -> "Waiting for 1 upload…"
        uploading > 1 -> "Waiting for $uploading uploads…"
        else -> null
    }
}

internal fun composerCanSend(text: String, files: List<CBoxDraftFile>, block: String?) =
    block == null && files.none { it.uploading || it.error != null } && (text.isNotBlank() || files.any { it.ready })

/**
 * An attached file above the composer (reference app `CBoxDraftChip`): icon (a warning when it failed), name, a thin meter while
 * uploading, "<why> · tap to retry" when it failed (with [onRetry]), × to drop it.
 */
@Composable
private fun FileChip(f: CBoxDraftFile, onRetry: (() -> Unit)?, onRemove: () -> Unit) {
    val failedRetry = f.error != null && onRetry != null
    // R3 2.4: a failed chip grows to show its whole error (3 lines) and has its own Retry key.
    Row(Modifier.heightIn(min = 44.dp).background(TermColors.raisedHigh, RoundedCornerShape(10.dp))
        .padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (f.error != null) Text("⚠", style = Term.small, color = Term.waiting)
        else CBoxGlyph(CBoxIcon.File, TermColors.dim, CBoxIconSize.inline)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.widthIn(max = if (f.error != null) 200.dp else 150.dp).padding(vertical = if (f.error != null) 6.dp else 0.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(f.name, style = Term.small, color = TermColors.text, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            when {
                f.error != null -> Text(f.error, style = Term.tiny, color = Term.waiting, maxLines = 3, overflow = TextOverflow.Ellipsis)
                f.uploading -> LinearProgressIndicator(Modifier.width(80.dp).height(2.dp), color = TermColors.accent,
                    trackColor = TermColors.rule)
            }
        }
        if (failedRetry) TextKey("Retry", bold = true, description = "Retry the upload of ${f.name}",
            modifier = Modifier.padding(start = 6.dp)) { onRetry?.invoke() }
        Box(Modifier.heightIn(min = 44.dp).widthIn(min = 30.dp).semantics { contentDescription = "Remove ${f.name}" }
            .clickable(role = Role.Button, onClick = onRemove), contentAlignment = Alignment.Center) {
            CBoxGlyph(CBoxIcon.Close, TermColors.dim, 11.dp)
        }
    }
}

/**
 * What a keyboard that ignores the Send action did on its Enter key, or null when [next] is ordinary editing. Non-null
 * is the draft to send (no "\n"), when [next] is [prev] with:
 * - one "\n" typed at the collapsed cursor;
 * - the selection replaced by one "\n" (Enter over a selection sends the whole draft, like a desktop chat app);
 * - the word being typed replaced (autocorrect, a suggestion, a composition commit) and one "\n" after it, the cursor
 *   right after that "\n" ("teh" -> "the\n"): the correction is kept.
 * Never Send: paste (text inserted at the cursor without replacing anything, unless it is a bare "\n"; several words or
 * a long run replacing the word being typed), anything with a
 * second new line, edits away from the cursor, and a composition spanning several words (voice typing dictates whole
 * phrases as one composition, so its "new line" stays a new line).
 */
internal fun typedEnter(prev: TextFieldValue, next: TextFieldValue): TextFieldValue? {
    val cur = next.selection
    if (!cur.collapsed || cur.start == 0 || next.text[cur.start - 1] != '\n') return null
    val c = cur.start
    val sel = prev.selection
    // Everything after the cursor (after the selection) is untouched.
    val tailLen = prev.text.length - sel.max
    if (next.text.length - c != tailLen || !next.text.regionMatches(c, prev.text, sel.max, tailLen)) return null
    val head = next.text.substring(0, c - 1)
    val before = prev.text.substring(0, sel.min)
    // The keyboard's composition ended with its Enter: none is kept (a blocked send leaves this draft in the field).
    val done = prev.copy(composition = null)
    if (!sel.collapsed) return if (head == before) done else null
    val composing = prev.composition?.takeIf { it.max == sel.min && !it.collapsed }
    if (composing != null && isPhrase(prev.text.substring(composing.min, composing.max))) return null
    if (head == before) return done
    var p = 0
    while (p < head.length && p < before.length && head[p] == before[p]) p++
    val from = if (composing != null) { if (p < composing.min) return null; composing.min } else p
    val old = before.substring(from)
    val new = head.substring(from)
    if (old.isEmpty() || '\n' in old || '\n' in new || isPhrase(old)) return null
    // A correction is one word, not much longer than the one it replaces: several words, or a long run, are a paste
    // (the clipboard chip while a word is underlined), which stays text.
    if (isPhrase(new) || new.length > old.length + MAX_CORRECTION_GROWTH) return null
    // A correction leaves a word before the "\n"; an edit that only deleted the word isn't one.
    if (new.isEmpty() && head.lastOrNull()?.isWhitespace() != false) return null
    return TextFieldValue(head + prev.text.substring(sel.max), TextRange(c - 1))
}

/** How many characters a correction or completion may add to the word it replaces ("inter" -> "international"). */
private const val MAX_CORRECTION_GROWTH = 16

/** Several words (inner whitespace): a dictated phrase, not a keyboard's word. */
private fun isPhrase(t: String) = t.trim().any(Char::isWhitespace)

@Composable
internal fun PromptField(value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier,
                        enabled: Boolean = true, singleLine: Boolean = false) {
    BasicTextField(value, onChange, modifier, enabled = enabled, singleLine = singleLine, maxLines = if (singleLine) 1 else 6,
        textStyle = Term.body.copy(color = TermColors.text), cursorBrush = SolidColor(TermColors.accent),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        decorationBox = { inner ->
            Box {
                if (value.isEmpty()) Text(hint, style = Term.body, color = TermColors.faint)
                inner()
            }
        })
}

/** The one main action of a sheet or empty screen: a full-width filled bar, 52 dp tall. */
@Composable
internal fun PrimaryKey(label: String, enabled: Boolean = true, color: Color = Color.Unspecified, onClick: () -> Unit) {
    val fill = if (color != Color.Unspecified) color else TermColors.accent
    Box(Modifier.fillMaxWidth().heightIn(min = 52.dp)
        .clip(RoundedCornerShape(12.dp)).background(if (enabled) fill else TermColors.raisedHigh)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Text(label, style = Term.strong, color = if (enabled) TermColors.bg else TermColors.faint)
    }
}

@Composable
internal fun SecondaryKey(label: String, onClick: () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        Text(label, style = Term.body, color = TermColors.dim)
    }
}
