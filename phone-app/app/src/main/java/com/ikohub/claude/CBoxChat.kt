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
import com.ikohub.ui.kit.HubMotion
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.drop
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.ikohub.ui.pressShape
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
}

/**
 * One Claude tab's chat, laid out like the reference app's CBoxConversation: empty text; "Load older messages"; per
 * message its row (the user's bubble with its delivery line, or Claude's reply), then the agents that turn launched; the
 * agents whose turn isn't on screen; Claude's spinner line while it works. A "Scroll to newest" arrow shows once the user
 * scrolled up. Under the list, docked above the composer: the prompt card while Claude waits on one.
 * [onTerminal] opens the raw screen (the card's "Raw screen"); [onTree] opens the tree sheet ("+K more").
 */
@Composable
internal fun Conversation(ui: ClaudeBoxUi, s: CBoxSession, now: () -> Double,modifier: Modifier, model: ClaudeBoxModel,
                          onTerminal: () -> Unit, onTree: () -> Unit,
                          onEditFiles: (List<CBoxFile>) -> Unit = {}, foreground: Boolean = true, day: CBoxDay = rememberCBoxDay()) {
    val messages = ui.store.messages(s.id)
    val tree = ui.store.tree(s.id)
    val loaded = ui.store.isLoaded(s.id)
    val hasMore = ui.store.hasMore(s.id)
    val loadingOlder = "older:${s.id}" in ui.busy
    // A tab whose snapshot isn't complete (never opened, or invalidated by a reset/resync) fetches it when shown.
    LaunchedEffect(s.id, loaded) { if (!loaded) model.ensureLoaded(s.id) }
    // R1 1.2: Claude's spinner line left the list for the pinned status strip (it scrolled away with the chat).
    val rows = remember(messages, tree, hasMore) { chatRows(messages, tree, hasMore) }
    // 12-03: Copy / Share keys only under the newest finished reply; older ones offer them on a long-press.
    val latestReply = messages.lastOrNull { !it.isUser && it.status != CBoxMessage.Status.Streaming }?.id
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
    // 1.11.2 (the user: a chat opened after a while didn't land at the bottom, or crawled there): the chat follows its end
    // until the user scrolls away from it. Whenever the end moves off screen (the snapshot landing after the first jump, a
    // reply growing, an image or table taking its height late) it goes back there, measured after layout, never
    // while his finger or a fling moves the list. Back at the end (or "Latest") it follows again.
    val latestRows by rememberUpdatedState(rows)
    var follow by remember(s.id) { mutableStateOf(true) }
    LaunchedEffect(s.id) {
        // Only when a scroll ends (the first value is the list as the last chat left it).
        snapshotFlow { list.isScrollInProgress }.drop(1).collect { moving -> if (!moving) follow = !list.canScrollForward || atBottom }
    }
    LaunchedEffect(s.id) {
        snapshotFlow { follow && list.canScrollForward && !list.isScrollInProgress }
            .collect { behind -> if (behind && latestRows.isNotEmpty()) list.toBottom(latestRows.lastIndex) }
    }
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
    // A reply's new tool row grows it too (R1 1.1).
    val toolCount = messages.lastOrNull { !it.isUser }?.let { it.activity.size + it.blocks.size * 1_000 }
    LaunchedEffect(CBoxStore.followKey(messages), toolCount, newest?.delivery, newest?.isLocal, newest?.hold, newest?.error) {
        // 1.11.2: "following" is decided when the user's scroll ends ([follow]), not from a layout that may predate the
        // rows this change added (a snapshot with many new messages read as "scrolled up" and stayed mid-chat).
        val mineArrived = newest?.isUser == true && newest.id != lastSeen[0]
        lastSeen[0] = newest?.id
        if (rows.isNotEmpty() && ((follow && !list.isScrollInProgress) || mineArrived)) list.toBottom(rows.lastIndex)
    }
    // The docked card never takes more than 60 % of the chat's height (keyboard up, short screens): past that it
    // scrolls, so its options and "Raw screen" stay reachable.
    BoxWithConstraints(modifier) {
    val cardMax = maxHeight * 0.6f
    // R1 1.3: a prompt card may take more (its body well shrinks first, its options never): what the user approves matters
    // more than the history above it, and 15 % of the list stays in view.
    val promptMax = maxHeight * 0.85f
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().weight(1f)) {
            val outputs = remember(s.id, model) { ToolOutputHost(s.id, model.toolOutputs) }
            androidx.compose.runtime.CompositionLocalProvider(LocalToolOutputs provides outputs) {
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(CBoxSpace.xl)) {
                items(rows, key = { it.key }, contentType = { it::class }) { row ->
                    // New rows fade in; no placement glide, which would fight the list following a growing reply.
                    Column(Modifier.animateItem(fadeInSpec = HubMotion.fade(), placementSpec = null, fadeOutSpec = null)) {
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
                                // Link down: the reply's last tool isn't known to be running any more (grey, R1 1.2).
                                AssistantTurn(m, s.state.takeIf { ui.link == Link.Live }, latest = m.id == latestReply)
                            }
                        }
                        is ChatRow.Tree -> AgentTree(row.nodes, now(), ui.store.skew, fold = true, onMore = onTree)
                        is ChatRow.Orphans -> AgentTree(row.nodes, now(), ui.store.skew, fold = true, onMore = onTree)
                    }
                    }
                }
            }
            }
            // R2 2.2: a filled pill at the list's bottom edge with a dot when something new arrived since the user scrolled up.
            // It floats (a row of its own made the list and a docked card jump under the user's finger as it came and went).
            val follow = CBoxStore.followKey(messages)
            var seen by remember(s.id) { mutableStateOf(follow) }
            LaunchedEffect(atBottom, follow) { if (atBottom) seen = follow }
            androidx.compose.animation.AnimatedVisibility(!atBottom, Modifier.align(Alignment.BottomCenter).padding(bottom = CBoxSpace.xs),
                enter = slideInVertically(HubMotion.move()) { it / 2 } + fadeIn(HubMotion.fade()), exit = slideOutVertically(HubMotion.move()) { it / 2 } + fadeOut(HubMotion.fadeOut())) {
                ScrollToNewest(fresh = follow != seen) { scope.launch { if (rows.isNotEmpty()) list.toBottom(rows.lastIndex) } }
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
            // R1 1.3: the screen card scrolls as a whole; the prompt card keeps its options in view and lets its body
            // well give way instead (the deny option is never cut off by the composer).
            val screen = card == null || card.options.isEmpty() || card.clipped
            Box(Modifier.fillMaxWidth().heightIn(max = if (screen) cardMax else promptMax)
                .then(if (screen) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                .padding(horizontal = 10.dp).padding(bottom = 4.dp)) {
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
                        onTerminal = onTerminal.takeUnless { s.isComputer }, readOnly = cardsReadOnly,
                        modifier = Modifier.weight(1f, fill = false))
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
        .background(TermColors.raised, CBoxShape.card).padding(horizontal = 16.dp, vertical = 4.dp),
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
                modifier = Modifier.background(TermColors.raisedHigh, CBoxShape.pill).padding(horizontal = 14.dp, vertical = 8.dp))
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
private fun chatRows(messages: List<CBoxMessage>, tree: List<CBoxNode>, hasMore: Boolean): List<ChatRow> =
    buildList {
        if (messages.isEmpty()) add(ChatRow.Empty)
        if (hasMore && messages.isNotEmpty()) add(ChatRow.Older)
        val groups = CBoxTreeLayout.groups(tree, messages.map { it.id }.toSet(), olderHidden = hasMore)
        val rounds = cboxRoundStarts(messages, hasMore)
        for (m in messages) {
            add(ChatRow.Msg(m, round = m.id in rounds))
            // R2: a reply with typed blocks lists its agents as Agent tool rows, so its inline tree would say it twice;
            // live detail is the strip's "N agents ›" sheet. An older agent's reply keeps R1's tree.
            if (m.blocks.isEmpty()) groups.byTurn[m.id]?.let { add(ChatRow.Tree(m.id, it)) }
        }
        if (groups.orphans.isNotEmpty()) add(ChatRow.Orphans(groups.orphans))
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

// R1 1.5: the status strip says "Starting Claude…", so the empty chat doesn't say it again; no "⋮ → Raw screen" jargon.
internal fun chatEmptyTitle(s: CBoxSession) = if (s.state == CBoxState.Starting) "New chat" else "Nothing here yet"

internal fun chatEmptyDetail(s: CBoxSession) =
    if (s.isComputer) "Runs in ${shortCwd(s.cwd)} on the PC."
    else "Runs in ${shortCwd(s.cwd)} on the PC. Type your message below."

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
private fun ScrollToNewest(fresh: Boolean, onClick: () -> Unit) {
    // 12-03: the press shows on the 40 dp pill, not on the touch box around it.
    val press = com.ikohub.ui.rememberPress()
    Box(Modifier.heightIn(min = CBoxSpace.touch).semantics { contentDescription = if (fresh) "Scroll to newest, new messages" else "Scroll to newest" }
        .clickable(interactionSource = press, indication = null, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Row(Modifier.height(40.dp).pressShape(press, CBoxShape.pill).background(androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHighest, CBoxShape.pill)
            .padding(horizontal = CBoxSpace.l),
            verticalAlignment = Alignment.CenterVertically) {
            if (fresh) {
                Box(Modifier.size(7.dp).background(TermColors.accent, CircleShape))
                Spacer(Modifier.width(CBoxSpace.s))
            }
            CBoxGlyph(CBoxIcon.ChevronDown, TermColors.text, CBoxIconSize.inline)
            Spacer(Modifier.width(6.dp))
            Text(if (fresh) "New" else "Latest", style = Term.label, color = TermColors.text)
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
    // 12-03: Android Back on the raw screen goes back to the chat (it left the app; "‹ Chat" is out of thumb reach).
    androidx.activity.compose.BackHandler(enabled = raw.isRaw(s.id)) { raw.back(s) }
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
