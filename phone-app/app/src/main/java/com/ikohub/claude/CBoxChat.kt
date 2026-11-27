package com.ikohub.claude

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ---- conversation (reference app CBoxConversation) ----

/** One row of the conversation list, in reference app order. */
private sealed interface ChatRow {
    val key: String
    data object Empty : ChatRow { override val key = "empty" }
    data object Older : ChatRow { override val key = "older" }
    /** [round]: the user's message that starts a new round (1.9.1): drawn with the spacing, rule and time above it. */
    data class Msg(val m: CBoxMessage, val round: Boolean = false) : ChatRow { override val key get() = "m:" + m.id }
    data class Tree(val turn: String, val nodes: List<CBoxNode>) : ChatRow { override val key get() = "t:$turn" }
    data class Orphans(val nodes: List<CBoxNode>) : ChatRow { override val key = "orphans" }
    data class Activity(val text: String) : ChatRow { override val key = "activity" }
}

/**
 * One Claude tab's chat, laid out like the reference app's CBoxConversation: empty text; "Load older messages"; per
 * message its row (the user's bubble with its delivery line, or Claude's reply), then the agents that turn launched; the
 * agents whose turn isn't on screen; Claude's spinner line while it works. A "Scroll to newest" arrow shows once the user
 * scrolled up. Under the list, docked above the composer: the prompt card while Claude waits on one.
 * [onTerminal] opens the raw screen (the card's "Raw screen"); [onTree] opens the tree sheet ("+K more").
 */
@Composable
internal fun Conversation(ui: ClaudeBoxUi, s: CBoxSession, now: Double, modifier: Modifier, model: ClaudeBoxModel,
                          onTerminal: () -> Unit, onTree: () -> Unit,
                          onEditFiles: (List<CBoxFile>) -> Unit = {}, foreground: Boolean = true, day: CBoxDay = rememberCBoxDay()) {
    val messages = ui.store.messages(s.id)
    val tree = ui.store.tree(s.id)
    val loaded = ui.store.isLoaded(s.id)
    val hasMore = ui.store.hasMore(s.id)
    val loadingOlder = "older:${s.id}" in ui.busy
    // A tab whose snapshot isn't complete (never opened, or invalidated by a reset/resync) fetches it when shown.
    LaunchedEffect(s.id, loaded) { if (!loaded) model.ensureLoaded(s.id) }
    val activity = s.activity?.takeIf { s.state == CBoxState.Working && it.isNotBlank() }
    val rows = remember(messages, tree, hasMore, activity) { chatRows(messages, tree, hasMore, activity) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val nearPx = with(LocalDensity.current) { 80.dp.toPx() }
    // reference app: "near the bottom" = within 80 pt of it; the arrow shows otherwise.
    val atBottom by remember {
        derivedStateOf {
            val info = list.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf true
            last.index >= info.totalItemsCount - 1 && last.offset + last.size - info.viewportEndOffset <= nearPx
        }
    }
    // Switching to this tab starts at the bottom.
    LaunchedEffect(s.id) { if (rows.isNotEmpty()) list.toBottom(rows.lastIndex) }
    // Paging older messages keeps the user's place: the message that was first stays at the top of the screen.
    var anchor by remember(s.id) { mutableStateOf<String?>(null) }
    // The first message when the page was asked for: unchanged once loading ends = nothing came (failed / empty page).
    var anchorFrom by remember(s.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(messages.firstOrNull()?.id) {
        val first = anchor ?: return@LaunchedEffect
        anchor = null
        val i = rows.indexOfFirst { it is ChatRow.Msg && it.m.id == first }
        if (i >= 0) list.scrollToItem(i)
    }
    // A page that failed (or brought nothing) must not leave the anchor armed: a later reset would jump to it.
    LaunchedEffect(loadingOlder) {
        if (!loadingOlder && anchor != null && messages.firstOrNull()?.id == anchorFrom) anchor = null
    }
    // Follow new content only while already (nearly) at the bottom, never yanking the user mid-read; their own message
    // scrolls into view once, when it becomes the last message (reference app `messages.last?.id`): a queued / failed copy that
    // stays last must not yank him down on every streamed chunk. The tolerance covers the rows the new content added.
    // The newest bubble's delivery line (Sending… → Queued + why → gone) changes its height, so it counts too.
    val newest = messages.lastOrNull()
    val lastSeen = remember(s.id) { arrayOf(newest?.id) }
    LaunchedEffect(CBoxStore.followKey(messages), activity != null, newest?.delivery, newest?.isLocal, newest?.hold, newest?.error) {
        val info = list.layoutInfo
        val near = info.visibleItemsInfo.lastOrNull()?.index?.let { it >= info.totalItemsCount - 3 } ?: true
        val mineArrived = newest?.isUser == true && newest.id != lastSeen[0]
        lastSeen[0] = newest?.id
        if (rows.isNotEmpty() && (near || mineArrived)) list.toBottom(rows.lastIndex)
    }
    // The docked card never takes more than 60 % of the chat's height (keyboard up, short screens): past that it
    // scrolls, so its options and "Raw screen" stay reachable.
    BoxWithConstraints(modifier) {
    val cardMax = maxHeight * 0.6f
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)) {
                items(rows, key = { it.key }) { row ->
                    when (row) {
                        ChatRow.Empty -> ChatEmpty(s, loaded)
                        ChatRow.Older -> LoadOlderRow(loadingOlder, enabled = loaded) {
                            anchor = messages.firstOrNull { !it.isLocal }?.id
                            anchorFrom = messages.firstOrNull()?.id
                            model.loadOlder(s.id)
                        }
                        is ChatRow.Msg -> {
                            val m = row.m
                            if (m.isUser) {
                                if (row.round) RoundBoundary(m.created, day)
                                UserTurn(m, retrying = m.clientId != null && m.clientId in ui.retrying,
                                    onRetry = { model.retry(s.id, m) },
                                    onEdit = { model.edit(s.id, m)?.let(onEditFiles) }, session = s)
                            } else {
                                AssistantTurn(m)
                            }
                        }
                        is ChatRow.Tree -> AgentTree(row.nodes, now, ui.store.skew, fold = true, onMore = onTree)
                        is ChatRow.Orphans -> AgentTree(row.nodes, now, ui.store.skew, fold = true, onMore = onTree)
                        is ChatRow.Activity -> ActivityLine(row.text)
                    }
                }
            }
            if (!atBottom) ScrollToNewest(Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)) {
                scope.launch { if (rows.isNotEmpty()) list.toBottom(rows.lastIndex) }
            }
        }
        val p = s.prompt
        // The last card drawn, so the exit animation slides the card out instead of an empty box.
        val lastCard = remember(s.id) { arrayOfNulls<CBoxPrompt>(1) }
        if (p != null) lastCard[0] = p
        // reference app: the card slides up from the bottom and fades in.
        // 1.9.0: every wait is a card, a prompt-less or unreadable one too ([ScreenCard]); never the raw screen.
        AnimatedVisibility(s.state == CBoxState.Waiting,
            enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
            val card = p ?: lastCard[0].takeIf { s.state != CBoxState.Waiting }
            // The choice carries the revision of this card as drawn (a newer prompt can't be answered by it).
            Box(Modifier.fillMaxWidth().heightIn(max = cardMax).verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
                val busy = chooseKey(s.id) in ui.busy
                // A PC chat the user can't write to (tab not matched, or the PC's computer_send switch is off): cards read-only.
                val cardsReadOnly = computerSendBlock(s, ui.store.computerSend) != null
                val note = promptNote(ui.promptNotes[s.id], card?.revision)
                if (card == null || card.options.isEmpty() || card.clipped)
                    ScreenCard(card, busy = busy, error = ui.cardErrors[s.id], note = note,
                        onKey = { model.screenKey(s.id, it, card?.revision) },
                        onChoose = { o -> card?.let { model.choose(s.id, it, o) } },
                        onRefresh = { model.refreshScreen(s.id) }, readOnly = cardsReadOnly,
                        active = foreground, onTerminal = onTerminal.takeUnless { s.isComputer })
                else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ui.cardErrors[s.id]?.let { Text(it, style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = Term.failed) }
                    PromptCard(card, busy = busy, note = note, onChoose = { model.choose(s.id, card, it) },
                        onTerminal = onTerminal.takeUnless { s.isComputer }, readOnly = cardsReadOnly)
                }
            }
        }
        // reference app bottom dock, after the card: the stopped bar (a stopped chat that isn't read-only).
        if (s.state == CBoxState.Stopped && !s.isReadOnly && !s.isComputer) {
            StoppedBar(busy = s.id in ui.busy) { model.resume(s.id) }
        }
    }
    }
}

/** reference app CBoxStoppedBar: `■ Stopped. Sending a message resumes it.   [Resume]` in a panel tile. */
@Composable
private fun StoppedBar(busy: Boolean, onResume: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp)
        .background(TermColors.raised, RoundedCornerShape(12.dp)).padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("■", style = Term.small, color = TermColors.faint)
        Spacer(Modifier.width(12.dp))
        Text("Stopped. Sending a message resumes it.", style = Term.small, color = TermColors.dim, maxLines = 2,
            modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.heightIn(min = 44.dp).clickable(enabled = !busy, role = Role.Button, onClick = onResume),
            contentAlignment = Alignment.Center) {
            Text("Resume", style = Term.small.copy(fontWeight = FontWeight.SemiBold),
                color = if (busy) TermColors.faint else TermColors.text,
                modifier = Modifier.background(TermColors.raisedHigh, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 8.dp))
        }
    }
}

/**
 * the reference app's note on a card reloaded after a stale pick ([ClaudeBoxUi.promptNotes]): shown only while the card is the
 * revision that was reloaded ([noted]), never on another session's card or a later prompt.
 */
internal fun promptNote(noted: Long?, revision: Long?): String? =
    if (noted != null && noted == revision) "Prompt changed — check it and pick again" else null

/** The very bottom (the reference app's bottom anchor): the end of the last row, even when that row (a long reply streaming in) is
 *  taller than the screen — scrolling to the row alone would show its top. Scrolling stops at the end by itself. */
private suspend fun LazyListState.toBottom(last: Int) {
    scrollToItem(last)
    scrollBy(1_000_000f)
}

/** The conversation's rows in reference app order (see [Conversation]). */
private fun chatRows(messages: List<CBoxMessage>, tree: List<CBoxNode>, hasMore: Boolean, activity: String?): List<ChatRow> =
    buildList {
        if (messages.isEmpty()) add(ChatRow.Empty)
        if (hasMore && messages.isNotEmpty()) add(ChatRow.Older)
        val groups = CBoxTreeLayout.groups(tree, messages.map { it.id }.toSet(), olderHidden = hasMore)
        val rounds = cboxRoundStarts(messages, hasMore)
        for (m in messages) {
            add(ChatRow.Msg(m, round = m.id in rounds))
            groups.byTurn[m.id]?.let { add(ChatRow.Tree(m.id, it)) }
        }
        if (groups.orphans.isNotEmpty()) add(ChatRow.Orphans(groups.orphans))
        activity?.let { add(ChatRow.Activity(it)) }
    }

/** No messages yet: a spinner while the snapshot loads, else what this tab is (reference app, "GUEST" → "PC"). */
@Composable
private fun ChatEmpty(s: CBoxSession, loaded: Boolean) {
    if (chatEmptySpinner(s, loaded)) {
        Box(Modifier.fillMaxWidth().padding(top = 60.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(22.dp), color = TermColors.dim, strokeWidth = 2.dp)
        }
        return
    }
    Column(Modifier.fillMaxWidth().padding(top = 40.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(chatEmptyTitle(s), style = Term.body.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold), color = TermColors.text)
        Text(chatEmptyDetail(s), style = Term.body, color = TermColors.dim)
    }
}

/**
 * 1.9.3 (the user: a new chat was "way too slow"): a chat that is still starting has nothing to load yet, so it says
 * "Claude is starting…" at once instead of a spinner for its first snapshot's round trip (the fetch still runs).
 */
internal fun chatEmptySpinner(s: CBoxSession, loaded: Boolean) = !loaded && s.state != CBoxState.Starting

internal fun chatEmptyTitle(s: CBoxSession) = if (s.state == CBoxState.Starting) "Claude is starting…" else "Nothing here yet"

internal fun chatEmptyDetail(s: CBoxSession) =
    if (s.isComputer) "Runs in ${shortCwd(s.cwd)} on the PC."
    else "Runs in ${shortCwd(s.cwd)} on the PC. Type below; ⋮ → Raw screen shows Claude's real screen."

/** Top of a long chat: pages in older messages (reference app CBoxLoadOlderRow). */
@Composable
private fun LoadOlderRow(loading: Boolean, enabled: Boolean, onLoad: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(enabled = enabled && !loading, role = Role.Button, onClick = onLoad),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        if (loading) CircularProgressIndicator(Modifier.size(14.dp), color = TermColors.dim, strokeWidth = 2.dp)
        else Text("↑", style = Term.small.copy(fontWeight = FontWeight.Bold), color = TermColors.dim)
        Spacer(Modifier.width(8.dp))
        Text(if (loading) "Loading…" else "Load older messages", style = Term.small.copy(fontWeight = FontWeight.SemiBold),
            color = TermColors.dim)
    }
}

/** The round ↓ over the list once the user scrolled up (reference app "Scroll to newest"). */
@Composable
private fun ScrollToNewest(modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.size(44.dp).semantics { contentDescription = "Scroll to newest" }.clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(36.dp).background(TermColors.raisedHigh, CircleShape).border(1.dp, TermColors.rule, CircleShape),
            contentAlignment = Alignment.Center) {
            Text("↓", style = Term.body.copy(fontWeight = FontWeight.Bold), color = TermColors.text)
        }
    }
}

// ---- raw screen (reference app CBoxRawScreen) ----

/**
 * Which Claude tabs show their raw screen (the session's terminal). 1.9.0: ONLY the user's tap opens it (⋮ → Raw screen,
 * or a prompt card's "Raw screen") and only their tap closes it ("‹ Chat" / ⋮ → Back to chat); no waiting state, refusal
 * or timer ever switches a tab to it (feedback: "every session should be openable on the phone. With the chat screen, not
 * the terminal screen."). Every wait is a chat card instead ([PromptCard] / [ScreenCard]). One per Claude box screen
 * ([rememberCBoxRawScreenState]); saved across rotation.
 */
@Stable
internal class CBoxRawScreenState(raw: Set<String> = emptySet()) {
    var raw by mutableStateOf(raw)
        private set

    fun isRaw(sessionId: String) = sessionId in raw

    /** ⋮ → Raw screen (or a card's "Raw screen"). */
    fun open(s: CBoxSession) { raw = raw + s.id }

    /** "‹ Chat" / ⋮ → Back to chat. */
    fun back(s: CBoxSession) { raw = raw - s.id }

    fun forget(sessionId: String) { raw = raw - sessionId }

    /** Forgets every session that is no longer an open tab (archived / ended elsewhere): reopened, it starts in chat. */
    fun retain(open: Set<String>) { raw = raw intersect open }

    companion object {
        /** Bundle-safe: one flat list of tagged ids ("r:"; 1.8.2's auto-open tags "a:"/"d:" are dropped). */
        val Saver: Saver<CBoxRawScreenState, ArrayList<String>> = Saver(
            save = { st -> ArrayList(st.raw.map { "r:$it" }) },
            restore = { list -> CBoxRawScreenState(list.filter { it.startsWith("r:") }.map { it.removePrefix("r:") }.toSet()) },
        )
    }
}

@Composable
internal fun rememberCBoxRawScreenState(): CBoxRawScreenState =
    rememberSaveable(saver = CBoxRawScreenState.Saver) { CBoxRawScreenState() }

/**
 * The body of one Claude tab under its status line and controls: the chat ([chat]: conversation + composer), or
 * Claude's raw screen (the session's terminal, full size) while the user has it open ([raw]).
 * This is the call the shell makes for the selected Claude tab.
 */
@Composable
internal fun CBoxSessionBody(s: CBoxSession, raw: CBoxRawScreenState, modifier: Modifier,
                             terminal: @Composable (CBoxTermTarget, Modifier) -> Unit, chat: @Composable ColumnScope.() -> Unit) {
    Column(modifier) {
        if (raw.isRaw(s.id)) terminal(CBoxTermTarget.Session(s.id), Modifier.fillMaxWidth().weight(1f))
        else chat()
    }
}

/**
 * The left end of the controls row while the raw screen is up (reference app): a "‹ Chat" button, then "Raw screen".
 * The shell puts it before its desk / stop / ⋮ buttons.
 */
@Composable
internal fun RawScreenLead(onBack: () -> Unit) {
    // reference app: `Label("Chat", systemImage: "chevron.left")` in a secondary button, then "Raw screen" in the muted colour.
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.heightIn(min = 44.dp).semantics(mergeDescendants = true) { contentDescription = "Back to chat" }
            .clickable(role = Role.Button, onClick = onBack), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.height(36.dp).background(TermColors.raised, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                CBoxGlyph(CBoxIcon.ChevronLeft, TermColors.text, CBoxIconSize.inline)
                Spacer(Modifier.width(4.dp))
                Text("Chat", style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = TermColors.text)
            }
        }
        Spacer(Modifier.width(12.dp))
        Text("Raw screen", style = Term.small, color = TermColors.dim, maxLines = 1)
    }
}
