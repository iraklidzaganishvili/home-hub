package com.ikohub.mail

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.ikohub.HubConfig
import com.ikohub.ui.HubRefresh
import com.ikohub.ui.kit.*
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

private const val MailRefreshMs = 30_000L

/** What needs the user first, everything else a tap away; tap an email to read it. */
@Composable
internal fun MailScreen(config: HubConfig, foreground: Boolean) = MailScreen(remember(config) { MailViews.of(config) }, foreground)

@Composable
internal fun MailScreen(views: MailViews, foreground: Boolean) {
    var filter by rememberSaveable { mutableStateOf(MailFilter.Important) }
    var before by rememberSaveable { mutableStateOf(MailFilter.Important) } // the chip to go back to when a search closes
    var searching by rememberSaveable { mutableStateOf(false) }
    var typed by rememberSaveable { mutableStateOf("") }
    var words by rememberSaveable { mutableStateOf("") }
    var open by rememberSaveable { mutableStateOf<Long?>(null) }
    val chipScroll = rememberScrollState()
    var focusSearch by remember { mutableStateOf(false) }
    val asked by MailAlerts.openMail.collectAsState()
    LaunchedEffect(asked) {
        val id = asked ?: return@LaunchedEffect
        open = id.takeIf { it != MailAlerts.LIST }
        if (open == null) {
            // A search or another chip may not have the new emails in it.
            searching = false; typed = ""; words = ""; filter = MailFilter.Important
            views.of(MailFilter.Important, "").list.requestScrollToItem(0)
        }
        MailAlerts.openMail.value = null
    }
    LaunchedEffect(typed) { if (typed.trim() != words) { delay(350); words = typed.trim() } }

    val view = remember(views, filter, words) { views.of(filter, words) }
    LaunchedEffect(view, foreground) {
        // Back after a while: the top is what he came for, not the place he left.
        if (foreground && open == null && view.loadedAt?.let { Duration.between(it, views.clock()).toMinutes() >= 10 } == true) view.list.requestScrollToItem(0)
        while (foreground) { views.reload(view); views.tick++; delay(MailRefreshMs) }
    }
    val older by remember(view) { derivedStateOf { view.wantsOlder() } }
    LaunchedEffect(view, older, view.page?.next) {
        // One frame first: right after a page arrives the list has not been laid out with it yet.
        if (older) { withFrameNanos { }; if (view.wantsOlder()) view.older() }
    }

    // While he types, the last hits stay until the new ones are there; a chip switches at once.
    var shown by remember(views) { mutableStateOf(view) }
    LaunchedEffect(view) {
        if (view.words.isNotEmpty() && view.filter == shown.filter) snapshotFlow { view.page != null || view.problem != null }.first { it }
        shown = view
    }

    fun closeSearch() { searching = false; typed = ""; words = ""; filter = before }

    AnimatedContent(open, Modifier.fillMaxSize(), transitionSpec = { sharedAxis(forward = targetState != null) }, label = "mail") { id ->
        if (id != null) {
            BackHandler(enabled = open != null) { open = null }
            MailReader(views, id) { open = null }
        } else Column(Modifier.fillMaxSize().imePadding()) {
            BackHandler(enabled = searching) { closeSearch() }
            AnimatedContent(searching, transitionSpec = { fadeIn(HubMotion.fade()) togetherWith fadeOut(HubMotion.fadeOut()) using SizeTransform(clip = false) },
                contentAlignment = Alignment.CenterStart, label = "header") { on ->
                if (on) SearchBar(typed, focusSearch, { focusSearch = false }, { typed = it.take(200) }, ::closeSearch)
                else MailHeader(views, shown) { before = filter; filter = MailFilter.All; focusSearch = true; searching = true }
            }
            Chips(views, shown, filter, chipScroll) { filter = it }
            AnimatedContent(shown, Modifier.weight(1f), transitionSpec = { fadeIn(HubMotion.fade()) togetherWith fadeOut(HubMotion.fadeOut()) },
                contentKey = { it.filter to it.words.isEmpty() }, label = "list") { pane ->
                MailPane(views, pane, foreground, waiting = pane !== view, onAll = { filter = MailFilter.All }) { open = it }
            }
        }
    }
}

/** Forward the reader comes in from the right over the list; back it leaves the same way. */
private fun sharedAxis(forward: Boolean): ContentTransform {
    val way = if (forward) 1 else -1
    return (slideInHorizontally(HubMotion.move()) { way * it / 7 } + fadeIn(HubMotion.fade())) togetherWith
        (slideOutHorizontally(HubMotion.move()) { -way * it / 7 } + fadeOut(HubMotion.fadeOut()))
}

@Composable
private fun MailHeader(views: MailViews, view: MailView, onSearch: () -> Unit) {
    views.tick // the minutes in the line below
    val now = views.clock()
    val needs = views.needs(view)
    // The trouble line says it when it is late, the list itself when nothing needs him.
    val checked = if (view.problem == null && staleNotice(view.page?.lastOk, now) == null) checkedAgo(view.page?.lastOk, now) else null
    val needing = needs?.takeUnless { it == 0 && view.triage }?.let { when (it) { 0 -> "Nothing needs you"; 1 -> "1 needs you"; else -> "$it need you" } }
    // An empty line, not none, while loading: the header must not grow when the first answer comes.
    HubHeader("Mail", subtitle = listOfNotNull(needing, views.unsorted().takeIf { it > 0 }?.let { "$it not sorted yet" }, checked).joinToString(" · ").replaceFirstChar(Char::uppercase).ifEmpty { " " }) {
        HubIconButton(Glyphs.Search, "Search mail", onClick = onSearch)
    }
}

@Composable
private fun SearchBar(typed: String, focus: Boolean, onFocused: () -> Unit, onType: (String) -> Unit, onClose: () -> Unit) {
    val field = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { if (focus) { field.requestFocus(); onFocused() } }
    Row(Modifier.fillMaxWidth().heightIn(min = 63.dp).padding(start = 6.dp, end = HubSpace.gutter), verticalAlignment = Alignment.CenterVertically) {
        HubIconButton(Glyphs.ArrowLeft, "Close search", onClick = onClose)
        HubField(typed, onType, "Search all mail", Modifier.weight(1f).focusRequester(field), keyboard = KeyboardOptions(imeAction = ImeAction.Search),
            actions = KeyboardActions(onSearch = { keyboard?.hide() }),
            trailing = if (typed.isEmpty()) null else ({ HubIconButton(Glyphs.Close, "Clear", Modifier.size(44.dp)) { onType("") } }))
    }
}

@Composable
private fun Chips(views: MailViews, view: MailView, selected: MailFilter, scroll: ScrollState, onSelect: (MailFilter) -> Unit) {
    val needs = views.needs(view)
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = HubSpace.gutter, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(HubSpace.s)) {
        MailFilter.entries.forEach { HubChip(it.label, it == selected, count = needs.takeIf { _ -> it == MailFilter.Important }) { onSelect(it) } }
    }
}

/** One list with its trouble line above it. */
@Composable
private fun MailPane(views: MailViews, view: MailView, foreground: Boolean, waiting: Boolean, onAll: () -> Unit, onOpen: (Long) -> Unit) {
    val keyboard = LocalSoftwareKeyboardController.current
    if (view.words.isNotEmpty()) LaunchedEffect(view) { snapshotFlow { view.list.isScrollInProgress }.collect { if (it) keyboard?.hide() } }
    val offline = view.problem != null && view.page != null
    Column(Modifier.fillMaxSize()) {
        if (view.page != null) TroubleLine(views, view)
        val shade = animateFloatAsState(if (offline || waiting) 0.6f else 1f, HubMotion.fade(), label = "shade")
        HubRefresh(view.gate, Modifier.fillMaxWidth().weight(1f), enabled = foreground) {
            MailList(view, Modifier.graphicsLayer { alpha = shade.value }, onAll, if (view.triage) views.unsorted() else 0, onOpen)
        }
    }
}

@Composable
private fun TroubleLine(views: MailViews, view: MailView) {
    views.tick
    val now = views.clock()
    val problem = view.problem
    val stale = staleNotice(view.page?.lastOk, now)
    val scope = rememberCoroutineScope()
    val place = Modifier.padding(horizontal = HubSpace.gutter, vertical = 6.dp)
    when {
        problem != null -> HubNotice(problem + (view.loadedAt?.let { " Showing mail from ${mailTime(it, now)}." } ?: ""), place, action = "Retry") { view.gate.pull(scope) }
        stale != null -> HubNotice(stale, place, HubTone.Warn)
    }
}
