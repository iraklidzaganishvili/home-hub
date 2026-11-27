package com.ikohub.claude

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.snapshots.SnapshotStateMap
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ikohub.HubConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Stand-in when no terminal is passed (tests, previews); the app passes the real `TerminalPane`. */
@Composable
internal fun TerminalPlaceholder(target: CBoxTermTarget, modifier: Modifier) {
    Box(modifier.background(Color.Black).padding(16.dp)) {
        Text(when (target) {
            is CBoxTermTarget.Session -> "No terminal here."
        }, style = Term.small, color = TermColors.dim)
    }
}

/**
 * Claude box tab: parallel Claude sessions as tabs, made for a phone held in one hand (reference app v0.10.1 CBoxRootView;
 * consoles live in Machines → Terminal). Layout, top to bottom: header, tab strip, status line, controls, the chat or
 * the raw screen, the composer.
 * [terminal] draws a terminal for a target (the app passes `TerminalPane`); [onSettings] opens the app's settings
 * (this screen hides the app bar to give the conversation the whole height).
 */
@Composable
internal fun ClaudeBoxScreen(
    config: HubConfig,
    foreground: Boolean,
    onSettings: (() -> Unit)? = null,
    terminal: @Composable (CBoxTermTarget, Modifier) -> Unit = { t, m -> TerminalPlaceholder(t, m) },
) {
    val vm: ClaudeBoxViewModel = viewModel()
    val appContext = LocalContext.current.applicationContext
    val model = remember(config) { vm.bind(config, CBoxMachinePrefs.Shared(appContext)) }
    DisposableEffect(model, foreground) {
        if (foreground) model.start()
        onDispose { model.stop() }
    }
    val ui by model.ui.collectAsState()
    val resolver = LocalContext.current.contentResolver
    val uploader = remember(config, resolver) { CBoxUploader(config, resolver) }
    ClaudeBox(ui, model, uploader, onSettings, terminal, foreground)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClaudeBox(ui: ClaudeBoxUi, model: ClaudeBoxModel, uploader: CBoxUploader, onSettings: (() -> Unit)?,
                      terminal: @Composable (CBoxTermTarget, Modifier) -> Unit, foreground: Boolean = true) {
    var showNew by rememberSaveable { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    var showHistory by rememberSaveable { mutableStateOf(false) }
    var treeFor by rememberSaveable { mutableStateOf<String?>(null) }
    // The agent a strip row opened the sheet on (marked in the tree); null = the whole tree.
    var treeFocus by rememberSaveable { mutableStateOf<String?>(null) }
    // The session whose "End this session?" confirmation is open.
    var endFor by rememberSaveable { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<CBoxSession?>(null) }
    // 1.9.0: the full-screen sessions list (Phone sessions / Computer sessions) the top row's button opens.
    var showSessions by rememberSaveable { mutableStateOf(false) }
    // Chat or raw screen, per Claude tab (raw only on the user's tap, 1.9.0); saved, so a rotation keeps the user on the raw screen.
    val raw = rememberCBoxRawScreenState()
    // A tab that left (ended / archived elsewhere) is forgotten: brought back from History it starts in chat.
    val openIds = ui.store.tabs.map { it.id }.toSet()
    LaunchedEffect(openIds, ui.loaded) { if (ui.loaded) raw.retain(openIds) }

    // One clock for every tree row; ticks while something runs, and on until the last agent that just finished has
    // dimmed (CBoxClock.isBright is still true for 5 s after `ended`).
    var now by remember { mutableDoubleStateOf(System.currentTimeMillis() / 1000.0) }
    val skew = ui.store.skew
    val ticking = ui.store.sessions.values.any { it.state == CBoxState.Working || it.state == CBoxState.Starting } ||
        ui.store.trees.values.any { list -> list.any { CBoxClock.isBright(it, now, skew) } }
    LaunchedEffect(ticking) {
        do { now = System.currentTimeMillis() / 1000.0; delay(1_000) } while (ticking)
    }

    // Today, for the round labels (1.9.1): refreshed on resume, at midnight and on a zone change, not on every tick.
    val day = rememberCBoxDay()
    // fix1: per-machine reachability: "offline" also while the open chat's own machine is down (the other machine's
    // stream keeps the link Live), and the sessions screen notes each unreachable machine.
    val reach = model.machines?.reach?.collectAsState()?.value

    // Files attached to each session's composer (kept across tab switches); uploads run while the screen is up.
    val attached = remember { mutableStateMapOf<String, List<CBoxDraftFile>>() }
    val scope = rememberCoroutineScope()
    var attachFor by rememberSaveable { mutableStateOf<String?>(null) }
    // Where each chip's file came from, so a failed upload can be tried again (reference app: tap a failed chip to retry).
    val sources = remember { HashMap<String, android.net.Uri>() }
    fun change(sid: String, key: String, t: (CBoxDraftFile) -> CBoxDraftFile) {
        attached[sid] = attached[sid].orEmpty().map { if (it.key == key) t(it) else it }
    }
    fun upload(sid: String, key: String, uri: android.net.Uri, name: String) {
        scope.launch {
            runCatching { uploader.upload(uri, name, model.machines?.machineOf(sid) ?: CBoxMachine.Pc) }
                .onSuccess { saved -> change(sid, key) { it.copy(id = saved) }; sources.remove(key) }
                .onFailure { e -> change(sid, key) { it.copy(error = e.message?.take(80) ?: "upload failed") } }
        }
    }
    fun attach(uris: List<android.net.Uri>) {
        val sid = attachFor ?: return
        attachFor = null
        for (uri in uris.distinct()) {
            val f = CBoxDraftFile(java.util.UUID.randomUUID().toString(), uploader.name(uri))
            attached[sid] = attached[sid].orEmpty() + f
            sources[f.key] = uri
            upload(sid, f.key, uri, f.name)
        }
    }
    fun retryFile(sid: String, key: String) {
        val uri = sources[key] ?: return
        val f = attached[sid].orEmpty().firstOrNull { it.key == key && it.error != null } ?: return
        change(sid, key) { it.copy(error = null) }
        upload(sid, key, uri, f.name)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { attach(it) }
    // reference app attach menu: "Photos & videos" (the system photo picker, up to 20) and "Files".
    val mediaPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(20)) { attach(it) }

    val actions = SessionActions(
        onRename = { renaming = it },
        // 1.9.0: a computer session never has a raw screen.
        onRaw = { s, on -> if (!on) raw.back(s) else if (!s.isComputer && cboxHasRawScreen(model.machines, s.id)) raw.open(s) },
        onShow = { model.showOnPc(it.id) },
        onClose = { model.close(it.id) },
        onResume = { model.resume(it.id) },
        onEnd = { endFor = it.id },
    )
    fun openNew() { model.dismissError(); showSessions = false; showNew = true }

    // 1.8.1: the user couldn't put the keyboard away. Touching the transcript (tap or scroll) or the top row hides it,
    // like the keyboard's Send on an empty draft and Back. Only acts while the composer has focus (or the IME is up),
    // so a tap elsewhere never steals focus from anything else.
    var typing by remember { mutableStateOf(false) }
    val hideKeyboard = rememberHideKeyboard { typing }

    // 1.8.1: ONE slim top row (tabs scroll sideways, then the open tab's Show on PC / Interrupt / ⋮); 1.8.0 stacked a
    // header, the tabs, a status line and a controls row (~200 dp). The status line's words and History / Settings /
    // Agent tree moved into ⋮; the chip still shows the state glyph and the agent count.
    val open = if (ui.loaded) ui.current?.let { ui.store.sessions[it.sessionId] } else null
    // Distinct names (untitled sessions by their first prompt once known, then "Claude", "Claude 2"…), shared by the
    // top row's button and the sessions screen.
    val tabSessions = ui.tabs.mapNotNull { ui.store.sessions[it.sessionId] }
    val tabNumbers = remember { HashMap<String, Pair<String, Int>>() }
    val titles = tabTitles(tabSessions, tabNumbers) { id -> ui.store.messages(id).firstOrNull { it.isUser && it.text.isNotBlank() }?.text }
    Box(Modifier.fillMaxSize()) {
    // Under the sessions screen the chat stays composed (scroll, drafts) but out of TalkBack's reach.
    // Only while the sessions screen is really drawn over it (it waits for the first load): never a hidden chat alone.
    Column(Modifier.fillMaxSize().background(TermColors.bg).imePadding()
        .then(if (showSessions && ui.loaded) Modifier.clearAndSetSemantics {} else Modifier)) {
        TopRow(ui, open, open?.let { titles[it.id] ?: it.displayTitle },
            offline = ui.loaded && (ui.link != Link.Live || cboxMachineDown(model.machines, reach, open?.id)), isRaw = raw::isRaw,
            pcKeys = open?.let { cboxCanShowOnPc(model.machines, it.id) } ?: true,
            rawScreen = open?.let { cboxHasRawScreen(model.machines, it.id) } ?: true,
            onSessions = { hideKeyboard(); model.sessionsOpened(); showSessions = true }, actions = actions, onInterrupt = { model.interrupt(it.id) },
            onTree = { treeFocus = null; treeFor = ui.current?.sessionId ?: it.id }, onHistory = { showHistory = true }, onSettings = onSettings,
            modifier = Modifier.hideKeyboardOnTouch(hideKeyboard))
        // Action errors show on every tab.
        ui.error?.let { ErrorLine(it, model::dismissError) }
        // The PC can't read its session registry: the last copy stays on screen with a retry (never "no sessions").
        if (ui.loaded && ui.blocked != null) BlockedLine(ui.blocked, "list" in ui.busy, model::retryList)
        val tab = ui.current
        when {
            !ui.loaded && ui.link == Link.Offline -> Empty("Can't reach the PC", ui.linkError ?: "Check that the PC is on and pc-agent is running.",
                "Retry") { model.stop(); model.start() }
            !ui.loaded && ui.blocked != null -> Empty("Can't read the session list", "${ui.blocked} The PC keeps trying.",
                if ("list" in ui.busy) null else "Retry") { model.retryList() }
            !ui.loaded -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(28.dp).semantics { contentDescription = "Connecting to the PC" },
                    color = TermColors.dim, strokeWidth = 2.dp)
            }
            tab == null -> Empty(NO_TABS_TITLE, NO_TABS_DETAIL, "New tab", Modifier.weight(1f)) { openNew() }
            else -> {
                val s = ui.store.sessions[tab.sessionId]
                if (s == null) {
                    Empty("Session gone", null, null) {}
                } else {
                    // 1.9.0: the open computer chat ended on the PC: its transcript stays, nothing can be sent.
                    if (s.isEndedComputer) Text(CHAT_ENDED_ON_PC, style = Term.small, color = TermColors.dim,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    else if (s.attachReadOnly) Text(CANT_REACH_PC_TAB, style = Term.tiny, color = TermColors.faint,
                        modifier = Modifier.padding(horizontal = 16.dp))
                    if (s.isReadOnly) Text("This chat continues in Discord.", style = Term.tiny, color = TermColors.faint,
                        modifier = Modifier.padding(horizontal = 16.dp))
                    // A stop that failed on the PC: why, and Close again.
                    if (s.canRetryClose) CloseFailedLine(s.closeError.orEmpty(), busy = s.id in ui.busy) { model.close(s.id) }
                    if (s.state == CBoxState.Closing && !s.canRetryClose) Text("Stopping Claude on the PC…", style = Term.small,
                        color = TermColors.faint, modifier = Modifier.padding(horizontal = 16.dp))
                    HorizontalDivider(color = TermColors.rule)
                    // The chat (conversation + composer), or Claude's raw screen while the user has it open (never by itself).
                    androidx.compose.runtime.CompositionLocalProvider(LocalCBoxMachine provides (model.machines?.machineOf(s.id) ?: CBoxMachine.Pc)) {
                    CBoxSessionBody(s, raw, Modifier.fillMaxWidth().weight(1f), terminal = terminal) {
                        Conversation(ui, s, now, Modifier.fillMaxWidth().weight(1f).hideKeyboardOnTouch(hideKeyboard), model,
                            foreground = foreground, day = day, onTerminal = { if (!s.isComputer && cboxHasRawScreen(model.machines, s.id)) raw.open(s) }, onTree = { treeFocus = null; treeFor = s.id },
                            onEditFiles = { files ->
                                // An edited failed message's files come back as uploaded chips (they are still in PhoneDrop).
                                if (files.isNotEmpty()) attached[s.id] = attached[s.id].orEmpty() + editedFiles(files)
                            })
                        // the agents band: running sub-agents only, gone (no height) when none runs.
                        AgentStrip(ui.store.trees[s.id], now, ui.store.skew) { focus -> treeFocus = focus; treeFor = s.id }
                        // 1.9.0: a computer session whose PC tab couldn't be matched is read-only.
                        val pcBlock = computerSendBlock(s, ui.store.computerSend)
                        if (pcBlock != null) CBoxPcReadOnlyBar(pcBlock)
                        else Box(Modifier.onFocusChanged { typing = it.hasFocus }) {
                        Composer(s, ui, attached[s.id].orEmpty(), onDraft = { model.setDraft(s.id, it) },
                            onStop = { model.interrupt(s.id) }, onResume = { model.resume(s.id) },
                            onAttach = { attachFor = s.id; picker.launch(arrayOf("*/*")) },
                            onRemoveFile = { key -> sources.remove(key); attached[s.id] = attached[s.id].orEmpty().filterNot { it.key == key } },
                            model = model, onRawScreen = if (s.isComputer || !cboxHasRawScreen(model.machines, s.id)) null else ({ raw.open(s) }),
                            onAttachMedia = {
                                attachFor = s.id
                                mediaPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                            },
                            onRetryFile = { key -> retryFile(s.id, key) }) { text, files ->
                            (model.send(s.id, text, files) != null).also { if (it) attached.remove(s.id) }
                        }
                        }
                    }
                    }
                }
            }
        }
    }
        if (showSessions && ui.loaded) {
            val (phone, computer) = cboxSplitSessions(tabSessions)
            // Row ages move on while the screen is open (every 30 s; they read in minutes).
            var rowsNow by remember { mutableDoubleStateOf(System.currentTimeMillis() / 1000.0) }
            LaunchedEffect(Unit) { while (true) { delay(SESSION_AGE_TICK_MS); rowsNow = System.currentTimeMillis() / 1000.0 } }
            val pcNow = rowsNow + ui.store.skew
            SessionsScreen(phone, computer, titles, currentId = open?.id, now = pcNow, busy = { it in ui.busy },
                agents = { CBoxTreeLayout.running(ui.store.trees[it.id], it.agentsRunning) },
                actions = SessionRowActions(
                    onRename = { showSessions = false; renaming = it },
                    onClose = { model.close(it.id) },
                    onResume = { model.resume(it.id) },
                    onEnd = { showSessions = false; endFor = it.id },
                ),
                onOpen = { model.select(CBoxTab.Claude(it.id).key); showSessions = false },
                onNew = ::openNew, onBack = { showSessions = false }, machineTag = { s -> model.machines?.tag(s) },
                offline = model.machines?.let { r -> r.offline(reach ?: r.reach.value) }.orEmpty(),
                rowMachine = { s -> model.machines?.machineOf(s.id) ?: CBoxMachine.Pc })
        }
        ui.notice?.let { n ->
            // A stale notice (made while the user was away from this tab) is dropped instead of showing late.
            if (model.isFresh(n)) NoticeToast(n, Modifier.align(Alignment.TopCenter)) { model.dismissNotice(n.id) }
            else LaunchedEffect(n.id) { model.dismissNotice(n.id) }
        }
    }

    // The sheet's own saved state (folder order, choices, first message) is kept here, outside the sheet's window, so
    // a rotation restores it; it is dropped when the sheet closes.
    val sheetStates = rememberSaveableStateHolder()
    if (showNew) {
        ModalBottomSheet(onDismissRequest = { showNew = false }, sheetState = rememberModalBottomSheetState(true),
            containerColor = TermColors.raised) {
            sheetStates.SaveableStateProvider("new") {
                // The sheet stays open until the PC accepted, so a failed start keeps the user's folder and first message.
                // Consoles left the Claude box in 1.6.4 (Machines → Terminal only): the console callback opens nothing.
                // Success haptic only when the start succeeded with the sheet still open (not after a Cancel / swipe).
                NewSheet(ui, machines = model.machines, onClaude = { cwd, m, e, text ->
                    model.create(cwd, m, e, text) { if (showNew) haptic.performHapticFeedback(HapticFeedbackType.Confirm); showNew = false }
                },
                    onDismissError = model::dismissError)  // no Cancel: swipe down closes it (feedback 2026-11-22)
            }
        }
    } else LaunchedEffect(Unit) { sheetStates.removeState("new") }
    if (showHistory) {
        ModalBottomSheet(onDismissRequest = { showHistory = false }, containerColor = TermColors.raised) {
            HistorySheet(ui.store.history, load = { model.loadHistory().join() }, onDone = { showHistory = false }) { s ->
                if (s.isArchived) model.unarchive(s.id) else model.select(CBoxTab.Claude(s.id).key)
                showHistory = false
            }
        }
    }
    endFor?.let { id ->
        val s = ui.store.sessions[id]
        if (s == null) LaunchedEffect(id) { endFor = null } // the session went away under the sheet
        else EndSessionSheet(s, queuedCount(ui.store.messages(id)), onEnd = {
            endFor = null
            // reference app: CBoxService.end (kill Claude + close the PC window + drop the tab), then leave raw mode for that
            // tab; a refusal brings the tab back as it was (raw screen too) with the error line, success shows
            // "Session ended".
            model.endSession(id) { raw.forget(id) }
        }, onCancel = { endFor = null })
    }
    renaming?.let { s -> RenameDialog(s, onDone = { title -> title?.let { model.rename(s.id, it) }; renaming = null }) }
    treeFor?.let { id ->
        ModalBottomSheet(onDismissRequest = { treeFor = null }, containerColor = TermColors.raised) {
            CBoxTreeSheet(ui.store.tree(id), now, ui.store.skew, focus = treeFocus) { treeFor = null }
        }
    }
}

// ---- toast (reference app ToastOverlay) ----

/** the reference app's top toast: ✓ + text in a raised capsule; tap or 2 s dismisses it. */
@Composable
private fun NoticeToast(n: CBoxNotice, modifier: Modifier = Modifier, onDismiss: () -> Unit) {
    LaunchedEffect(n.id) { delay(2_000); onDismiss() }
    Row(modifier.padding(top = 6.dp).background(TermColors.raised, CircleShape).clickable(onClick = onDismiss)
        .padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("✓", style = Term.strong, color = Term.ok)
        Text(n.text, style = Term.strong, color = TermColors.text, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

// ---- top row (1.8.1; was reference app CBoxRootView.header + tab strip + status line + controls) ----

/**
 * `[offline] [● fix grades ▾]   [‹ Chat] [⑂] [▭] [■] [⋮]` in ONE row: the session button (1.9.0, opens the
 * sessions screen; was the sideways-scrolling tabs) in the space left; the open tab's keys sit on the right (Back to chat on the raw screen, Show on PC while the PC's viewer
 * is up, Interrupt while Claude works or waits); ⋮ holds the status line's words, Agent tree, Raw screen, Rename,
 * History, Settings and End session. 1.9.1: the keys are 48 dp, so on a narrow phone (or a big font) the chat's name
 * keeps [SESSION_BUTTON_MIN]: Show on PC, then Agent tree, then Back to chat move into ⋮ ([topRowOverflow]).
 */
@Composable
private fun TopRow(ui: ClaudeBoxUi, s: CBoxSession?, title: String?, offline: Boolean, isRaw: (String) -> Boolean,
                   pcKeys: Boolean, rawScreen: Boolean,
                   onSessions: () -> Unit, actions: SessionActions, onInterrupt: (CBoxSession) -> Unit, onTree: (CBoxSession) -> Unit,
                   onHistory: () -> Unit, onSettings: (() -> Unit)?, modifier: Modifier = Modifier) {
    var menu by remember { mutableStateOf(false) }
    val raw = s != null && isRaw(s.id)
    val running = s?.let { CBoxTreeLayout.running(ui.store.trees[it.id], it.agentsRunning) } ?: 0
    val treeLabel = s?.let { CBoxTreeLayout.summary(ui.store.trees[it.id], it.agentsRunning)?.let { w -> "Agent tree · $w" } } ?: "Agent tree"
    val wanted = buildList {
        if (s != null) {
            if (raw) add(TopKey.Back)
            add(TopKey.Tree)
            // 1.9.4: PC chats too (every chat is a tab in the PC's WezTerm mux; Show on PC brings that tab up).
            if (pcKeys && s.state.canStop && ui.store.viewerAvailable(s)) add(TopKey.Show)
            if (s.state == CBoxState.Working || s.state == CBoxState.Waiting) add(TopKey.Interrupt)
        }
        add(TopKey.More)
    }
    // The offline chip's real width (its text grows with the font size): 12 start + 8 + 8 padding, 6 dot, 5 gap.
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val tiny = Term.tiny
    val chip = if (!offline) 0.dp else with(density) { measurer.measure("offline", tiny).size.width.toDp() } + 39.dp
    BoxWithConstraints(modifier.fillMaxWidth()) {
    val moved = topRowOverflow(maxWidth, chip, wanted)
    fun shows(k: TopKey) = k in wanted && k !in moved
    Row(Modifier.fillMaxWidth().padding(top = 2.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (offline) Row(Modifier.padding(start = 12.dp).height(24.dp).background(TermColors.raised, CircleShape)
            .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).background(TermColors.faint, CircleShape))
            Spacer(Modifier.width(5.dp))
            Text("offline", style = Term.tiny, color = TermColors.dim, maxLines = 1)
        }
        // 1.9.0: one button (current chat's dot + name + ▾) → the sessions screen; replaced the scrolling chip strip.
        Box(Modifier.weight(1f).widthIn(min = SESSION_BUTTON_MIN).padding(start = 12.dp, end = 4.dp)) {
            SessionButton(s, title, agents = running, onClick = onSessions)
        }
        Spacer(Modifier.width(4.dp))
        if (s != null) {
            if (shows(TopKey.Back)) ControlKey(CBoxIcon.ChevronLeft, "Back to chat", TermColors.text) { actions.onRaw(s, false) }
            // 1.8.2: the agent tree has its own key (feedback: out of ⋮), with the running count as a badge.
            if (shows(TopKey.Tree)) ControlKey(CBoxIcon.Agents, treeLabel, if (running > 0) TermColors.accent else TermColors.text,
                badge = running) { onTree(s) }
            if (shows(TopKey.Show)) ControlKey(CBoxIcon.Window, "Show on PC", TermColors.text) { actions.onShow(s) }
            if (shows(TopKey.Interrupt)) {
                ControlKey(CBoxIcon.Stop, "Interrupt", TermColors.accent, enabled = !ui.stopping(s.id)) { onInterrupt(s) }
            }
        }
        Box {
            ControlKey(CBoxIcon.More, "More", TermColors.text) { menu = true }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = TermColors.raised) {
                if (s != null) {
                    // The old status line: `● working · opus/m · ~\proj`.
                    MenuStatus(s)
                    // Keys the row had no room for (1.9.1).
                    if (TopKey.Show in moved) MenuItem("Show on PC") { menu = false; actions.onShow(s) }
                    if (TopKey.Tree in moved) MenuItem(if (running > 0) "Agent tree · $running running" else "Agent tree") { menu = false; onTree(s) }
                    if (raw) MenuItem("Back to chat") { menu = false; actions.onRaw(s, false) }
                    else if (rawScreen && s.state.canStop && !s.isComputer) MenuItem("Raw screen") { menu = false; actions.onRaw(s, true) }
                    // Computer sessions (1.9.0): no Rename / End session / raw screen (Show on PC since 1.9.4).
                    if (!s.isComputer) MenuItem("Rename") { menu = false; actions.onRename(s) }
                    HorizontalDivider(color = TermColors.rule)
                }
                MenuItem("History") { menu = false; onHistory() }
                onSettings?.let { MenuItem("Settings") { menu = false; it() } }
                if (s != null && !s.isComputer) {
                    HorizontalDivider(color = TermColors.rule)
                    MenuItem("End session", color = Term.failed) { menu = false; actions.onEnd(s) }
                }
            }
        }
    }
    }
}

/** The top row's keys, right to left in the row's order. */
internal enum class TopKey { Back, Tree, Show, Interrupt, More }

/** The session button's least width, its 16 dp padding included: room for the dot, ▾ and a readable name. */
internal val SESSION_BUTTON_MIN = 136.dp
private val TOP_KEY = 48.dp

/**
 * The keys of [wanted] that move into ⋮ so the session button keeps [SESSION_BUTTON_MIN] in [width] (after the
 * offline [chip], the 4 dp gap and 4 dp end padding): Show on PC first, then Agent tree, then Back to chat (⋮ has it
 * anyway). Interrupt and ⋮ always stay.
 */
internal fun topRowOverflow(width: Dp, chip: Dp, wanted: List<TopKey>): Set<TopKey> {
    val moved = mutableSetOf<TopKey>()
    fun left() = width - chip - 8.dp - TOP_KEY * (wanted.size - moved.size)
    for (k in listOf(TopKey.Show, TopKey.Tree, TopKey.Back)) {
        if (left() >= SESSION_BUTTON_MIN) break
        if (k in wanted) moved += k
    }
    return moved
}

/** The open tab's state, model and folder at the top of ⋮ (reference app CBoxStatusLine's words). */
@Composable
private fun MenuStatus(s: CBoxSession) {
    Row(Modifier.widthIn(max = 280.dp).padding(horizontal = 16.dp, vertical = 8.dp).semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically) {
        Text(stateGlyph(s.state), style = Term.small.copy(fontWeight = FontWeight.Bold), color = stateColor(s.state))
        Spacer(Modifier.width(8.dp))
        Text(stateWord(s.state), style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = TermColors.text, maxLines = 1)
        val meta = statusDetail(s)
        if (meta.isNotEmpty()) {
            Spacer(Modifier.width(8.dp))
            // Head truncation like the reference app: the folder's end is the part that tells sessions apart.
            Text(headClip(meta, 34), style = Term.small, color = TermColors.dim, maxLines = 1)
        }
    }
}

// ---- tab strip (reference app CBoxTabStrip) ----

/** What a session's menus can do (⋮ in the controls row, long-press on any tab). */
private class SessionActions(
    val onRename: (CBoxSession) -> Unit,
    /** the user opened (true) or left (false) the raw screen. */
    val onRaw: (CBoxSession, Boolean) -> Unit,
    val onShow: (CBoxSession) -> Unit,
    val onClose: (CBoxSession) -> Unit,
    val onResume: (CBoxSession) -> Unit,
    val onEnd: (CBoxSession) -> Unit,
)

@Composable
private fun MenuItem(label: String, enabled: Boolean = true, color: Color = Color.Unspecified, onClick: () -> Unit) {
    DropdownMenuItem(text = {
        Text(label, style = Term.body, color = if (!enabled) TermColors.faint else if (color != Color.Unspecified) color else TermColors.text)
    }, enabled = enabled, onClick = onClick, modifier = Modifier.heightIn(min = 48.dp))
}

/** How often the open sessions screen refreshes its rows' ages. Milliseconds. */
internal const val SESSION_AGE_TICK_MS = 30_000L

// ---- rename / end session ----

/** the reference app's "Rename tab" alert: a Title field pre-filled with the current title, Cancel and Rename. Blank does nothing. */
@Composable
private fun RenameDialog(s: CBoxSession, onDone: (String?) -> Unit) {
    var text by remember { mutableStateOf(TextFieldValue(s.title, TextRange(s.title.length))) }
    AlertDialog(onDismissRequest = { onDone(null) }, containerColor = TermColors.raised,
        title = { Text("Rename tab", style = Term.strong, color = TermColors.text) },
        text = {
            Box(Modifier.fillMaxWidth().border(1.dp, TermColors.faint, RoundedCornerShape(10.dp)).padding(12.dp)) {
                if (text.text.isEmpty()) Text("Title", style = Term.body, color = TermColors.faint)
                BasicTextField(text, { text = it }, Modifier.fillMaxWidth().semantics { contentDescription = "Title" },
                    textStyle = Term.body.copy(color = TermColors.text), singleLine = true, cursorBrush = SolidColor(TermColors.accent),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onDone(text.text.trim().takeIf(String::isNotEmpty)) }))
            }
        },
        confirmButton = {
            Text("Rename", style = Term.strong, color = TermColors.accent, modifier = Modifier.heightIn(min = 44.dp)
                .clickable(role = Role.Button) { onDone(text.text.trim().takeIf(String::isNotEmpty)) }.padding(12.dp))
        },
        dismissButton = {
            Text("Cancel", style = Term.body, color = TermColors.dim, modifier = Modifier.heightIn(min = 44.dp)
                .clickable(role = Role.Button) { onDone(null) }.padding(12.dp))
        })
}

/**
 * the reference app's "End this session?" confirmation: what it does in plain words, then "End session" (red) and Cancel. the user keeps
 * two warnings the reference app doesn't need (a reply in progress, queued messages that would be dropped).
 */
@Composable
private fun EndSessionSheet(s: CBoxSession, queued: Int, onEnd: () -> Unit, onCancel: () -> Unit) {
    val lines = buildList {
        add(endSessionMessage(s.cwd) to TermColors.dim)
        if (s.state == CBoxState.Working || s.state == CBoxState.Waiting) add("Claude is working right now; the current reply stops." to Term.waiting)
        queuedWarning(queued)?.let { add(it to Term.waiting) }
    }
    ConfirmSheet("End this session?", lines, action = "End session", onConfirm = onEnd, onCancel = onCancel)
}

/** A confirmation: title, plain-word consequences, then one red button and Cancel. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConfirmSheet(title: String, lines: List<Pair<String, Color>>, action: String, onConfirm: () -> Unit, onCancel: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onCancel, containerColor = TermColors.raised) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp).navigationBarsPadding()) {
            Text(title, style = Term.strong, color = TermColors.text)
            lines.forEachIndexed { i, (text, color) ->
                Text(text, style = Term.small, color = color, modifier = Modifier.padding(top = if (i == 0) 12.dp else 8.dp))
            }
            Spacer(Modifier.height(16.dp))
            PrimaryKey(action, color = Term.failed, onClick = onConfirm)
            SecondaryKey("Cancel", onClick = onCancel)
        }
    }
}

// ---- keys, keyboard ----

/** A 32 dp rounded-square icon key, 48 dp to touch (reference app iconButton, slimmer for the one-row top; 1.9.1: was 42 dp). */
@Composable
private fun ControlKey(icon: CBoxIcon, description: String, tint: Color, enabled: Boolean = true, badge: Int = 0,
                       onClick: () -> Unit) {
    Box(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).semantics { contentDescription = description; if (!enabled) disabled() }
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.size(32.dp).background(TermColors.raised, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            CBoxGlyph(icon, if (enabled) tint else TermColors.faint, CBoxIconSize.key)
        }
        // A small count in the corner while agents run (decorative: the description carries "· N agents").
        if (badge > 0) Box(Modifier.align(Alignment.TopEnd).padding(top = 3.dp, end = 1.dp).heightIn(min = 15.dp).widthIn(min = 15.dp)
            .background(TermColors.accent, CircleShape).border(1.5.dp, TermColors.bg, CircleShape).padding(horizontal = 3.dp)
            .clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
            Text(if (badge > 9) "9+" else "$badge", style = Term.tiny.copy(fontSize = 9.sp, lineHeight = 10.sp, fontWeight = FontWeight.Bold),
                color = TermColors.bg)
        }
    }
}

/** Hides the soft keyboard and drops the composer's focus, but only while [typing] (or the IME is up). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun rememberHideKeyboard(typing: () -> Boolean): () -> Unit {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val imeUp by rememberUpdatedState(WindowInsets.isImeVisible)
    return remember(keyboard, focus) {
        { if (typing() || imeUp) { keyboard?.hide(); focus.clearFocus() } }
    }
}

/**
 * Any touch that starts here puts the keyboard away (a tap, or the start of a scroll). It watches the Initial pass and
 * consumes nothing, so the buttons, links and the list's own scrolling underneath work as before.
 */
internal fun Modifier.hideKeyboardOnTouch(hide: () -> Unit): Modifier = pointerInput(hide) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        hide()
    }
}

@Composable
internal fun ErrorLine(text: String, onDismiss: () -> Unit) {
    // 1.9.1: the whole line is the dismiss key, at least 48 dp tall (was ~30 dp).
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = "Dismiss", onClick = onDismiss)
        .padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("× ", style = Term.small, color = Term.failed)
        Text(text, style = Term.small, color = Term.failed, modifier = Modifier.weight(1f))
        Text("dismiss", style = Term.tiny, color = TermColors.faint)
    }
}

@Composable
private fun BlockedLine(text: String, retrying: Boolean, onRetry: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("× ", style = Term.small, color = Term.failed)
        Text(text, style = Term.small, color = Term.failed, modifier = Modifier.weight(1f))
        TextKey(if (retrying) "retrying…" else "retry", enabled = !retrying, onClick = onRetry)
    }
}

/** Claude didn't stop on the PC: why, and Close again (the reference app's label for a close that couldn't be confirmed). */
@Composable
private fun CloseFailedLine(why: String, busy: Boolean, onRetry: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("× $why", style = Term.small, color = Term.failed, modifier = Modifier.weight(1f))
        TextKey("Close again", !busy, color = Term.failed, onClick = onRetry)
    }
}

/**
 * A whole-screen state (reference app StateView): title, a line of detail, and the one action as a button at most 240 dp wide,
 * centred in the space left.
 */
@Composable
private fun Empty(title: String, detail: String?, action: String?, modifier: Modifier = Modifier, onAction: () -> Unit) {
    Column(modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        Text(title, style = Term.strong, color = TermColors.text, textAlign = TextAlign.Center)
        detail?.let { Text(it, style = Term.small, color = TermColors.dim, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp)) }
        action?.let { Spacer(Modifier.height(20.dp)); Box(Modifier.widthIn(max = 240.dp)) { PrimaryKey(it, onClick = onAction) } }
    }
}
