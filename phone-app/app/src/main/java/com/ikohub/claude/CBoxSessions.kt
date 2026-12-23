package com.ikohub.claude

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ikohub.ui.SwipeAction
import com.ikohub.ui.kit.Glyph
import com.ikohub.ui.kit.Glyphs
import com.ikohub.ui.kit.HubButton
import com.ikohub.ui.kit.HubEmpty
import com.ikohub.ui.kit.HubSection
import com.ikohub.ui.kit.HubTile
import com.ikohub.ui.kit.HubTone
import com.ikohub.ui.kit.HubType
import com.ikohub.ui.kit.RowPlace
import com.ikohub.ui.kit.hubItem

// ---- The tab's home: every running chat, what needs the user first. ----
// guest (1.9.0): "Top of the box: one button with the current chat's name + state dot → full screen split: Phone sessions /
// Computer sessions, + New chat." Running chats only (History stays in ⋮). 12-21 overhaul: the split became one list by
// what each chat is doing; where a chat was started (phone or PC) is its row's icon.

internal const val CBOX_SESSION_BUTTON = "cbox-session-button"
internal const val CBOX_SESSION_ROW = "cbox-session-row"
internal const val CBOX_CHATS = "cbox-chats"
internal const val SESSIONS_TITLE = "Chats"
internal const val NEW_CHAT = "New chat"
/** 12-03: what shows behind a phone chat's row as it is swiped right to left, and the undo bar after. */
internal const val END_SWIPE = "End"
internal const val CHAT_ENDED = "Chat ended"

/**
 * 12-03: the undo bar's words for an ended chat. The "End this chat?" sheet and its two warnings are gone, so the bar
 * says what the End cost: "Ended while working" (the reply in progress stops), "Ended while it asked you", and
 * "· 2 queued dropped" for messages that hadn't reached Claude yet; else plain [CHAT_ENDED].
 */
internal fun chatEndedMessage(phase: CBoxPhase, queued: Int): String {
    val head = when {
        phase == CBoxPhase.Working -> "Ended while working"
        phase == CBoxPhase.Waiting -> "Ended while it asked you"
        queued > 0 -> "Ended"
        else -> return CHAT_ENDED
    }
    return if (queued > 0) "$head · $queued queued dropped" else head
}
/** A computer session whose PC tab couldn't be matched (wire `attach: "read_only"`). */
internal const val CANT_REACH_PC_TAB = "Can't reach this tab on the PC"
/** The open computer chat ended on the PC: its transcript stays, the composer is off. */
internal const val CHAT_ENDED_ON_PC = "This chat ended on the PC"

/**
 * A row's age since its last message, short: "now", "12m", "3h", "2d". Empty when there is no time. Under a minute
 * reads "now": the rows re-read the clock only every 30 s when nothing works, so a seconds count stood still ("12s"
 * for half a minute).
 */
internal fun sessionAge(then: Double, now: Double): String {
    if (then <= 0) return ""
    val s = (now - then).coerceAtLeast(0.0).toLong()
    return when {
        s < 60 -> "now"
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

/**
 * R2 2.1: a row's second line says what the chat is doing: the spinner without its glyph ("Running ./gradlew test ·
 * 1m 12s"), what it asks ("Allow Bash: git push?"), "Starting Claude…"; null = idle / stopped (the folder shows).
 * PC chats send no spinner today, so they read "Working" until pc-agent's live status lands.
 */
internal fun sessionRowLine(s: CBoxSession, serverNow: Double? = null): String? {
    // R3: a hook-driven `live` says it for phone and PC chats alike: "Running cargo test · 1m 12s", "Thinking · 12s",
    // the question Claude asks, "Idle · 1 agent running".
    if (s.hooksLive != null && s.state != CBoxState.Closing) {
        val phase = cboxPhase(s)
        if (phase == CBoxPhase.Waiting) return liveWaitReason(s)
        val st = liveStatus(s) ?: return null
        val clock = if (phase == CBoxPhase.Working) st.since?.let { since -> serverNow?.let { stripClock(it - since) } } else null
        return listOfNotNull(st.label, clock).joinToString(" · ")
    }
    return sessionRowLineOld(s)
}

private fun sessionRowLineOld(s: CBoxSession): String? = when (s.state) {
    CBoxState.Starting -> "Starting Claude…"
    CBoxState.Working -> parseSpinner(s.activity)?.let { listOfNotNull(it.label, it.elapsed).joinToString(" · ") } ?: "Working"
    CBoxState.Waiting -> s.prompt?.let { needsReason(it) } ?: "Waiting for an answer"
    CBoxState.Closing -> "Stopping…"
    else -> null
}

/** "1 agent", "3 agents" (it was a bare peach number that read as an unread badge). */
internal fun agentsWords(n: Int) = if (n == 1) "1 agent" else "$n agents"

/**
 * Where a chat stands in the list: what needs the user, the ones he is still in, the ones he left. 12-22 (the user): by the prompt
 * cache, not by running / idle: a chat that just answered is still being worked on, and its row's icon already says
 * whether Claude runs.
 */
internal enum class ChatGroup(val title: String) { Needs("Needs you"), Warm("Warm cache"), Cold("Cold cache") }

internal fun chatGroup(s: CBoxSession, warm: Boolean): ChatGroup = when {
    cboxPhase(s) == CBoxPhase.Waiting -> ChatGroup.Needs
    warm -> ChatGroup.Warm
    else -> ChatGroup.Cold
}

/** Claude works in this chat, or its agents do. */
internal fun chatRuns(s: CBoxSession): Boolean = cboxPhase(s).let { it != CBoxPhase.Waiting && (it.busy || cboxInBackground(s)) }

/** How long the PC keeps a chat's prompt cache when its status line doesn't say (Claude Code: 1 h in a main chat). */
internal const val CACHE_TTL_S = 3_600.0

/**
 * The chat's prompt cache is warm at [now] (PC clock). A working chat keeps it warm. Else the status line's expiry
 * ([diag]) says; while that reading is older than the chat's last message (it is polled), or there is none, the message
 * counts too, so a chat that just answered never drops to the cold ones for a moment.
 */
internal fun chatWarm(s: CBoxSession, diag: CBoxDiag?, now: Double): Boolean {
    if (cboxPhase(s).busy) return true
    val last = s.lastMessageAt
    val byMessage = if (last > 0) last + (diag?.cacheTtl ?: CACHE_TTL_S) else 0.0
    val read = diag?.cacheExpires ?: return byMessage > now
    return (if ((diag.at ?: 0.0) >= last) read else maxOf(read, byMessage)) > now
}

/** The line under the tab's name: "2 running · 1 needs you", "3 chats, none running", null without chats. */
internal fun chatsSubtitle(sessions: List<CBoxSession>): String? {
    if (sessions.isEmpty()) return null
    val busy = sessions.count(::chatRuns)
    val needs = sessions.count { cboxPhase(it) == CBoxPhase.Waiting }
    if (busy + needs == 0) return if (sessions.size == 1) "1 chat, not running" else "${sessions.size} chats, none running"
    return listOfNotNull("$busy running".takeIf { busy > 0 }, (if (needs == 1) "1 needs you" else "$needs need you").takeIf { needs > 0 })
        .joinToString(" · ")
}

/** What a row's long-press offers (reference app tab menu, minus the raw screen / Show on PC the top row already has). */
internal class SessionRowActions(
    val onRename: (CBoxSession) -> Unit,
    val onClose: (CBoxSession) -> Unit,
    val onResume: (CBoxSession) -> Unit,
    val onEnd: (CBoxSession) -> Unit,
)

/**
 * The open chat's name at the top: `‹ fix grades 2` over a quiet line that says where it runs. The whole of it goes back to
 * the list of chats. A tick when the open chat changes (not on first draw).
 */
@Composable
internal fun SessionButton(s: CBoxSession, title: String, onClick: () -> Unit, modifier: Modifier = Modifier, offline: Boolean = false,
                           machine: String? = null) {
    val haptics = LocalHapticFeedback.current
    var lastId by remember { mutableStateOf(s.id) }
    LaunchedEffect(s.id) {
        if (lastId != s.id) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        lastId = s.id
    }
    Row(modifier.fillMaxWidth().heightIn(min = 52.dp).clip(CBoxShape.well).testTag(CBOX_SESSION_BUTTON)
        // TalkBack: "fix grades, working, Chats, button".
        .semantics(mergeDescendants = true) { stateDescription = stateWord(cboxPhase(s).asState) }
        .clickable(role = Role.Button, onClickLabel = SESSIONS_TITLE, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(44.dp, 48.dp), contentAlignment = Alignment.Center) { Glyph(Glyphs.ChevronLeft, TermColors.text, 24.dp) }
        Column(Modifier.weight(1f)) {
            // A PC chat keeps its kitty tab's colour, as the PC's top bar shows it.
            Text(title, style = Term.title17, color = cboxTabColor(s) ?: TermColors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Glyph(if (s.isComputer) Glyphs.Monitor else Glyphs.Phone, TermColors.dim, 13.dp)
                Spacer(Modifier.width(5.dp))
                // R1 1.4: a dropped link says so here, so nothing below reads as live news.
                if (offline) Text("offline", Modifier.padding(end = 5.dp), style = Term.label, color = Term.waiting, maxLines = 1, softWrap = false)
                Text(listOfNotNull(if (s.isComputer) "PC chat" else null, machine, sessionRowFolder(s).ifEmpty { null }).joinToString(" · "),
                    style = Term.label, color = TermColors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/**
 * Every running chat in one list: what needs the user, then warm and cold prompt cache ([warm]). A row moves to its new group
 * as that changes, but never while a finger is on the list (12-03: a row must not jump away under a swipe). Tap opens the chat,
 * a swipe or a long-press ends it. [header] is the tab's header with its menu, [notices] what is wrong right now.
 * [current] = the chat behind the list, null when none is open (then Back leaves the tab as usual).
 */
@Composable
internal fun SessionsScreen(
    sessions: List<CBoxSession>,
    titles: Map<String, String>,
    currentId: String?,
    now: () -> Double,
    busy: (String) -> Boolean,
    agents: (CBoxSession) -> Int,
    actions: SessionRowActions,
    onOpen: (CBoxSession) -> Unit,
    onNew: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit = {},
    notices: @Composable () -> Unit = {},
    /** 1.9.2: the row's machine ("the user's PC" / "laptop"), null = no tag (laptop unused: the old look). */
    machineTag: (CBoxSession) -> String? = { null },
    /** fix1: machines that can't be reached ([CBoxRouter.offline]): a muted note on top, their rows dim. */
    offline: List<CBoxMachine> = emptyList(),
    rowMachine: (CBoxSession) -> CBoxMachine = { CBoxMachine.Pc },
    /** 1.10.1: the account's weekly usage (null = none / older pc-agent); [usageNow] = the PC's clock. */
    usage: CBoxUsageAccount? = null,
    usageNow: () -> Double = now,
    onUsage: () -> Unit = {},
    warm: (CBoxSession) -> Boolean = { chatWarm(it, null, now()) },
) {
    BackHandler(enabled = currentId != null, onBack = onBack)
    var touching by remember { mutableStateOf(false) }
    val live = sessions.associate { it.id to chatGroup(it, warm(it)) }
    val shown = remember { arrayOf(live) }
    if (!touching) shown[0] = live
    val groups = ChatGroup.entries.map { g -> g to sessions.filter { (shown[0][it.id] ?: live[it.id]) == g } }.filter { it.second.isNotEmpty() }
    // Covers the chat so nothing under the screen reacts: a pointerInput over the whole screen makes it the hit
    // sibling, so the chat below gets no touches. It must NOT consume (1.9.1, the user: "top buttons X doesnt work most of
    // the time"): consuming on the Main pass runs after the children, and a clickable cancels its tap when it sees a
    // move consumed on the Final pass, so any finger wobble between down and up killed the keys and the rows.
    Column(modifier.fillMaxSize().testTag(CBOX_CHATS).background(TermColors.bg).pointerInput(Unit) {
        awaitEachGesture {
            do {
                val e = awaitPointerEvent(PointerEventPass.Initial)
                touching = e.changes.any { it.pressed }
            } while (touching)
        }
    }) {
        header()
        notices()
        LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp)) {
            // Account-wide numbers live with the chats: one quiet line, one tap to the usage sheet.
            usage?.takeIf { it.sevenDay != null }?.let { u ->
                item("usage", "usage") { CBoxUsageLine(u, usageNow, hubItem(), onClick = onUsage) }
            }
            offline.forEach { m -> item("offline:$m", "offline") { OfflineNote(m, hubItem()) } }
            if (sessions.isEmpty()) item("empty", "empty") { HubEmpty(Glyphs.Message, NO_TABS_TITLE, hubItem(), NO_TABS_DETAIL) }
            groups.forEach { (g, list) ->
                item("group:$g", "header") { HubSection(g.title, hubItem(Modifier.padding(top = 12.dp)), count = list.size) }
                itemsIndexed(list, key = { _, s -> s.id }, contentType = { _, _ -> "chat" }) { i, s ->
                    SessionRow(s, titles[s.id] ?: s.displayTitle, s.id == currentId, now, agents(s), busy(s.id), actions.takeIf { cboxCanEnd(s) },
                        RowPlace.of(i, list.size), hubItem(), machineTag(s), stale = rowMachine(s) in offline) { onOpen(s) }
                }
            }
        }
        HubButton(NEW_CHAT, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), icon = Glyphs.Plus, onClick = onNew)
    }
}

/** `laptop offline` in the muted colours: the rows of that machine below are its last known copy (fix1). */
@Composable
private fun OfflineNote(m: CBoxMachine, modifier: Modifier) {
    Row(modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(Glyphs.WifiOff, TermColors.dim, 14.dp)
        Spacer(Modifier.width(7.dp))
        Text(cboxOfflineNote(m), style = Term.label, color = TermColors.dim, maxLines = 1)
    }
}

/**
 * One chat: where it was started (phone or PC) as the tile, its state in the tile's colour and dot, its name, the live
 * line or the folder, its age. [actions] null = no long-press and no swipe (a PC chat the PC can't close). [now] is read
 * only by the texts that show it, so a tick never recomposes the row.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SessionRow(s: CBoxSession, title: String, current: Boolean, now: () -> Double, agents: Int, busy: Boolean,
                       actions: SessionRowActions?, place: RowPlace, modifier: Modifier, machine: String? = null, stale: Boolean = false,
                       onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    // R3: the hook-driven phase (live) when the PC sends one, else the state, for the tile, the line and the words.
    val phase = cboxPhase(s)
    val state = phase.asState
    val shape = RoundedCornerShape(place.top, place.top, place.bottom, place.bottom)
    val rule = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
    val hair = place == RowPlace.Middle || place == RowPlace.Last
    // fix1: a row of an unreachable machine is its last known copy: dimmed (still tappable, the chat shows offline).
    Box(modifier.then(if (stale) Modifier.alpha(0.5f) else Modifier)) {
        // 12-03: a chat ends with one swipe right to left (the long-press menu's End chat does the same), then
        // "Chat ended · Undo"; the PC's End waits for the undo window. 1.23.0: a PC chat too, when the PC can close its tab.
        SwipeAction(END_SWIPE, color = Term.failed, onColor = TermColors.bg, shape = shape, surface = TermColors.raised,
            enabled = actions != null, onAct = { actions?.onEnd?.invoke(s) },
            icon = { CBoxGlyph(CBoxIcon.Close, TermColors.bg, CBoxIconSize.inline, Modifier.clearAndSetSemantics {}) }) {
        Row(Modifier.fillMaxWidth().clip(shape).background(TermColors.raised)
            .drawBehind { if (hair) drawLine(rule, Offset(64.dp.toPx(), 0f), Offset(size.width - 16.dp.toPx(), 0f), 1f) }
            .heightIn(min = 64.dp).testTag(CBOX_SESSION_ROW)
            .semantics(mergeDescendants = true) { selected = current; stateDescription = stateWord(state) }
            .combinedClickable(role = Role.Button, onClickLabel = "Opens this chat", onClick = onClick,
                onLongClickLabel = actions?.let { if (s.isComputer) "End" else "Rename or end" }, onLongClick = actions?.let { { menu = true } })
            .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            OriginTile(s, phase, stale)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // A stopped chat is the least urgent row: dim, never the accent of the open one.
                    val stopped = s.state == CBoxState.Stopped || s.state == CBoxState.Closing
                    Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
                        color = when { stopped -> TermColors.dim; else -> cboxTabColor(s) ?: if (current) TermColors.accent else TermColors.text },
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (s.attachReadOnly) {
                        Spacer(Modifier.width(6.dp))
                        CBoxGlyph(CBoxIcon.Lock, TermColors.dim, CBoxIconSize.inline, Modifier.semantics { contentDescription = "read-only" })
                    }
                    // Not twice: an idle chat's line already says "Idle · 1 agent running".
                    if (agents > 0 && !(phase == CBoxPhase.Idle && liveAgents(s) > 0)) Text(" · " + agentsWords(agents), style = Term.label, color = TermColors.dim, maxLines = 1, softWrap = false)
                }
                RowLine(s, phase, machine)
            }
            Spacer(Modifier.width(8.dp))
            // A working chat's age is always "now": how long it has been at it says more.
            val since = if (phase == CBoxPhase.Working && s.hooksLive != null) liveStatus(s)?.since else null
            if (since != null && !stale) RowClock(since, now) else RowAge(s.lastMessageAt, now)
        }
        }
        if (actions != null) DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, shape = CBoxShape.well, containerColor = TermColors.raisedHigh) {
            if (!s.isComputer) {
                RowMenuItem("Rename") { menu = false; actions.onRename(s) }
                if (cboxCanClose(s)) RowMenuItem(if (s.state == CBoxState.Closing) "Close again" else "Close", enabled = !busy) { menu = false; actions.onClose(s) }
                if (cboxCanResume(s)) RowMenuItem("Resume", enabled = !busy) { menu = false; actions.onResume(s) }
            }
            RowMenuItem("End chat", color = Term.failed) { menu = false; actions.onEnd(s) }
        }
    }
}

@Composable
private fun RowClock(since: Double, now: () -> Double) = Text(stripClock(now() - since), style = HubType.meta, color = TermColors.dim)

/** The live line (its clock is on the row's right) or the folder. */
@Composable
private fun RowLine(s: CBoxSession, phase: CBoxPhase, machine: String?) {
    val line = sessionRowLine(s)
    val cwd = sessionRowFolder(s)
    if (line != null) Text(line, Modifier.padding(top = 1.dp), style = MaterialTheme.typography.bodySmall,
        color = if (phase == CBoxPhase.Waiting) Term.waiting else TermColors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
    else if (machine != null) CBoxMachineTagLine(machine, cwd)
    else if (cwd.isNotEmpty()) Text(cwd, Modifier.padding(top = 1.dp), style = MaterialTheme.typography.bodySmall, color = TermColors.dim,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun RowAge(then: Double, now: () -> Double) {
    val age = sessionAge(then, now())
    if (age.isNotEmpty()) Text(age, style = HubType.meta, color = TermColors.dim)
}

/** A phone or a monitor (where the chat was started); amber = it needs the user, green with a breathing dot = it runs. */
@Composable
private fun OriginTile(s: CBoxSession, phase: CBoxPhase, stale: Boolean) {
    val background = cboxInBackground(s)
    val tone = when {
        stale || s.state == CBoxState.Stopped || phase == CBoxPhase.Closing -> HubTone.Neutral
        phase == CBoxPhase.Waiting -> HubTone.Warn
        phase.busy || background -> HubTone.Good
        else -> HubTone.Neutral
    }
    Box(Modifier.size(36.dp).semantics { contentDescription = if (s.isComputer) "PC chat" else "Phone chat" }
        .then(if (s.state == CBoxState.Stopped) Modifier.alpha(0.55f) else Modifier)) {
        HubTile(if (s.isComputer) Glyphs.Monitor else Glyphs.Phone, tone)
        if (tone != HubTone.Neutral) Box(Modifier.align(Alignment.BottomEnd).offset(3.dp, 3.dp).size(13.dp).background(TermColors.raised, CircleShape),
            contentAlignment = Alignment.Center) {
            if (background) BackgroundDot(9.dp) else PulseDot(if (tone == HubTone.Warn) Term.waiting else Term.live, pulse = phase.busy, size = 9.dp)
        }
    }
}

@Composable
private fun RowMenuItem(label: String, enabled: Boolean = true, color: Color = Color.Unspecified, onClick: () -> Unit) {
    DropdownMenuItem(text = {
        Text(label, style = Term.body, color = if (!enabled) TermColors.faint else if (color != Color.Unspecified) color else TermColors.text)
    }, enabled = enabled, onClick = onClick, modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 160.dp))
}

/** Where the composer would be, for a chat the user can read but not type to. */
@Composable
internal fun CBoxPcReadOnlyBar(text: String = CANT_REACH_PC_TAB) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center) {
        Glyph(Glyphs.Lock, TermColors.dim, 15.dp)
        Spacer(Modifier.width(8.dp))
        Text(text, style = Term.body, color = TermColors.dim)
    }
}
