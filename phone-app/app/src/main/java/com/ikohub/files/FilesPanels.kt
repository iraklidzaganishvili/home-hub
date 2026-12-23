package com.ikohub.files

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.ikohub.PcRoot
import com.ikohub.Transfer
import com.ikohub.ui.HubRefresh
import com.ikohub.ui.HubRefreshGate
import com.ikohub.ui.kit.*
import kotlinx.coroutines.delay

/** What the Files tab can do; the screen wires it to the model, the shots to nothing. */
@Immutable
internal class FilesActions(
    val pickMachine: (FileMachine) -> Unit = {},
    val detail: (FileRow, String?) -> Unit = { _, _ -> },
    val ask: () -> Unit = {},
    val send: () -> Unit = {},
    val transfers: () -> Unit = {},
    val openFile: (Transfer) -> Unit = {},
    val shareFile: (Transfer) -> Unit = {},
    val cancel: (Long) -> Unit = {},
    val retry: (Long) -> Unit = {},
    val dismiss: (Long) -> Unit = {},
    val clear: () -> Unit = {},
)

/** What the middle of the screen shows, with its machine, so a page on its way out still draws its own. [depth] decides which way a folder change slides. */
@Immutable
private data class Page(val browser: FilesBrowser, val path: String?, val find: Boolean, val depth: Int) {
    val key get() = if (find) "${browser.machine.id}|find" else pageKey(browser, path)
}

private fun pageKey(browser: FilesBrowser, path: String?) = "${browser.machine.id}|at:${path.orEmpty()}"

/** Room under every list for the Send button and the transfer strip, which float: the list never moves for them. */
private val ListPadding = PaddingValues(start = HubSpace.gutter, end = HubSpace.gutter, top = 2.dp, bottom = 104.dp)

/** [typing] = the keyboard is up: the title and machines give their room to the results. */
@Composable
internal fun FilesContent(browser: FilesBrowser, status: Map<FileMachine, Reachability>, transfers: State<List<Transfer>>,
    gate: HubRefreshGate, foreground: Boolean, act: FilesActions, typing: Boolean, onArch: Boolean) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val state = status[browser.machine] ?: Reachability.Unknown
    val anyTransfer by remember(transfers) { derivedStateOf { transfers.value.isNotEmpty() } }
    val again: () -> Unit = remember(gate) { { gate.pull(scope) } }
    Box(Modifier.fillMaxSize().imePadding()) {
        Column(Modifier.fillMaxSize()) {
            AnimatedVisibility(!typing, enter = expandVertically(HubMotion.move()) + fadeIn(HubMotion.fade()),
                exit = shrinkVertically(HubMotion.move()) + fadeOut(HubMotion.fadeOut())) {
                Column {
                    HubHeader("Files", subtitle = machineWords(browser.machine, state, onArch), tone = state.tone) {
                        if (anyTransfer) HubIconButton(Glyphs.Swap, "Transfers", onClick = act.transfers)
                    }
                    MachineSegments(browser.machine, status, Modifier.padding(horizontal = HubSpace.gutter)) { focus.clearFocus(); act.pickMachine(it) }
                }
            }
            val find = browser.text.isNotBlank()
            val path = browser.location
            FinderBar(browser, act.ask)
            CrumbArea(browser, path.takeIf { !find })
            val saved = rememberSaveableStateHolder()
            val open: (String) -> Unit = remember(browser) { { target -> saved.removeState(pageKey(browser, target)); focus.clearFocus(); browser.cancelAsk(); browser.open(target) } }
            HubRefresh(gate, Modifier.fillMaxWidth().weight(1f), enabled = foreground) {
                AnimatedContent(Page(browser, path, find, if (path == null) 0 else browser.crumbs(path).size.coerceAtLeast(1)),
                    Modifier.fillMaxSize(), contentKey = Page::key, label = "page",
                    transitionSpec = {
                        if (initialState.find || targetState.find || initialState.browser !== targetState.browser || initialState.depth == targetState.depth) fadeIn(HubMotion.fade()) togetherWith fadeOut(HubMotion.fadeOut())
                        else {
                            val way = if (targetState.depth > initialState.depth) 1 else -1
                            slideInHorizontally(HubMotion.move()) { way * it / 4 } + fadeIn(HubMotion.fade()) togetherWith
                                slideOutHorizontally(HubMotion.move()) { -way * it / 4 } + fadeOut(HubMotion.fadeOut())
                        }
                    }) { page ->
                    saved.SaveableStateProvider(page.key) {
                        val own = page.browser
                        val error = own.error.takeIf { page.path == own.location }
                        val answers = status[own.machine] ?: Reachability.Unknown
                        when {
                            page.find -> FindPage(own, act, open)
                            page.path == null -> HomePage(own, answers, error, act, open, again)
                            else -> FolderPage(own, page.path, answers, error, act, open, again)
                        }
                    }
                }
            }
        }
        AnimatedVisibility(!typing, Modifier.align(Alignment.BottomCenter), enter = fadeIn(HubMotion.fade()), exit = fadeOut(HubMotion.fadeOut())) {
            Dock(browser.machine, transfers, browser.look, act)
        }
    }
}

// ---------------------------------------------------------------- top

private val Reachability.tone get() = when (this) {
    Reachability.Online -> HubTone.Good
    Reachability.Offline -> HubTone.Bad
    Reachability.Unknown -> HubTone.Neutral
}

internal fun machineWords(machine: FileMachine, state: Reachability, onArch: Boolean) = when (state) {
    Reachability.Online -> if (machine == FileMachine.Pc) "pc is online, on ${if (onArch) "Arch" else "Windows"}" else "${machine.label} is online"
    Reachability.Offline -> "${machine.label} isn't answering"
    Reachability.Unknown -> "Checking ${machine.label}…"
}

/** The kit's segmented control with a dot per machine: who answers shows before anything is tapped. */
@Composable
private fun MachineSegments(selected: FileMachine, status: Map<FileMachine, Reachability>, modifier: Modifier = Modifier, onSelect: (FileMachine) -> Unit) {
    val c = MaterialTheme.colorScheme
    BoxWithConstraints(modifier.fillMaxWidth().height(44.dp).clip(HubShape.pill).background(c.surfaceContainer).padding(4.dp)) {
        val each = maxWidth / FileMachine.entries.size
        val x = animateDpAsState(each * selected.ordinal, HubMotion.move(), label = "machine")
        Box(Modifier.offset { IntOffset(x.value.roundToPx(), 0) }.width(each).fillMaxHeight().clip(HubShape.pill).background(c.primaryContainer))
        Row(Modifier.fillMaxSize()) {
            for (machine in FileMachine.entries) {
                val on = machine == selected
                val state = status[machine] ?: Reachability.Unknown
                val ink by animateColorAsState(if (on) c.onPrimaryContainer else c.onSurfaceVariant, HubMotion.fade(), label = "machineInk")
                Row(Modifier.width(each).fillMaxHeight().clip(HubShape.pill).selectable(on, role = Role.Tab) { onSelect(machine) }
                    .semantics { stateDescription = when (state) { Reachability.Online -> "online"; Reachability.Offline -> "offline"; Reachability.Unknown -> "checking" } },
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    HubDot(state.tone, size = 7.dp)
                    Spacer(Modifier.width(7.dp))
                    Text(machine.label, style = MaterialTheme.typography.labelLarge, color = ink, maxLines = 1)
                }
            }
        }
    }
}

/** One field for both ways to find a file: names as you type, or Sonnet with the same words. */
@Composable
private fun FinderBar(browser: FilesBrowser, onAsk: () -> Unit) {
    val focus = LocalFocusManager.current
    val requester = remember { FocusRequester() }
    var describe by remember(browser) { mutableStateOf(false) }
    val looking = browser.ask is Ask.Looking
    val path = browser.location
    Row(Modifier.fillMaxWidth().padding(horizontal = HubSpace.gutter, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        HubField(browser.text, { describe = false; browser.type(it) },
            when {
                describe -> "Describe the file"
                path != null -> "Find in ${browser.crumbs(path).lastOrNull()?.name ?: "this folder"}"
                else -> "Find a file"
            },
            Modifier.weight(1f).focusRequester(requester), icon = Glyphs.Search, enabled = !looking,
            keyboard = KeyboardOptions(imeAction = ImeAction.Search), actions = KeyboardActions(onSearch = { focus.clearFocus() }),
            trailing = if (browser.text.isEmpty()) null else { {
                HubIconButton(Glyphs.Close, "Clear", Modifier.width(40.dp)) { browser.cancelAsk(); browser.type("") }
            } })
        Spacer(Modifier.width(HubSpace.s))
        val c = MaterialTheme.colorScheme
        val ready = browser.text.isNotBlank() && !looking
        val fill by animateColorAsState(if (ready) c.primaryContainer else c.surfaceContainerHigh, HubMotion.fade(), label = "ask")
        val ink = if (looking) c.onSurfaceVariant.copy(alpha = 0.5f) else if (ready) c.onPrimaryContainer else c.primary
        Row(Modifier.height(48.dp).hubPress(HubShape.pill, !looking, label = "Ask Sonnet") {
            if (ready) onAsk() else { describe = true; requester.requestFocus() }
        }.background(fill).padding(start = 13.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(Glyphs.Sparkles, ink, 19.dp)
            Spacer(Modifier.width(6.dp))
            Text("Ask", style = MaterialTheme.typography.labelLarge, color = ink, maxLines = 1)
        }
    }
}

/** The breadcrumb line folds away on the first page and during a search. */
@Composable
private fun CrumbArea(browser: FilesBrowser, path: String?) {
    val last = remember(browser) { arrayOfNulls<String>(1) }
    if (path != null) last[0] = path
    AnimatedVisibility(path != null, enter = expandVertically(HubMotion.move()) + fadeIn(HubMotion.fade()),
        exit = shrinkVertically(HubMotion.move()) + fadeOut(HubMotion.fadeOut())) {
        val shown = path ?: last[0] ?: return@AnimatedVisibility
        CrumbBar(browser.crumbs(shown), browser.look, browser.machine.label) { browser.open(it) }
    }
}

// ---------------------------------------------------------------- pages

/** A first load that takes longer than a blink shows the shape of what is coming. */
@Composable
private fun Late(content: @Composable () -> Unit) {
    var on by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(140); on = true }
    if (on) content()
}

@Composable
private fun RowsSkeleton(count: Int) = Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    repeat(count) { HubSkeleton(Modifier.fillMaxWidth().height(58.dp).graphicsLayer { alpha = 1f - it * 0.1f }, HubShape.well) }
}

/** Nothing of this place is on the phone and it can't be fetched. */
@Composable
private fun Trouble(machine: FileMachine, state: Reachability, error: String, what: String, again: () -> Unit) {
    if (state == Reachability.Offline) HubEmpty(Glyphs.WifiOff, "${machine.label} isn't answering", tone = HubTone.Bad,
        text = if (machine == FileMachine.Pc) "The PC may be off, asleep or restarting. This page fills in when it's back." else "This page fills in when it's back.",
        action = "Try again", onAction = again)
    else HubEmpty(Glyphs.Error, "Couldn't open $what", text = error, tone = HubTone.Bad, action = "Try again", onAction = again)
}

private fun LazyListScope.notice(error: String?, again: () -> Unit) {
    if (error != null) item("error", "notice") {
        HubNotice("$error Showing the last list.", hubItem().padding(bottom = HubSpace.m), action = "Retry", onAction = again)
    }
}

private fun dimmed(error: String?) = if (error == null) Modifier else Modifier.graphicsLayer { alpha = 0.5f }

private fun LazyListScope.title(key: String, text: String, count: Int? = null, first: Boolean = false, busy: Boolean = false) = item(key, "title") {
    Row(hubItem().padding(top = if (first) 0.dp else 20.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        HubSection(text, Modifier.weight(1f), count)
        if (busy) { HubDot(HubTone.Accent, live = true); Text("Searching", Modifier.padding(start = 7.dp, end = 4.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

private fun LazyListScope.fileRows(prefix: String, browser: FilesBrowser, rows: List<FileRow>, modifier: Modifier, act: FilesActions, open: (String) -> Unit) =
    itemsIndexed(rows, key = { _, row -> prefix + row.entry.path }, contentType = { _, _ -> "file" }) { index, row ->
        EntryRow(browser.files, row, RowPlace.of(index, rows.size), hubItem(modifier)) { if (row.entry.isDir) open(row.entry.path) else act.detail(row, null) }
    }

private fun LazyListScope.quiet(key: String, text: String) = item(key, "quiet") {
    Text(text, hubItem().padding(horizontal = 4.dp, vertical = 10.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun anyOf(names: List<String>) = when (names.size) {
    0 -> "the shared folders"
    1 -> names[0]
    else -> names.dropLast(1).joinToString(", ") + " or " + names.last()
}

@Composable
private fun HomePage(browser: FilesBrowser, state: Reachability, error: String?, act: FilesActions, open: (String) -> Unit, again: () -> Unit) {
    val home = browser.home
    Crossfade(if (home != null) 2 else if (error != null) 1 else 0, animationSpec = HubMotion.fade(), label = "home") { phase ->
        if (phase == 1) Trouble(browser.machine, state, error ?: return@Crossfade, "the shared folders", again)
        if (phase == 0) Late {
            Column(Modifier.padding(horizontal = HubSpace.gutter, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(HubSpace.s)) {
                repeat(2) { Row(horizontalArrangement = Arrangement.spacedBy(HubSpace.s)) { repeat(3) { HubSkeleton(Modifier.weight(1f).height(78.dp)) } } }
                Spacer(Modifier.height(HubSpace.l))
                RowsSkeleton(4)
            }
        }
        if (phase != 2 || home == null) return@Crossfade
        val drop = home.roots.firstOrNull { it.name.equals(browser.machine.drop, true) }
        val folders = home.roots.filter { !it.drive && it != drop }
        val tiles = folders.takeIf { it.size > 1 }.orEmpty()
        val rows = (if (tiles.isEmpty()) folders else emptyList()) + listOfNotNull(drop) + home.roots.filter(PcRoot::drive)
        LazyColumn(Modifier.fillMaxSize(), contentPadding = ListPadding) {
            notice(error, again)
            val dim = dimmed(error)
            if (home.legacy) {
                item("legacy", "notice") {
                    HubNotice("Only PhoneDrop shows until the PC's agent is updated.", hubItem(), HubTone.Info)
                }
                title("t-drop", browser.machine.drop, home.drop.size)
                if (home.drop.isEmpty()) quiet("drop-none", "Nothing in it yet.")
                fileRows("d:", browser, home.drop, dim, act, open)
                return@LazyColumn
            }
            if (home.roots.isEmpty()) return@LazyColumn item("none", "empty") {
                HubEmpty(Glyphs.Folder, "No shared folders", hubItem(), "Nothing on ${browser.machine.label} is shared with the phone yet.")
            }
            if (tiles.isNotEmpty()) item("tiles", "tiles") { PlaceTiles(tiles, hubItem(dim).padding(top = 2.dp, bottom = HubSpace.s), open) }
            itemsIndexed(rows, key = { _, root -> "r:${root.path}" }, contentType = { _, _ -> "place" }) { index, root ->
                PlaceRow(root, RowPlace.of(index, rows.size), root == drop, hubItem(dim)) { open(root.path) }
            }
            title("t-recent", "Recent")
            val recent = home.recent
            if (recent == null) item("recent-wait", "skeleton") { Box(hubItem()) { Late { RowsSkeleton(3) } } }
            else if (recent.isEmpty()) quiet("recent-none", "No files in ${anyOf(recentPlaces(home.roots).map(PcRoot::name))} yet.")
            else fileRows("n:", browser, recent, dim, act, open)
        }
    }
}

@Composable
private fun FolderPage(browser: FilesBrowser, path: String, state: Reachability, error: String?, act: FilesActions, open: (String) -> Unit, again: () -> Unit) {
    val folder = browser.folders[path]
    Crossfade(if (folder != null) 2 else if (error != null) 1 else 0, animationSpec = HubMotion.fade(), label = "folder") { phase ->
        if (phase == 1) Trouble(browser.machine, state, error ?: return@Crossfade, browser.crumbs(path).lastOrNull()?.name ?: "this folder", again)
        if (phase == 0) Late { Column(Modifier.padding(horizontal = HubSpace.gutter)) { RowsSkeleton(8) } }
        if (phase != 2 || folder == null) return@Crossfade
        val dim = dimmed(error)
        if (browser.look.grid) LazyVerticalGrid(GridCells.Adaptive(100.dp), Modifier.fillMaxSize(), contentPadding = ListPadding,
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (error != null) item("error", { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }, "notice") {
                HubNotice("$error Showing the last list.", action = "Retry", onAction = again)
            }
            items(folder.rows, key = { it.entry.path }, contentType = { "tile" }) { row ->
                EntryTile(browser.files, row.entry, dim.animateItem(HubMotion.fade(), HubMotion.move(), HubMotion.fadeOut())) {
                    if (row.entry.isDir) open(row.entry.path) else act.detail(row, null)
                }
            }
        } else LazyColumn(Modifier.fillMaxSize(), contentPadding = ListPadding) {
            notice(error, again)
            if (folder.rows.isEmpty()) item("empty", "empty") { HubEmpty(Glyphs.Folder, "This folder is empty", hubItem()) }
            fileRows("", browser, folder.rows, dim, act, open)
            if (folder.truncated) quiet("more", "These are the first ${folder.rows.size}. Type a name above to find the rest.")
        }
    }
}

/** Sonnet's answer first (when asked), then the names that match, then the way to ask. */
@Composable
private fun FindPage(browser: FilesBrowser, act: FilesActions, open: (String) -> Unit) {
    val ask = browser.ask
    val hits = browser.hits
    val rows = hits?.rows.orEmpty()
    val list = rememberLazyListState()
    val focus = LocalFocusManager.current
    LaunchedEffect(list) { snapshotFlow { list.isScrollInProgress }.collect { if (it) focus.clearFocus() } }
    // The answer comes in above what he is reading: go to it.
    LaunchedEffect(ask) { if (ask !is Ask.Idle) list.animateScrollToItem(0) }
    LazyColumn(Modifier.fillMaxSize(), list, contentPadding = ListPadding) {
        when (ask) {
            Ask.Idle -> {}
            is Ask.Looking -> item("ask", "ask") { LookingCard(browser.machine, ask, browser::cancelAsk, hubItem()) }
            is Ask.Failed -> item("ask", "ask") { HubNotice(ask.message, hubItem(), action = "Try again", onAction = act.ask) }
            is Ask.Picks -> if (ask.picks.isEmpty()) item("ask", "ask") {
                HubEmpty(Glyphs.Search, "Sonnet found nothing like that", hubItem(),
                    ask.note ?: "Say it another way, or look through the folders yourself.", action = "Browse folders", onAction = { browser.open(null) })
            } else {
                title("t-picks", if (ask.picks.size == 1) "Sonnet's pick" else "Sonnet's picks", first = true)
                itemsIndexed(ask.picks, key = { _, pick -> "p:${pick.row.entry.path}" }, contentType = { _, _ -> "pick" }) { index, pick ->
                    EntryRow(browser.files, pick.row, RowPlace.of(index, ask.picks.size), hubItem(), why = pick.why) { act.detail(pick.row, pick.why) }
                }
            }
        }
        if (hits == null) return@LazyColumn
        val alone = ask is Ask.Idle
        // Sonnet's words are a description; that no file is named so is no news.
        if (rows.isNotEmpty() || alone) title("t-hits", if (rows.isEmpty() && hits.done) "No names match" else "Names that match", rows.size.takeIf { hits.done && it > 0 },
            first = alone, busy = !hits.done)
        hits.error?.let { message -> item("hits-error", "notice") { HubNotice(message, hubItem().padding(bottom = HubSpace.s)) } }
        fileRows("h:", browser, rows, Modifier, act, open)
        if (hits.done && hits.truncated) quiet("more", "There are more. Type a longer part of the name.")
        if (alone) item("ask-offer", "ask") {
            PictureRow("Ask Sonnet to look for it", "Say what it is or when you got it", RowPlace.Only,
                hubItem().padding(top = if (rows.isEmpty()) 0.dp else HubSpace.m), act.ask, chevron = true) { HubTile(Glyphs.Sparkles, HubTone.Accent, 44.dp) }
        }
    }
}

@Composable
private fun LookingCard(machine: FileMachine, ask: Ask.Looking, onCancel: () -> Unit, modifier: Modifier) {
    HubCard(modifier, padding = 0.dp) {
        Row(Modifier.padding(start = 12.dp, end = 6.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            HubTile(Glyphs.Sparkles, HubTone.Accent, 44.dp)
            Column(Modifier.weight(1f).padding(start = HubSpace.m)) {
                Text("Sonnet is looking on ${machine.label}", style = MaterialTheme.typography.bodyLarge, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
                Elapsed(ask.since)
            }
            HubTextButton("Cancel", onClick = onCancel)
        }
        LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp), color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest)
    }
}

/** An answer takes 2 to 5 s: no counter for that, only a word when it takes longer. Its own composable, so only this text recomposes. */
@Composable
private fun Elapsed(since: Long) {
    val seconds by produceState(0L, since) { while (true) { value = ((System.currentTimeMillis() - since) / 1000).coerceAtLeast(0); delay(1000) } }
    Text(lookingWords(seconds), Modifier.padding(top = 1.dp), style = HubType.meta, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

internal fun lookingWords(seconds: Long) = when {
    seconds < 2 -> "Reading the file names"
    seconds < 8 -> "Picking the likely ones"
    else -> "Slower than usual, $seconds s so far"
}

// ---------------------------------------------------------------- places

@Composable
private fun PlaceTiles(roots: List<PcRoot>, modifier: Modifier, open: (String) -> Unit) {
    val columns = if (roots.size == 2 || roots.size == 4) 2 else 3
    Column(modifier, verticalArrangement = Arrangement.spacedBy(HubSpace.s)) {
        roots.chunked(columns).forEach { line ->
            Row(horizontalArrangement = Arrangement.spacedBy(HubSpace.s)) {
                line.forEach { root ->
                    Column(Modifier.weight(1f).hubPress(HubShape.card) { open(root.path) }.background(MaterialTheme.colorScheme.surfaceContainer)
                        .heightIn(min = 78.dp).padding(horizontal = 14.dp, vertical = 13.dp)) {
                        Glyph(placeGlyph(root), MaterialTheme.colorScheme.primary, 22.dp)
                        Spacer(Modifier.height(9.dp))
                        Text(root.name, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
                repeat(columns - line.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

private fun placeGlyph(root: PcRoot): Glyphs = when {
    root.drive -> Glyphs.Drive
    else -> when (root.name.lowercase()) {
        "desktop" -> Glyphs.Monitor
        "documents" -> Glyphs.FileText
        "downloads" -> Glyphs.Download
        "pictures" -> Glyphs.Image
        "videos" -> Glyphs.Video
        "music" -> Glyphs.Music
        "phonedrop", "home hub drop" -> Glyphs.Phone
        "saved" -> Glyphs.Star
        else -> Glyphs.Folder
    }
}

@Composable
private fun PlaceRow(root: PcRoot, place: RowPlace, drop: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val free = root.free
    val total = root.total
    PictureRow(root.name, when {
        drop -> "What the phone sends"
        free != null && total != null && total > 0 -> "${formatSize(free)} free of ${formatSize(total)}"
        else -> ""
    }, place, modifier, onClick, chevron = true) { HubTile(placeGlyph(root), HubTone.Accent, 44.dp) }
}
