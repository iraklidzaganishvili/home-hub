package com.ikohub.claude

import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.key
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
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
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.derivedStateOf
import com.ikohub.ui.kit.Glyphs
import com.ikohub.ui.kit.HubHeader
import com.ikohub.ui.kit.HubIconButton
import com.ikohub.ui.kit.HubSkeleton
import com.ikohub.ui.kit.HubTone
import com.ikohub.ui.UndoBar
import com.ikohub.ui.pressShape
import com.ikohub.ui.rememberPress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    // R3 3.7: while a phone chat works (and the user wants it), the watch service follows the chats to say "needs you".
    var notifyOn by remember { mutableStateOf(ClaudeAlerts.enabled(appContext)) }
    val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val anyBusy = ui.loaded && ui.store.sessions.values.any { !it.isArchived && notifiable(it) && cboxPhase(it).busy }
    LaunchedEffect(anyBusy, foreground, notifyOn) { if (anyBusy && foreground && notifyOn) ClaudeAlerts.ensureWatching(appContext) }
    // A notification tap: open that chat.
    val openRequest by ClaudeAlerts.openChat.collectAsState()
    LaunchedEffect(openRequest) {
        openRequest?.let { model.select(CBoxTab.Claude(it).key); ClaudeAlerts.openChat.value = null }
    }
    // 1.10.2: weekly usage alerts (80 / 90 / 100 %, the reset) and the home-screen widget: the 15-min check runs while
    // either is wanted; each reading the open tab gets goes through the same dedupe (and keeps the widget current).
    var usageAlertsOn by remember { mutableStateOf(ClaudeUsageAlerts.enabled(appContext)) }
    LaunchedEffect(Unit) { ClaudeUsageAlerts.sync(appContext) }
    val usage = ui.usage
    LaunchedEffect(usage) {
        if (usage != null) withContext(Dispatchers.IO) {
            com.ikohub.attempt {
                val on = ClaudeUsageAlerts.enabled(appContext) && com.ikohub.notify.HubAlerts.allowed(appContext)
                ClaudeUsageAlerts.check(ClaudeUsageAlerts.prefs(appContext), on, System.currentTimeMillis() / 1000.0) { usage }
                    .forEach { ClaudeUsageAlerts.post(appContext, it) }
                ClaudeUsageWidget.refresh(appContext)
            }
        }
    }
    fun askPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33 && appContext.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) com.ikohub.attempt { askNotify.launch(android.Manifest.permission.POST_NOTIFICATIONS) }
    }
    ClaudeBox(ui, model, uploader, onSettings, terminal, foreground, notify = notifyOn, onNotify = {
        val next = !notifyOn
        if (next) askPermission()
        ClaudeAlerts.setEnabled(appContext, next)
        notifyOn = next
    }, usageAlerts = usageAlertsOn, onUsageAlerts = {
        val next = !usageAlertsOn
        if (next) askPermission()
        ClaudeUsageAlerts.setEnabled(appContext, next)
        usageAlertsOn = next
    })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClaudeBox(ui: ClaudeBoxUi, model: ClaudeBoxModel, uploader: CBoxUploader, onSettings: (() -> Unit)?,
                      terminal: @Composable (CBoxTermTarget, Modifier) -> Unit, foreground: Boolean = true,
                      notify: Boolean? = null, onNotify: () -> Unit = {}, usageAlerts: Boolean? = null, onUsageAlerts: () -> Unit = {}) {
    var showNew by rememberSaveable { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    var showHistory by rememberSaveable { mutableStateOf(false) }
    var treeFor by rememberSaveable { mutableStateOf<String?>(null) }
    // The agent a strip row opened the sheet on (marked in the tree); null = the whole tree.
    var treeFocus by rememberSaveable { mutableStateOf<String?>(null) }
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
    val store = ui.store
    val ticking by remember(store) { derivedStateOf {
        store.sessions.values.any { it.state == CBoxState.Working || it.state == CBoxState.Starting || cboxPhase(it).busy || cboxInBackground(it) } ||
            store.trees.values.any { list -> list.any { CBoxClock.isBright(it, now, skew) } }
    } }
    // Passed down as a read, not a value: a tick recomposes the texts that show it, never the screen.
    val clock: () -> Double = remember { { now } }
    LaunchedEffect(ticking) {
        do { now = System.currentTimeMillis() / 1000.0; delay(1_000) } while (ticking)
    }
    // 1.10.1: the status line's clocks (resets in, cache left) tick from the PC's absolute times, every second while
    // the tab is visible and the PC sends the numbers. Read only inside the cards / strip, so only those recompose.
    val usageClock = remember { mutableDoubleStateOf(System.currentTimeMillis() / 1000.0) }
    val hasUsage = ui.usage != null
    LaunchedEffect(foreground, hasUsage) {
        while (foreground && hasUsage) { usageClock.doubleValue = System.currentTimeMillis() / 1000.0; delay(1_000) }
    }
    val usageSkew = ui.usageSkew
    val usageNow: () -> Double = remember(usageSkew) { { usageClock.doubleValue + usageSkew } }
    val account = ui.usage?.account
    // The chat whose session sheet (its whole bottom bar) is open; the weekly usage sheet.
    var diagFor by rememberSaveable { mutableStateOf<String?>(null) }
    var showUsage by rememberSaveable { mutableStateOf(false) }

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
    val sources = remember { HashMap<String, CBoxIncoming>() }
    val uploads = remember { HashMap<String, kotlinx.coroutines.Job>() }
    fun change(sid: String, key: String, t: (CBoxDraftFile) -> CBoxDraftFile) {
        attached[sid] = attached[sid].orEmpty().map { if (it.key == key) t(it) else it }
    }
    fun upload(sid: String, key: String, uri: android.net.Uri, name: String) {
        uploads[key] = scope.launch {
            runCatching { uploader.upload(uri, name, model.machines?.machineOf(sid) ?: CBoxMachine.Pc) }
                .onSuccess { saved -> change(sid, key) { it.copy(id = saved) }; sources.remove(key)?.release?.invoke() }
                .onFailure { e -> change(sid, key) { it.copy(error = com.ikohub.plainError(e, "The upload failed.").take(120)) } }
            uploads.remove(key)
        }
    }
    /** A chip taken off: its upload stops, and the file's read permission goes back. */
    fun drop(sid: String, key: String) {
        uploads.remove(key)?.cancel()
        sources.remove(key)?.release?.invoke()
        attached[sid] = attached[sid].orEmpty().filterNot { it.key == key }
    }
    fun take(sid: String, files: List<CBoxIncoming>) {
        for (file in files) {
            val f = CBoxDraftFile(java.util.UUID.randomUUID().toString(), uploader.name(file.uri, file.type))
            attached[sid] = attached[sid].orEmpty() + f
            sources[f.key] = file
            upload(sid, f.key, file.uri, f.name)
        }
    }
    fun attach(uris: List<android.net.Uri>) {
        val sid = attachFor ?: return
        attachFor = null
        take(sid, uris.distinct().map { CBoxIncoming(it) })
    }
    fun retryFile(sid: String, key: String) {
        val uri = sources[key]?.uri ?: return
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
        // 12-03: no "End this chat?": the tab goes with "Chat ended · Undo" and the PC's End waits for the undo window.
        // Leaving raw mode for that tab happens only once it really ended (a refused End leaves it as it was).
        onEnd = { s -> model.endWithUndo(s.id) { raw.forget(s.id) } },
    )
    fun openNew() { model.dismissError(); showSessions = false; showNew = true }

    // 1.11.0: side key / "Talk to Claude": the recognizer (12-07: the phone's own whisper) comes up at once; what the user
    // said opens the New chat sheet with it as the first message and starts the chat by itself (the sheet's own path, so a failed start keeps the words).
    // A cancelled recognizer leaves the tab as it was; no recognizer = the plain New chat sheet.
    // From the lock screen (the user 12-01) a new chat starts at once, so he never lands on the last one; the words are sent
    // into it (a message to a starting chat waits for Claude). A failed start = the New chat sheet with the words.
    var voiceText by rememberSaveable { mutableStateOf<String?>(null) }
    var lockStep by rememberSaveable { mutableStateOf(LockStep.None) }
    var lockChat by rememberSaveable { mutableStateOf<String?>(null) }
    // The lock press's words: null = still listening, "" = nothing said (cancelled).
    var lockWords by rememberSaveable { mutableStateOf<String?>(null) }
    // What the user said, from the recognizer or the phone's own whisper; null / "" = nothing said (cancelled).
    fun heard(words: String?) {
        val text = words?.trim()?.takeIf { it.isNotEmpty() }
        if (lockStep != LockStep.None) lockWords = text.orEmpty()
        else if (text != null) { voiceText = text; openNew() }
    }
    val listen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        heard(r.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            ?.takeIf { r.resultCode == android.app.Activity.RESULT_OK })
    }
    fun recognizer() {
        try { listen.launch(ClaudeVoice.intent()) } catch (_: android.content.ActivityNotFoundException) {
            if (lockStep != LockStep.None) lockWords = "" else openNew()
        }
    }
    // 12-07: the phone's own whisper (Snapdragon NPU) once its model is downloaded and the mic allowed; it stops by
    // itself when the user stops talking. Google's recognizer stays the fallback: no model yet (the download starts), mic
    // refused, mic busy, or whisper failed (a toast says so).
    val appContext = LocalContext.current.applicationContext
    val local = remember { ClaudeLocalVoice(appContext, scope) }
    // A recording doesn't survive the tab going or a rotation: one under way then is a cancel (lockWords "").
    var localListen by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(local) { onDispose { local.cancel() } }
    LaunchedEffect(Unit) { if (localListen && local.phase == VoicePhase.Idle) { localListen = false; heard(null) } }
    fun record() {
        val started = local.start { words ->
            localListen = false
            when {
                words == null -> {
                    android.widget.Toast.makeText(appContext, "On-device voice failed: using Google's", android.widget.Toast.LENGTH_SHORT).show()
                    recognizer()
                }
                words.isBlank() -> {
                    android.widget.Toast.makeText(appContext, "Didn't hear anything", android.widget.Toast.LENGTH_SHORT).show()
                    heard(null)
                }
                else -> heard(words)
            }
        }
        if (started) localListen = true else recognizer()
    }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) record() else recognizer()
    }
    fun startListening() {
        if (!com.ikohub.voice.LocalWhisper.usable(appContext)) {
            com.ikohub.voice.LocalWhisper.ensureDownloaded(appContext)   // no-op without the NPU libs, or while running
            recognizer()
            return
        }
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(appContext, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) record() else askMic.launch(android.Manifest.permission.RECORD_AUDIO)
    }
    val windowInfo = androidx.compose.ui.platform.LocalWindowInfo.current
    val resumed by rememberUpdatedState(foreground)
    // Collected (not keyed on the value): clearing the request must not cancel the wait below.
    LaunchedEffect(Unit) {
        ClaudeVoice.request.collect { req ->
            if (req == null) return@collect
            ClaudeVoice.request.value = null
            // A press while listening ends the listen (like Stop); while transcribing it waits for the words.
            if (local.phase != VoicePhase.Idle) { local.stop(); return@collect }
            if (req.fromLock) { lockChat = null; lockWords = null; lockStep = LockStep.Create }
            // Not while the lock screen is still going away: the recognizer would lose focus and cancel at once (and
            // the mic would record the unlock).
            kotlinx.coroutines.withTimeoutOrNull(3_000) {
                androidx.compose.runtime.snapshotFlow { resumed && windowInfo.isWindowFocused }.first { it }
            }
            if (req.fromLock) delay(LOCK_SETTLE_MS)
            startListening()
        }
    }
    LaunchedEffect(lockStep, ui.loaded) {
        if (lockStep != LockStep.Create || !ui.loaded) return@LaunchedEffect
        lockStep = LockStep.Creating
        val (cwd, m, e) = newChatDefaults(appContext, model.machines, ui.store)
        model.create(cwd, m, e, null, onFailed = { lockStep = LockStep.Failed }) { id -> lockChat = id; lockStep = LockStep.Created }
    }
    LaunchedEffect(lockStep, lockWords) {
        val words = lockWords ?: return@LaunchedEffect
        when (lockStep) {
            LockStep.Created -> lockChat?.let { id -> if (words.isNotEmpty()) model.send(id, words) }
            LockStep.Failed -> { voiceText = words.ifEmpty { null }; openNew() }
            else -> return@LaunchedEffect
        }
        lockStep = LockStep.None; lockWords = null; lockChat = null
    }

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
    // The link (or the open chat's own machine) is down: the top row's chip and the status strip's stale state.
    val offline = ui.loaded && (ui.link != Link.Live || cboxMachineDown(model.machines, reach, open?.id))
    // R3 3.7: the chat the user is looking at gets no notification (and its old one goes); not while the list covers it.
    val focusId = if (foreground && !showSessions) open?.id else null
    val alertContext = LocalContext.current.applicationContext
    DisposableEffect(focusId) {
        ClaudeAlerts.focused = focusId
        focusId?.let { ClaudeAlerts.clear(alertContext, it) }
        onDispose { if (ClaudeAlerts.focused == focusId) ClaudeAlerts.focused = null }
    }
    Box(Modifier.fillMaxSize()) {
    // Under the sessions screen the chat stays composed (scroll, drafts) but out of TalkBack's reach.
    // Only while the sessions screen is really drawn over it (it waits for the first load): never a hidden chat alone.
    // The list of chats is the tab's home: over the open chat when the user asks for it, by itself while no chat is open.
    val home = ui.loaded && (showSessions || ui.current == null)
    val notices: @Composable () -> Unit = {
        // Action errors show on every tab.
        ui.error?.let { ErrorLine(it, model::dismissError) }
        // The PC can't read its session registry: the last copy stays on screen with a retry (never "no sessions").
        if (ui.loaded && ui.blocked != null) BlockedLine(ui.blocked, "list" in ui.busy, model::retryList)
    }
    Column(Modifier.fillMaxSize().background(TermColors.bg).imePadding()
        .then(if (home) Modifier.clearAndSetSemantics {} else Modifier)) {
        if (!home || open != null) TopRow(ui, open, open?.let { titles[it.id] ?: it.displayTitle },
            home = when { ui.loaded -> null; ui.link == Link.Offline || ui.blocked != null -> "Not connected"; else -> "Connecting to the PC…" },
            homeTone = if (ui.link == Link.Offline || ui.blocked != null) HubTone.Bad else HubTone.Neutral,
            machine = open?.let { model.machines?.tag(it) },
            offline = offline, isRaw = raw::isRaw,
            pcKeys = open?.let { cboxCanShowOnPc(model.machines, it.id) } ?: true,
            rawScreen = open?.let { cboxHasRawScreen(model.machines, it.id) } ?: true,
            onSessions = { hideKeyboard(); model.sessionsOpened(); showSessions = true }, actions = actions, onStop = { model.interrupt(it.id) },
            onTree = { treeFocus = null; treeFor = ui.current?.sessionId ?: it.id }, onHistory = { showHistory = true }, onSettings = onSettings,
            modifier = Modifier.hideKeyboardOnTouch(hideKeyboard), notify = notify, onNotify = onNotify,
            usageAlerts = usageAlerts, onUsageAlerts = onUsageAlerts,
            onDiag = open?.takeIf { ui.usage?.sessions?.get(it.id) != null }?.let { o -> { diagFor = o.id } },
            onNew = if (ui.loaded) ({ hideKeyboard(); openNew() }) else null)
        if (!home) notices()
        val tab = ui.current
        when {
            home && tab == null -> Unit  // the list of chats is drawn over this column, with its own header
            // R1 1.5: what to do, in words; the raw OkHttp error only behind Details.
            !ui.loaded && ui.link == Link.Offline -> Empty("Can't reach the PC", PC_NOT_ANSWERING,
                "Retry", details = ui.linkError) { model.stop(); model.start() }
            !ui.loaded && ui.blocked != null -> Empty("Can't read the session list", "${ui.blocked} The PC keeps trying.",
                if ("list" in ui.busy) null else "Retry") { model.retryList() }
            // The shape of the list that is coming, never a lone spinner.
            !ui.loaded -> Column(Modifier.fillMaxWidth().weight(1f).padding(16.dp).semantics { contentDescription = "Connecting to the PC" },
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                HubSkeleton(Modifier.width(110.dp).height(18.dp), CBoxShape.small)
                HubSkeleton(Modifier.fillMaxWidth().height(64.dp))
                Spacer(Modifier.height(4.dp))
                HubSkeleton(Modifier.width(80.dp).height(18.dp), CBoxShape.small)
                HubSkeleton(Modifier.fillMaxWidth().height(192.dp))
            }
            tab == null -> Unit  // never: loaded without a chat is home
            else -> {
                val s = ui.store.sessions[tab.sessionId]
                if (s == null) {
                    Empty("Session gone", null, null) {}
                } else {
                    // 1.9.0: the open computer chat ended on the PC: its transcript stays, nothing can be sent.
                    if (s.isEndedComputer) Text(CHAT_ENDED_ON_PC, style = Term.small, color = TermColors.dim,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    else if (s.attachReadOnly) Text(CANT_REACH_PC_TAB, style = Term.small, color = TermColors.dim,
                        modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 6.dp))
                    if (s.isReadOnly) Text("This chat continues in Discord.", style = Term.tiny, color = TermColors.faint,
                        modifier = Modifier.padding(horizontal = 16.dp))
                    // A stop that failed on the PC: why, and Close again.
                    if (s.canRetryClose) CloseFailedLine(s.closeError.orEmpty(), busy = s.id in ui.busy) { model.close(s.id) }
                    if (s.state == CBoxState.Closing && !s.canRetryClose) Text("Stopping Claude on the PC…", style = Term.small,
                        color = TermColors.faint, modifier = Modifier.padding(horizontal = 16.dp))
                    // The chat (conversation + composer), or Claude's raw screen while the user has it open (never by itself).
                    androidx.compose.runtime.CompositionLocalProvider(LocalCBoxMachine provides (model.machines?.machineOf(s.id) ?: CBoxMachine.Pc)) {
                    CBoxSessionBody(s, raw, Modifier.fillMaxWidth().weight(1f), terminal = terminal) {
                        Conversation(ui, s, clock, Modifier.fillMaxWidth().weight(1f).hideKeyboardOnTouch(hideKeyboard), model,
                            foreground = foreground, day = day, onTerminal = { if (!s.isComputer && cboxHasRawScreen(model.machines, s.id)) raw.open(s) }, onTree = { treeFocus = null; treeFor = s.id },
                            onEditFiles = { files ->
                                // An edited failed message's files come back as uploaded chips (they are still in PhoneDrop).
                                if (files.isNotEmpty()) attached[s.id] = attached[s.id].orEmpty() + editedFiles(files)
                            })
                        // 1.9.0: a computer session whose PC tab couldn't be matched is read-only.
                        val pcBlock = computerSendBlock(s, ui.store.computerSend)
                        // R1 1.2: what Claude is doing now, pinned above the composer, with Stop (was the in-list spinner
                        // line, the guest's agents band and the top row's Interrupt). No Stop in a chat the user can't write to.
                        val diag = ui.usage?.sessions?.get(s.id)
                        val strip = cboxStripVisible(s)
                        val state: @Composable () -> Unit = {
                            if (cboxSlimStripVisible(s, diag)) CBoxSlimStrip(s, diag!!, account, usageNow) { diagFor = s.id }
                            else if (strip) CBoxStatusStrip(s, clock, turnStart = CBoxStore.turnStart(ui.store.messages(s.id)),
                                agents = maxOf(CBoxTreeLayout.running(ui.store.trees[s.id], s.agentsRunning), liveAgents(s)), offline = offline,
                                onAgents = { treeFocus = null; treeFor = s.id }, skew = ui.store.skew,
                                diag = diag, account = account, usageNow = usageNow, onDiag = { diagFor = s.id })
                        }
                        if (pcBlock != null) CBoxDock { state(); CBoxPcReadOnlyBar(pcBlock) }
                        else Column(Modifier.onFocusChanged { typing = it.hasFocus }) {
                        Composer(s, ui, attached[s.id].orEmpty(), onDraft = { model.setDraft(s.id, it) },
                            onStop = { model.interrupt(s.id) }, onResume = { model.resume(s.id) },
                            onAttach = { attachFor = s.id; picker.launch(arrayOf("*/*")) },
                            onPaste = { take(s.id, it) },
                            onRemoveFile = { key -> drop(s.id, key) },
                            model = model, onRawScreen = if (s.isComputer || !cboxHasRawScreen(model.machines, s.id)) null else ({ raw.open(s) }),
                            onAttachMedia = {
                                attachFor = s.id
                                mediaPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                            },
                            onRetryFile = { key -> retryFile(s.id, key) },
                            canStop = strip && (s.state == CBoxState.Working || s.state == CBoxState.Waiting || cboxPhase(s) == CBoxPhase.Working),
                            stopping = ui.stopping(s.id), state = state) { text, files ->
                            (model.send(s.id, text, files) != null).also { if (it) attached.remove(s.id) }
                        }
                        }
                    }
                    }
                }
            }
        }
    }
        if (home) {
            val (phoneNow, computerNow) = cboxSplitSessions(tabSessions)
            // 12-03: the order is taken when the list opens (or the app comes back) and held while it stays open
            // ([cboxHeldOrder]); the rows' dots, lines and ages still update live.
            val held = remember(foreground) { arrayOfNulls<List<String>>(1) }
            val order = cboxHeldOrder(held[0], (phoneNow + computerNow).map { it.id }).also { held[0] = it }
            val rank = order.withIndex().associate { (i, id) -> id to i }
            val chats = (phoneNow + computerNow).sortedBy { rank[it.id] ?: -1 }
            // Row ages move on while the screen is open (every 30 s; they read in minutes).
            var rowsNow by remember { mutableDoubleStateOf(System.currentTimeMillis() / 1000.0) }
            LaunchedEffect(Unit) { while (true) { delay(SESSION_AGE_TICK_MS); rowsNow = System.currentTimeMillis() / 1000.0 } }
            // R3: while a chat works its row's clock ("Running cargo test · 1m 12s") follows the 1 s tick. Read only by the
            // texts that show it.
            val pcNow: () -> Double = { (if (ticking) maxOf(now, rowsNow) else rowsNow) + skew }
            val needs = chats.any { cboxPhase(it) == CBoxPhase.Waiting }
            // The groups by prompt cache follow the slow tick: a chat turning cold half a minute late is fine.
            val cacheNow = rowsNow + if (ui.usage != null) ui.usageSkew else skew
            SessionsScreen(chats, titles, currentId = open?.id, now = pcNow, busy = { it in ui.busy },
                header = {
                    TopRow(ui, null, null, offline = offline, isRaw = raw::isRaw, pcKeys = false, rawScreen = false, onSessions = {}, actions = actions,
                        onStop = {}, onTree = {}, onHistory = { showHistory = true }, onSettings = null, notify = notify, onNotify = onNotify,
                        usageAlerts = usageAlerts, onUsageAlerts = onUsageAlerts,
                        home = if (ui.link != Link.Live) "Offline, showing the last update" else chatsSubtitle(chats),
                        homeTone = when {
                            ui.link != Link.Live -> HubTone.Warn
                            needs -> HubTone.Warn
                            chats.any(::chatRuns) -> HubTone.Good
                            else -> HubTone.Neutral
                        })
                }, notices = notices,
                agents = { CBoxTreeLayout.running(ui.store.trees[it.id], it.agentsRunning) },
                actions = SessionRowActions(
                    onRename = { showSessions = false; renaming = it },
                    onClose = { model.close(it.id) },
                    onResume = { model.resume(it.id) },
                    // The list stays: the row goes, the undo bar shows over it.
                    onEnd = actions.onEnd,
                ),
                onOpen = { model.select(CBoxTab.Claude(it.id).key); showSessions = false },
                onNew = ::openNew, onBack = { showSessions = false }, machineTag = { s -> model.machines?.tag(s) },
                offline = model.machines?.let { r -> r.offline(reach ?: r.reach.value) }.orEmpty(),
                rowMachine = { s -> model.machines?.machineOf(s.id) ?: CBoxMachine.Pc },
                usage = account, usageNow = usageNow, onUsage = { showUsage = true },
                warm = { chatWarm(it, ui.usage?.sessions?.get(it.id), cacheNow) })
        }
        ui.notice?.let { n ->
            // A stale notice (made while the user was away from this tab) is dropped instead of showing late.
            if (model.isFresh(n)) NoticeToast(n, Modifier.align(Alignment.TopCenter)) { model.dismissNotice(n.id) }
            else LaunchedEffect(n.id) { model.dismissNotice(n.id) }
        }
        // 12-03: "Chat ended · Undo", in thumb reach above the composer / the list's New chat key. Leaving the tab or the
        // app sends the waiting End at once.
        UndoBar(model.undo, foreground, Modifier.align(Alignment.BottomCenter).padding(bottom = 76.dp))
        VoiceListeningCard(local, onCancel = { local.cancel(); localListen = false; heard(null) },
            Modifier.align(Alignment.BottomCenter).padding(bottom = 76.dp))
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
                    onDismissError = model::dismissError,  // no Cancel: swipe down closes it (feedback 2026-11-22)
                    spoken = voiceText)
            }
        }
    } else LaunchedEffect(Unit) { sheetStates.removeState("new"); voiceText = null }
    if (showHistory) {
        ModalBottomSheet(onDismissRequest = { showHistory = false }, containerColor = TermColors.raised) {
            HistorySheet(ui.store.history, load = { model.loadHistory().join() }, onDone = { showHistory = false },
                skew = ui.store.skew) { s ->
                if (s.isArchived) model.unarchive(s.id) else model.select(CBoxTab.Claude(s.id).key)
                showHistory = false
            }
        }
    }
    renaming?.let { s -> RenameDialog(s, onDone = { title -> title?.let { model.rename(s.id, it) }; renaming = null }) }
    diagFor?.let { id ->
        val s = ui.store.sessions[id]
        val d = ui.usage?.sessions?.get(id)
        // The chat or its numbers went away (ended, older pc-agent): the sheet closes.
        if (s == null || d == null) LaunchedEffect(id) { diagFor = null }
        else ModalBottomSheet(onDismissRequest = { diagFor = null }, sheetState = rememberModalBottomSheetState(true),
            containerColor = TermColors.raised) {
            CBoxSessionSheet(titles[id] ?: s.displayTitle, modelEffortWords(modelOf(s, d), s.effort), d, account,
                usageNow, onAccount = { diagFor = null; showUsage = true },
                model = modelEffortWords(modelOf(s, d), ""), modelNote = modelChangeNote(s, ui.sendBlock(s)),
                onModel = {
                    // Claude's own list, as its menu sheet: always the versions this PC has.
                    model.slash.arm(id)
                    if (model.send(id, "/model") != null) diagFor = null else model.slash.disarm(id)
                })
        }
    }
    if (showUsage) {
        if (account?.sevenDay == null) LaunchedEffect(Unit) { showUsage = false }
        else ModalBottomSheet(onDismissRequest = { showUsage = false }, sheetState = rememberModalBottomSheetState(true),
            containerColor = TermColors.raised) {
            CBoxUsageSheet(account, usageNow)
        }
    }
    treeFor?.let { id ->
        ModalBottomSheet(onDismissRequest = { treeFor = null }, containerColor = TermColors.raised) {
            val live = ui.store.sessions[id]?.hooksLive
            CBoxTreeSheet(ui.store.tree(id), now, ui.store.skew, focus = treeFocus,
                tasks = live?.tasks.orEmpty(), tasksRunning = live?.tasksRunning ?: 0) { treeFor = null }
        }
    }
}

// ---- toast (reference app ToastOverlay) ----

/** the reference app's top toast: ✓ + text in a raised capsule; tap or 2 s dismisses it. */
@Composable
private fun NoticeToast(n: CBoxNotice, modifier: Modifier = Modifier, onDismiss: () -> Unit) {
    LaunchedEffect(n.id) { delay(2_000); onDismiss() }
    Row(modifier.padding(top = 6.dp).clip(CircleShape).background(TermColors.raised).clickable(onClick = onDismiss)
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
                   onSessions: () -> Unit, actions: SessionActions, onStop: (CBoxSession) -> Unit, onTree: (CBoxSession) -> Unit,
                   onHistory: () -> Unit, onSettings: (() -> Unit)?, modifier: Modifier = Modifier,
                   notify: Boolean? = null, onNotify: () -> Unit = {}, usageAlerts: Boolean? = null, onUsageAlerts: () -> Unit = {},
                   onDiag: (() -> Unit)? = null, onNew: (() -> Unit)? = null, home: String? = null, homeTone: HubTone = HubTone.Neutral,
                   machine: String? = null) {
    var menu by remember { mutableStateOf(false) }
    val raw = s != null && isRaw(s.id)
    val running = s?.let { CBoxTreeLayout.running(ui.store.trees[it.id], it.agentsRunning) } ?: 0
    val wanted = buildList {
        if (s != null) {
            if (raw) add(TopKey.Back)
            // 12-06 (the user): no Agents key up here any more: the status strip over the composer opens the Agents sheet
            // while agents or background shells run; ⋮ keeps "Agents" for the rest of the time.
            // 1.9.4: PC chats too (every chat is a tab in the PC's WezTerm mux; Show on PC brings that tab up).
            if (pcKeys && s.state.canStop && ui.store.viewerAvailable(s)) add(TopKey.Show)
            // R1 1.2: Stop left this row for the status strip, in thumb reach; the raw screen has no strip, so it keeps one.
            if (raw && (s.state == CBoxState.Working || s.state == CBoxState.Waiting)) add(TopKey.Stop)
        }
        add(TopKey.More)
    }
    val more: @Composable (Set<TopKey>) -> Unit = { moved ->
        Box {
            HubIconButton(Glyphs.More, "More") { menu = true }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, shape = CBoxShape.card, containerColor = TermColors.raisedHigh) {
                // The old status line: `● working · opus/m · ~\proj`.
                // 1.10.1: with the status line's numbers it opens the session sheet.
                if (s != null) MenuStatus(s, onDiag?.let { d -> { menu = false; d() } })
                // 12-03: one tap to a new chat from anywhere in the tab (it was only at the bottom of the Chats list);
                // the first action, under the status line.
                onNew?.let { MenuItem(NEW_CHAT) { menu = false; it() } }
                if (s != null) {
                    // Keys the row had no room for (1.9.1).
                    if (TopKey.Show in moved) MenuItem("Show on PC") { menu = false; actions.onShow(s) }
                    MenuItem(if (running > 0) "Agents · $running running" else "Agents") { menu = false; onTree(s) }
                    if (raw) MenuItem("Back to chat") { menu = false; actions.onRaw(s, false) }
                    else if (rawScreen && s.state.canStop && !s.isComputer) MenuItem("Raw screen") { menu = false; actions.onRaw(s, true) }
                    // Computer sessions (1.9.0): no Rename / raw screen (Show on PC since 1.9.4, End chat since 1.23.0).
                    if (!s.isComputer) MenuItem("Rename") { menu = false; actions.onRename(s) }
                    HorizontalDivider(color = TermColors.rule)
                }
                MenuItem("History") { menu = false; onHistory() }
                // R3 3.7: "needs you" notifications of phone chats (default on); stays open so the switch is seen to flip.
                if (notify != null) MenuSwitch(NOTIFY_WHEN_NEEDED, notify, onNotify)
                // 1.10.2: weekly usage at 80 / 90 / 100 % and the reset (default on).
                if (usageAlerts != null) MenuSwitch(USAGE_ALERTS, usageAlerts, onUsageAlerts)
                onSettings?.takeIf { s != null }?.let { MenuItem("Settings") { menu = false; it() } }
                if (s != null && cboxCanEnd(s)) {
                    HorizontalDivider(color = TermColors.rule)
                    MenuItem("End chat", color = Term.failed) { menu = false; actions.onEnd(s) }
                }
            }
        }
    }
    // No chat on screen (the list of chats, or nothing loaded yet): the tab's own header, like every other tab.
    if (s == null) {
        HubHeader("Claude", modifier, home, homeTone, live = homeTone == HubTone.Good) { more(emptySet()) }
        return
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val moved = topRowOverflow(maxWidth, 0.dp, wanted)
        fun shows(k: TopKey) = k in wanted && k !in moved
        Row(Modifier.fillMaxWidth().padding(start = 2.dp, top = 4.dp, end = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).widthIn(min = SESSION_BUTTON_MIN)) {
                SessionButton(s, title ?: s.displayTitle, onClick = onSessions, offline = offline, machine = machine)
            }
            if (shows(TopKey.Back)) HubIconButton(Glyphs.Message, "Back to chat") { actions.onRaw(s, false) }
            if (shows(TopKey.Show)) HubIconButton(Glyphs.Monitor, "Show on PC") { actions.onShow(s) }
            if (shows(TopKey.Stop)) HubIconButton(Glyphs.Stop, "Stop", enabled = !ui.stopping(s.id), tint = TermColors.accent) { onStop(s) }
            more(moved)
        }
    }
}

/** ⋮'s switch for the "needs you" notifications of chats started from the phone (12-05: no more "done" ones). */
internal const val NOTIFY_WHEN_NEEDED = "Notify when a phone chat needs you"

/** ⋮'s switch for the 1.10.2 weekly usage notifications. */
internal const val USAGE_ALERTS = "Weekly usage alerts"

/** A ⋮ row with an On / Off state; stays open so the switch is seen to flip. */
@Composable
private fun MenuSwitch(label: String, on: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(label, style = Term.body, color = TermColors.text) },
        trailingIcon = {
            Text(if (on) "On" else "Off", style = Term.small.copy(fontWeight = FontWeight.SemiBold),
                color = if (on) TermColors.accent else TermColors.dim)
        }, onClick = onClick,
        modifier = Modifier.heightIn(min = 48.dp).semantics { stateDescription = if (on) "On" else "Off" })
}

/** The top row's keys, right to left in the row's order. */
internal enum class TopKey { Back, Show, Stop, More }

/** The session button's least width, its 16 dp padding included: room for the dot, ▾ and a readable name. */
internal val SESSION_BUTTON_MIN = 136.dp
private val TOP_KEY = 48.dp

/**
 * The keys of [wanted] that move into ⋮ so the session button keeps [SESSION_BUTTON_MIN] in [width] (after the
 * offline [chip], the 4 dp gap and 4 dp end padding): Show on PC first, then Back to chat (⋮ has it anyway). Stop (raw
 * screen only) and ⋮ always stay.
 */
internal fun topRowOverflow(width: Dp, chip: Dp, wanted: List<TopKey>): Set<TopKey> {
    val moved = mutableSetOf<TopKey>()
    fun left() = width - chip - 8.dp - TOP_KEY * (wanted.size - moved.size)
    for (k in listOf(TopKey.Show, TopKey.Back)) {
        if (left() >= SESSION_BUTTON_MIN) break
        if (k in wanted) moved += k
    }
    return moved
}

/**
 * The open tab's state, model and folder at the top of ⋮ (reference app CBoxStatusLine's words). R1 1.4: the dot is the chip's
 * colour (green while working), the model in words ("Opus · high", not `opus/h`).
 */
@Composable
private fun MenuStatus(s: CBoxSession, onClick: (() -> Unit)? = null) {
    Row(Modifier.widthIn(max = 280.dp)
        .then(if (onClick != null) Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = "Chat details", onClick = onClick) else Modifier)
        .padding(horizontal = 16.dp, vertical = 8.dp).semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically) {
        val shown = cboxPhase(s).asState
        if (cboxInBackground(s)) BackgroundDot(8.dp)
        else Box(Modifier.size(8.dp).background(chipDot(shown, false, TermColors.accent, TermColors.bg, TermColors.dim, TermColors.faint).first, CircleShape))
        Spacer(Modifier.width(8.dp))
        // R3: the live line when the PC sends one ("Running cargo test", "Idle · 1 agent running"), else the state word.
        val line = if (s.hooksLive != null) sessionRowLine(s) else null
        val meta = listOf(modelEffortWords(s.model, s.effort), if (s.cwd.isNotEmpty()) shortCwd(s.cwd) else "")
            .filter(String::isNotEmpty).joinToString(" · ")
        if (line != null) {
            // A live line is long: it gets its own row, the model and folder go under it.
            Column {
                Text(line, style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = TermColors.text,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (meta.isNotEmpty()) Text(headClip(meta, 44), style = Term.small, color = TermColors.dim, maxLines = 1)
            }
        } else {
            Text(stateWord(shown), style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = TermColors.text, maxLines = 1)
            if (meta.isNotEmpty()) {
                Spacer(Modifier.width(8.dp))
                // Head truncation like the reference app: the folder's end is the part that tells sessions apart.
                Text(headClip(meta, 34), style = Term.small, color = TermColors.dim, maxLines = 1)
            }
        }
        if (onClick != null) Text("  ›", style = Term.small, color = TermColors.dim)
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

// ---- keys, keyboard ----

/** A 32 dp rounded-square icon key, 48 dp to touch (reference app iconButton, slimmer for the one-row top; 1.9.1: was 42 dp). */
@Composable
private fun ControlKey(icon: CBoxIcon, description: String, tint: Color, enabled: Boolean = true, badge: Int = 0,
                       onClick: () -> Unit) {
    // 12-03: the press shows on the 32 dp key, not on the 48 dp touch box around it.
    val press = rememberPress()
    val shape = RoundedCornerShape(10.dp)
    Box(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).semantics { contentDescription = description; if (!enabled) disabled() }
        .clickable(interactionSource = press, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(32.dp).pressShape(press, shape).background(TermColors.raised, shape), contentAlignment = Alignment.Center) {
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

/**
 * Claude didn't stop on the PC: one message and Try again (R1 1.5; was the PC's sentence + "Close again" here and
 * "Claude didn't stop. Retry close" above the composer). The PC's own reason, when it says more, is behind Details.
 */
@Composable
private fun CloseFailedLine(why: String, busy: Boolean, onRetry: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val extra = why.trim().takeIf { it.isNotEmpty() && !it.startsWith("Couldn't stop Claude on the PC") }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Couldn't end Claude on the PC.", style = Term.small, color = Term.failed, modifier = Modifier.weight(1f))
            if (extra != null) TextKey(if (open) "Hide" else "Details", color = TermColors.dim) { open = !open }
            TextKey("Try again", !busy, color = Term.failed, bold = true, onClick = onRetry)
        }
        if (open && extra != null) Text(extra, style = Term.small, color = TermColors.dim)
    }
}

/** The first load can't reach the PC (R1 1.5): what to check, not the socket error. */
internal const val PC_NOT_ANSWERING = "pc isn't answering. Check that it's awake and pc-agent is running."

/**
 * A whole-screen state (reference app StateView): title, a line of detail, and the one action as a button at most 240 dp wide,
 * centred in the space left.
 */
@Composable
private fun Empty(title: String, detail: String?, action: String?, modifier: Modifier = Modifier, details: String? = null,
                  onAction: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        Text(title, style = Term.strong, color = TermColors.text, textAlign = TextAlign.Center)
        detail?.let { Text(it, style = Term.small, color = TermColors.dim, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp)) }
        // [details]: the raw error, for when the plain words aren't enough.
        details?.takeIf(String::isNotBlank)?.let { raw ->
            TextKey(if (open) "Hide details" else "Details", color = TermColors.dim) { open = !open }
            if (open) Text(raw, style = Term.codeTiny, color = TermColors.dim, textAlign = TextAlign.Center)
        }
        action?.let { Spacer(Modifier.height(20.dp)); Box(Modifier.widthIn(max = 240.dp)) { PrimaryKey(it, onClick = onAction) } }
    }
}
