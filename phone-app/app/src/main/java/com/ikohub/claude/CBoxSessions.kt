package com.ikohub.claude

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

// ---- 1.9.0 sessions: one button in the top row → a full-screen list, Phone sessions / Computer sessions ----
// feedback: "Top of the box: one button with the current chat's name + state dot → full screen split: Phone sessions /
// Computer sessions, + New chat." Running chats only (History stays in ⋮). Replaced 1.8.x's scrolling chip strip.

internal const val CBOX_SESSION_BUTTON = "cbox-session-button"
internal const val CBOX_SESSION_ROW = "cbox-session-row"
internal const val SESSIONS_TITLE = "Chats"
internal const val PHONE_SESSIONS = "Phone sessions"
internal const val COMPUTER_SESSIONS = "Computer sessions"
internal const val NO_PHONE_SESSIONS = "No chats started from the phone"
internal const val NO_COMPUTER_SESSIONS = "No Claude chats running on the PC"
internal const val NEW_CHAT = "New chat"
/** A computer session whose PC tab couldn't be matched (wire `attach: "read_only"`). */
internal const val CANT_REACH_PC_TAB = "Can't reach this tab on the PC"
/** The open computer chat ended on the PC: its transcript stays, the composer is off. */
internal const val CHAT_ENDED_ON_PC = "This chat ended on the PC"

/** A row's age since its last activity, short: "now", "45s", "12m", "3h", "2d". Empty when there is no time. */
internal fun sessionAge(then: Double, now: Double): String {
    if (then <= 0) return ""
    val s = (now - then).coerceAtLeast(0.0).toLong()
    return when {
        s < 5 -> "now"
        s < 60 -> "${s}s"
        s < 3_600 -> "${s / 60}m"
        s < 86_400 -> "${s / 3_600}h"
        else -> "${s / 86_400}d"
    }
}

/** A row's folder: home folded ("~\proj"), the head clipped so the end that tells folders apart stays. */
internal fun sessionRowCwd(cwd: String): String = if (cwd.isBlank()) "" else headClip(shortCwd(cwd), 32)

/** A row's folder line: a computer row shows only the cwd's last folder name, a phone row the clipped path. */
internal fun sessionRowFolder(s: CBoxSession): String =
    if (!s.isComputer) sessionRowCwd(s.cwd) else s.cwd.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')

/** What a phone row's long-press offers (reference app tab menu, minus the raw screen / Show on PC the top row already has). */
internal class SessionRowActions(
    val onRename: (CBoxSession) -> Unit,
    val onClose: (CBoxSession) -> Unit,
    val onResume: (CBoxSession) -> Unit,
    val onEnd: (CBoxSession) -> Unit,
)

/**
 * The top row's session button: `[● fix grades 2 ▾]`, a 32 dp accent capsule in a 44 dp touch target. The dot is
 * [chipDot] (saturated fill + accent ring), the number is the running sub-agents. Tap = the sessions screen. A tick
 * when the open chat changes (not on first draw), like the 1.8 strip.
 */
@Composable
internal fun SessionButton(s: CBoxSession?, title: String?, agents: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val accent = TermColors.accent
    val haptics = LocalHapticFeedback.current
    var lastId by remember { mutableStateOf(s?.id) }
    LaunchedEffect(s?.id) {
        if (lastId != null && s?.id != null && lastId != s.id) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        lastId = s?.id
    }
    Row(modifier.heightIn(min = 44.dp).testTag(CBOX_SESSION_BUTTON)
        // TalkBack: "fix grades, working, Chats, button".
        .semantics(mergeDescendants = true) { if (s != null) stateDescription = stateWord(s.state) }
        .clickable(role = Role.Button, onClickLabel = SESSIONS_TITLE, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.height(32.dp)
            .background(accent.copy(alpha = 0.16f), CircleShape)
            .border(1.dp, accent.copy(alpha = 0.38f), CircleShape)
            .padding(start = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (s != null) {
                StateDot(s.state, ring = accent)
                Spacer(Modifier.width(7.dp))
                if (s.isComputer) {
                    Text("PC", style = Term.tiny.copy(fontWeight = FontWeight.SemiBold), color = accent.copy(alpha = 0.8f))
                    Spacer(Modifier.width(5.dp))
                }
            }
            Text(title ?: SESSIONS_TITLE, style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = accent,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (agents > 0) {
                Spacer(Modifier.width(7.dp))
                Text("$agents", style = Term.tiny.copy(fontWeight = FontWeight.SemiBold), color = accent)
            }
            Spacer(Modifier.width(4.dp))
            CBoxGlyph(CBoxIcon.ChevronDown, accent, CBoxIconSize.inline, Modifier.clearAndSetSemantics {})
        }
    }
}

@Composable
private fun StateDot(state: CBoxState, ring: Color) {
    val (fill, _) = chipDot(state, false, ring, ring, TermColors.dim, TermColors.faint)
    Box(Modifier.size(10.dp).background(ring, CircleShape).padding(1.5.dp).background(fill, CircleShape).clearAndSetSemantics {})
}

/**
 * Full-screen sessions list: header (× Close · "Chats"), **Phone sessions** (started from the phone) and **Computer
 * sessions** (Claude chats already running on the PC), each row `dot · name · folder · age · [needs you]`; tap opens
 * that chat and closes the screen, long-press on a phone row = Rename / Close / Resume / End session. Bottom: + New chat.
 * Back closes it. [titles] are the distinct names (session id → name) the top row uses too.
 */
@Composable
internal fun SessionsScreen(
    phone: List<CBoxSession>,
    computer: List<CBoxSession>,
    titles: Map<String, String>,
    currentId: String?,
    now: Double,
    busy: (String) -> Boolean,
    agents: (CBoxSession) -> Int,
    actions: SessionRowActions,
    onOpen: (CBoxSession) -> Unit,
    onNew: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** 1.9.2: the row's machine ("Your PC" / "laptop"), null = no tag (laptop unused: the old look). */
    machineTag: (CBoxSession) -> String? = { null },
    /** fix1: machines that can't be reached ([CBoxRouter.offline]); their sections get a muted note, their rows dim. */
    offline: List<CBoxMachine> = emptyList(),
    rowMachine: (CBoxSession) -> CBoxMachine = { CBoxMachine.Pc },
) {
    BackHandler(onBack = onBack)
    // Covers the chat so nothing under the screen reacts: a pointerInput over the whole screen makes it the hit
    // sibling, so the chat below gets no touches. It must NOT consume (1.9.1, the user: "top buttons X doesnt work most of
    // the time"): consuming on the Main pass runs after the children, and a clickable cancels its tap when it sees a
    // move consumed on the Final pass, so any finger wobble between down and up killed the X and the rows.
    Column(modifier.fillMaxSize().background(TermColors.bg).pointerInput(Unit) {
        awaitPointerEventScope { while (true) awaitPointerEvent() }
    }) {
        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp)) {
            Box(Modifier.align(Alignment.CenterStart)) {
                CBoxRoundKey(CBoxIcon.Close, "Close", TermColors.text, fill = Color.Transparent, iconSize = CBoxIconSize.key,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp), onClick = onBack)
            }
            Text(SESSIONS_TITLE, style = Term.strong, color = TermColors.text, textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center).semantics { heading() })
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Section(PHONE_SESSIONS, phone.size)
            offline.forEach { OfflineNote(it) }
            Group(phone, empty = NO_PHONE_SESSIONS) { s ->
                SessionRow(s, titles[s.id] ?: s.displayTitle, s.id == currentId, now, agents(s), busy(s.id), actions, machineTag(s),
                    stale = rowMachine(s) in offline) { onOpen(s) }
            }
            Spacer(Modifier.height(10.dp))
            Section(COMPUTER_SESSIONS, computer.size)
            // Computer sessions are always the PC's.
            if (CBoxMachine.Pc in offline) OfflineNote(CBoxMachine.Pc)
            Group(computer, empty = NO_COMPUTER_SESSIONS) { s ->
                SessionRow(s, titles[s.id] ?: s.displayTitle, s.id == currentId, now, agents(s), busy(s.id), null,
                    stale = CBoxMachine.Pc in offline) { onOpen(s) }
            }
        }
        Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).background(TermColors.accent, RoundedCornerShape(50))
                .clickable(role = Role.Button, onClick = onNew).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                CBoxGlyph(CBoxIcon.Plus, TermColors.bg, CBoxIconSize.key, Modifier.clearAndSetSemantics {})
                Spacer(Modifier.width(8.dp))
                Text(NEW_CHAT, style = Term.strong, color = TermColors.bg)
            }
        }
    }
}

/** `● the user's PC offline` in the muted colours, under a section's header (fix1). */
@Composable
private fun OfflineNote(m: CBoxMachine) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).background(TermColors.faint, CircleShape))
        Spacer(Modifier.width(6.dp))
        Text(cboxOfflineNote(m), style = Term.tiny, color = TermColors.dim, maxLines = 1)
    }
}

@Composable
private fun Section(title: String, count: Int) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp, bottom = 2.dp).semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = TermColors.dim)
        if (count > 0) {
            Spacer(Modifier.width(6.dp))
            Text("$count", style = Term.tiny, color = TermColors.faint)
        }
    }
}

/** A rounded group of rows (History's look), or its empty line. */
@Composable
private fun Group(sessions: List<CBoxSession>, empty: String, row: @Composable (CBoxSession) -> Unit) {
    if (sessions.isEmpty()) {
        Box(Modifier.fillMaxWidth().background(TermColors.raisedHigh, RoundedCornerShape(18.dp)).padding(horizontal = 16.dp, vertical = 16.dp)) {
            Text(empty, style = Term.body, color = TermColors.dim)
        }
        return
    }
    Column(Modifier.fillMaxWidth().background(TermColors.raisedHigh, RoundedCornerShape(18.dp)).padding(horizontal = 14.dp, vertical = 2.dp)) {
        sessions.forEachIndexed { i, s ->
            // key(s.id): the list re-sorts live, so per-row state (the long-press menu) must follow the chat, not the slot.
            key(s.id) {
                if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(TermColors.text.copy(alpha = 0.07f)))
                row(s)
            }
        }
    }
}

/** `● name            3m` / `~\proj   [needs you]`. [actions] null = no long-press (computer sessions). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SessionRow(s: CBoxSession, title: String, current: Boolean, now: Double, agents: Int, busy: Boolean,
                       actions: SessionRowActions?, machine: String? = null, stale: Boolean = false, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    // fix1: a row of an unreachable machine is its last known copy: dimmed (still tappable, the chat shows offline).
    Box(if (stale) Modifier.alpha(0.5f) else Modifier) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag(CBOX_SESSION_ROW)
            .semantics(mergeDescendants = true) { selected = current; stateDescription = stateWord(s.state) }
            .combinedClickable(role = Role.Button, onClickLabel = "Opens this chat", onClick = onClick,
                onLongClickLabel = actions?.let { "Rename or end" }, onLongClick = actions?.let { { menu = true } })
            .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StateDot(s.state, ring = TermColors.raisedHigh)
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, style = Term.body.copy(fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium),
                        color = if (current) TermColors.accent else TermColors.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false))
                    if (agents > 0) {
                        Spacer(Modifier.width(6.dp))
                        Text("$agents", style = Term.tiny.copy(fontWeight = FontWeight.SemiBold), color = TermColors.accent)
                    }
                }
                val cwd = sessionRowFolder(s)
                if (machine != null) CBoxMachineTagLine(machine, cwd)
                else if (cwd.isNotEmpty()) Text(cwd, style = Term.small, color = TermColors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val age = sessionAge(s.lastActive, now)
                if (age.isNotEmpty()) Text(age, style = Term.tiny, color = TermColors.faint)
                if (s.state == CBoxState.Waiting) NeedsYou()
                else if (s.attachReadOnly) Text("read-only", style = Term.tiny, color = TermColors.faint)
            }
        }
        if (actions != null) DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = TermColors.raised) {
            RowMenuItem("Rename") { menu = false; actions.onRename(s) }
            if (cboxCanClose(s)) RowMenuItem(if (s.state == CBoxState.Closing) "Close again" else "Close", enabled = !busy) { menu = false; actions.onClose(s) }
            if (cboxCanResume(s)) RowMenuItem("Resume", enabled = !busy) { menu = false; actions.onResume(s) }
            RowMenuItem("End session", color = Term.failed) { menu = false; actions.onEnd(s) }
        }
    }
}

@Composable
private fun NeedsYou() {
    Box(Modifier.background(Term.waiting.copy(alpha = 0.16f), CircleShape).padding(horizontal = 8.dp, vertical = 2.dp)) {
        Text(stateWord(CBoxState.Waiting), style = Term.tiny.copy(fontWeight = FontWeight.SemiBold), color = Term.waiting)
    }
}

@Composable
private fun RowMenuItem(label: String, enabled: Boolean = true, color: Color = Color.Unspecified, onClick: () -> Unit) {
    DropdownMenuItem(text = {
        Text(label, style = Term.body, color = if (!enabled) TermColors.faint else if (color != Color.Unspecified) color else TermColors.text)
    }, enabled = enabled, onClick = onClick, modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 160.dp))
}

/** Where the composer would be, for a computer session whose PC tab couldn't be matched: readable, can't type. */
@Composable
internal fun CBoxPcReadOnlyBar(text: String = CANT_REACH_PC_TAB) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Box(Modifier.fillMaxWidth().heightIn(min = 44.dp).background(TermColors.raised, RoundedCornerShape(50)),
            contentAlignment = Alignment.Center) {
            Text(text, style = Term.body, color = TermColors.dim)
        }
    }
}
