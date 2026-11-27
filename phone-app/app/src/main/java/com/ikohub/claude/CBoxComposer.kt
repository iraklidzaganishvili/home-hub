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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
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

// The Claude box composer row (1.6.4 K8: moved out of ClaudeBoxScreen.kt, then ported from reference app 0.10.1 CBoxComposer).

/** The composer row's round controls (reference app `CBoxComposer.control`). */
private val CONTROL = 42.dp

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
                     onRetryFile: ((String) -> Unit)? = null,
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

    val fade = Brush.verticalGradient(0f to TermColors.bg.copy(alpha = 0f), 0.35f to TermColors.bg.copy(alpha = 0.92f), 1f to TermColors.bg)
    if (s.isReadOnly) {
        Box(Modifier.fillMaxWidth().background(fade).padding(horizontal = 16.dp, vertical = 10.dp)) {
            Box(Modifier.fillMaxWidth().heightIn(min = CONTROL).background(TermColors.raised, RoundedCornerShape(50)),
                contentAlignment = Alignment.Center) {
                Text("Continues in Discord. Read-only here.", style = Term.body, color = TermColors.dim)
            }
        }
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
    // the reference app's in-field mic: the system speech recognizer (no RECORD_AUDIO here); what it heard is added to the draft.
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
    Column(Modifier.fillMaxWidth().background(fade).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        reason?.let {
            Text(it, style = Term.small, color = if (s.state == CBoxState.Waiting) Term.waiting else TermColors.dim, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 16.dp))
        }
        if (query != null && slash != null && cboxShowSlashPopup(s, slashState.commands(s.id))) {
            CBoxSlashPopup(slashState.commands(s.id), query, loading = s.id in slashState.loading, failed = s.id in slashState.failed,
                onPick = ::pick, onRetry = { slash.load(s.id, force = true) })
        }
        if (files.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            files.forEach { f -> FileChip(f, onRetry = onRetryFile?.let { r -> { r(f.key) } }) { onRemoveFile(f.key) } }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AttachKey(onAttach, onAttachMedia)
            Row(Modifier.weight(1f).heightIn(min = CONTROL)
                .background(TermColors.raised, RoundedCornerShape(CONTROL / 2))
                .border(if (dictation.listening) 1.dp else 0.5.dp,
                    if (dictation.listening) TermColors.accent.copy(alpha = 0.6f) else TermColors.rule.copy(alpha = 0.7f),
                    RoundedCornerShape(CONTROL / 2))
                .padding(start = 16.dp, end = if (dictation.available) 4.dp else 8.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(value, ::update,
                    Modifier.weight(1f).padding(vertical = 10.dp).focusRequester(focus).onFocusChanged { typing = it.isFocused }.onPreviewKeyEvent { e ->
                        // Hardware keyboard: Enter sends, Shift+Enter is a new line (handled here: the field's own newline
                        // would look like a keyboard's Enter to update()).
                        if (e.key == Key.Enter || e.key == Key.NumPadEnter) {
                            if (e.type == KeyEventType.KeyDown) { if (e.isShiftPressed) newline() else send() }
                            true
                        } else false
                    },
                    maxLines = 8,
                    textStyle = Term.body.copy(color = TermColors.text), cursorBrush = SolidColor(TermColors.accent),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { send() }),
                    decorationBox = { inner ->
                        Box {
                            if (value.text.isEmpty()) Text(if (dictation.listening) "Listening…" else "Message", style = Term.body,
                                color = TermColors.faint, maxLines = 1)
                            inner()
                        }
                    })
                if (dictation.available) MicKey(dictation.listening, dictation::toggle)
            }
            SendKey(canSend, busy = sending || uploading, label = if (uploading) "Waiting for uploads" else "Send",
                onNewline = ::newline,
                onEmpty = if (typing && value.text.isBlank() && files.isEmpty()) ({ keyboard?.hide(); focusManager.clearFocus() }) else null,
                onSend = ::send)
        }
    }
}

/** 1.9.2: a PC chat whose tab on the PC couldn't be matched (`attach: read_only`): nothing can be typed into it. */
internal const val PC_TAB_NOT_MATCHED = "Read-only: this chat can't be matched to its tab on the PC"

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

/** The composer's mic: [available] = a speech recognizer activity resolves; [listening] while it is up. */
@androidx.compose.runtime.Stable
internal class CBoxDictation(val available: Boolean) {
    var listening by mutableStateOf(false)
    /** Opens the recognizer (set by [rememberCBoxDictation] on every composition). */
    internal var start: () -> Unit = {}
    /** "Dictate" opens the recognizer; "Stop dictation" (while it is up) just stops waiting on it. */
    fun toggle() { if (listening) listening = false else start() }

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
    val available = remember(context) { CBoxDictation.available(context) }
    val dictation = remember(key, available) { CBoxDictation(available) }
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        dictation.listening = false
        val heard = r.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (r.resultCode == android.app.Activity.RESULT_OK && !heard.isNullOrBlank()) onHeard(heard)
    }
    dictation.start = {
        try {
            dictation.listening = true
            launcher.launch(CBoxDictation.intent())
        } catch (_: android.content.ActivityNotFoundException) {
            dictation.listening = false
        }
    }
    return dictation
}

/** reference app `mic` / `stop.fill` in the field's right end: 36 × 44, muted, accent while listening. */
@Composable
private fun MicKey(listening: Boolean, onClick: () -> Unit) {
    val tint = if (listening) TermColors.accent else TermColors.dim
    Box(Modifier.size(width = 36.dp, height = 44.dp)
        .semantics { contentDescription = if (listening) "Stop dictation" else "Dictate" }
        .clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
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

/** Paperclip in a 42 dp circle. With [onMedia] it opens the reference app's menu (Photos & videos / Files); else it picks files. */
@Composable
private fun AttachKey(onFiles: () -> Unit, onMedia: (() -> Unit)?) {
    var open by remember { mutableStateOf(false) }
    Box {
        CBoxRoundKey(CBoxIcon.Attach, "Attach", tint = TermColors.text.copy(alpha = 0.85f), fill = TermColors.raised,
            diameter = CONTROL) { if (onMedia != null) open = true else onFiles() }
        if (onMedia != null) DropdownMenu(open, onDismissRequest = { open = false }, containerColor = TermColors.raised) {
            DropdownMenuItem(text = { Text("Photos & videos", style = Term.body, color = TermColors.text) },
                onClick = { open = false; onMedia() })
            DropdownMenuItem(text = { Text("Files", style = Term.body, color = TermColors.text) },
                onClick = { open = false; onFiles() })
        }
    }
}

/** the reference app's send circle: accent when it can send, a spinner while sending or uploading; long-press = new line (user). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SendKey(enabled: Boolean, busy: Boolean, label: String, onNewline: () -> Unit, onEmpty: (() -> Unit)? = null,
                    onSend: () -> Unit) {
    Box(Modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp)
        .semantics { contentDescription = label; if (!enabled) disabled() }
        .combinedClickable(role = Role.Button, onLongClickLabel = "New line", onLongClick = onNewline,
            // 1.8.1: the arrow on an empty, focused draft puts the keyboard away (the real send gates stay as they were).
            onClick = { if (enabled) onSend() else onEmpty?.invoke() }),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(CONTROL).background(if (enabled) TermColors.accent else TermColors.raisedHigh, CircleShape),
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

internal fun composerCanSend(text: String, files: List<CBoxDraftFile>, block: String?) =
    block == null && files.none { it.uploading || it.error != null } && (text.isNotBlank() || files.any { it.ready })

/**
 * An attached file above the composer (reference app `CBoxDraftChip`): icon (a warning when it failed), name, a thin meter while
 * uploading, "<why> · tap to retry" when it failed (with [onRetry]), × to drop it.
 */
@Composable
private fun FileChip(f: CBoxDraftFile, onRetry: (() -> Unit)?, onRemove: () -> Unit) {
    val failedRetry = f.error != null && onRetry != null
    Row(Modifier.height(44.dp).background(TermColors.raisedHigh, RoundedCornerShape(10.dp))
        .then(if (failedRetry) Modifier.clickable(onClickLabel = "Retry the upload") { onRetry() } else Modifier)
        .padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (f.error != null) Text("⚠", style = Term.small, color = Term.waiting)
        else CBoxGlyph(CBoxIcon.File, TermColors.dim, CBoxIconSize.inline)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.widthIn(max = 150.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(f.name, style = Term.small, color = TermColors.text, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            when {
                f.error != null -> Text(if (failedRetry) "${f.error} · tap to retry" else f.error, style = Term.tiny,
                    color = Term.waiting, maxLines = 1, overflow = TextOverflow.Ellipsis)
                f.uploading -> LinearProgressIndicator(Modifier.width(80.dp).height(2.dp), color = TermColors.accent,
                    trackColor = TermColors.rule)
            }
        }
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
        .background(if (enabled) fill else TermColors.raisedHigh, RoundedCornerShape(12.dp))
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
