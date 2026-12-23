package com.ikohub.machines

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.PcHost
import com.ikohub.attempt
import com.ikohub.control.PowerAction
import com.ikohub.control.PowerSheet
import com.ikohub.control.WakeWindowMs
import com.ikohub.control.power
import com.ikohub.control.powerActions
import com.ikohub.control.wakePc
import com.ikohub.ui.HubClock
import com.ikohub.ui.live
import com.ikohub.term.ConsoleScreen
import com.ikohub.ui.HubRefresh
import com.ikohub.ui.HubRefreshGate
import com.ikohub.ui.kit.*
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val MachinesRefreshMs = 5_000L

/** What can be done from this tab; the screens only call these. */
@Stable
internal class MachineActions(val open: (String) -> Unit = {}, val terminal: (String) -> Unit = {}, val remote: () -> Unit = {},
    val power: () -> Unit = {}, val wake: () -> Unit = {}, val retry: () -> Unit = {},
    /** Asks first ([UpdateSheet]); nothing starts by this alone. */
    val update: (String) -> Unit = {}, val check: (String) -> Unit = {})

/** Waking the PC: [waking] until it answers or two minutes passed; [message] says how it went. [power]: how the last power choice goes. */
internal data class WakeState(val waking: Boolean = false, val message: String? = null, val power: String? = null)

/** Shown while the tab is visible; the poll loop ends when this leaves composition or the app pauses. */
@Composable
internal fun MachinesScreen(config: HubConfig, foreground: Boolean) {
    val api = remember(config) { MachinesApi(config) }
    val store = MachinesStore.of(config)
    val side by PcHost.side.collectAsState()
    val updatesApi = remember(config) { UpdatesApi(config) }
    val updates = UpdatesStore.of(config)
    val bases = remember(config, side) { updatesBases(config, side) }
    val waiting = remember(updates.snapshot, bases) { updatesUi(updates.snapshot, bases.keys) }
    val restarting = waiting.pc?.restarting == true
    val clock = remember { HubClock() }
    val context = LocalContext.current
    val ui = remember(store.snapshot, side, restarting) { machinesUi(store.snapshot, side, restarting) }
    val shell = LocalHubShell.current
    val scope = rememberCoroutineScope()
    // Where the tab is: the list, one machine ("m:id") or its terminal ("t:id"). A terminal goes back to where it was opened.
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    var terminal by rememberSaveable { mutableStateOf<String?>(null) }
    var power by remember { mutableStateOf(false) }
    var wake by remember { mutableStateOf(WakeState()) }
    val listState = rememberLazyListState()

    // One reload for the 5 s loop and the pull: a pull never restarts the loop or overlaps a fetch.
    val gate = remember(api) { HubRefreshGate { store.refresh(api) } }
    val polling = foreground && terminal == null
    LaunchedEffect(api, polling) {
        while (polling) {
            gate.reload()
            delay(MachinesRefreshMs)
        }
    }
    LaunchedEffect(polling) { while (polling) { clock.now = Instant.now(); delay(1_000) } }

    // Which machine's update is being confirmed. Each machine is asked on its own: a closed laptop only times out.
    var asking by rememberSaveable { mutableStateOf<String?>(null) }
    bases.forEach { (id, base) ->
        key(id) {
            val often = updates.busy(id) || asking == id
            LaunchedEffect(updatesApi, base, polling, often) {
                while (polling) {
                    updates.refresh(id) { updatesApi.status(base) }
                    delay(if (often) UpdatesBusyMs else UpdatesRefreshMs)
                }
            }
            // Done or no longer due: the notification must not wait for the next background check to go.
            val over = waiting.of(id)?.live == true && updates.snapshot.of(id).status?.notice == null
            LaunchedEffect(over) { if (over) attempt { UpdateAlerts.takeBack(context, id) } }
        }
    }
    val tapped by UpdateAlerts.openMachine.collectAsState()
    LaunchedEffect(tapped) {
        val id = tapped ?: return@LaunchedEffect
        terminal = null
        detail = id
        UpdateAlerts.openMachine.value = null
    }
    LaunchedEffect(ui.pc.mode) { if (ui.pc.mode == PcMode.On) wake = WakeState() }
    LaunchedEffect(wake.power) { if (wake.power != null) { delay(PowerWordsMs); wake = wake.copy(power = null) } }
    LaunchedEffect(wake.waking) {
        if (!wake.waking) return@LaunchedEffect
        delay(WakeWindowMs)
        wake = WakeState(message = "It didn't wake up. You can try again.")
    }

    val actions = remember(config, shell, gate, bases) {
        MachineActions(open = { detail = it }, terminal = { terminal = it }, remote = shell.openRemote, power = { power = true },
            wake = {
                wake = WakeState(waking = true)
                scope.launch {
                    // The wake packet is sent by laptop.
                    wakePc(config, HubApi(config)).onFailure { wake = WakeState(message = "Couldn't send the wake signal. laptop has to be on for it.") }
                }
            },
            retry = { gate.pull(scope) }, update = { asking = it },
            check = { id -> bases[id]?.let { base -> UpdatesStore.scope.launch { updates.check(id) { updatesApi.check(base) } } } })
    }

    val route = terminal?.let { "t:$it" } ?: detail?.let { "m:$it" } ?: ""
    BackHandler(route.isNotEmpty()) { if (terminal != null) terminal = null else detail = null }
    AnimatedContent(route, transitionSpec = {
        fun depth(r: String) = if (r.isEmpty()) 0 else if (r.startsWith("m:")) 1 else 2
        val way = if (depth(targetState) >= depth(initialState)) 1 else -1
        (slideInHorizontally(HubMotion.move<IntOffset>()) { way * it / 6 } + fadeIn(HubMotion.fade()))
            .togetherWith(slideOutHorizontally(HubMotion.move<IntOffset>()) { -way * it / 6 } + fadeOut(HubMotion.fadeOut()))
    }, label = "machines") { at ->
        val id = at.drop(2)
        when {
            at.startsWith("t:") -> ConsoleScreen(config, foreground, Modifier.fillMaxSize(), initialTarget = id) { terminal = null }
            at.startsWith("m:") -> {
                val laptop by clock.live(waiting.laptop) { now -> waiting.laptop?.let { laptopLine(it, now.epochSecond) } }
                val view = if (id == LaptopId) waiting.laptop?.let { laptopDetail(it, laptop.orEmpty()) }
                    else remember(store.snapshot, side, id, restarting) { detailOf(id, store.snapshot, side, restarting) }
                HubRefresh(gate, enabled = foreground) {
                    MachineDetail(view, id, store.snapshot.history[id].orEmpty(), ui.pc, wake, actions, waiting.of(id), clock) { detail = null }
                }
            }
            else -> Column {
                HubHeader("Machines", subtitle = ui.headline, tone = ui.tone, live = ui.live)
                HubRefresh(gate, enabled = foreground) { MachinesList(ui, wake, actions, listState, waiting, clock) }
            }
        }
    }
    asking?.let { id ->
        val view = waiting.of(id)
        val base = bases[id]
        var ready by remember(id) { mutableStateOf(false) }
        var lost by remember(id) { mutableStateOf(false) }
        LaunchedEffect(id, base) {
            if (base == null) { asking = null; return@LaunchedEffect }
            // Asked again now, and never faster than a second tap of the finger that opened the sheet.
            val arm = launch { delay(UpdateArmMs) }
            val answered = updates.refresh(id) { updatesApi.status(base) }
            arm.join()
            ready = answered
            lost = !answered
        }
        // Started elsewhere, or nothing left to do.
        LaunchedEffect(ready, view?.step) { if (ready && view?.step == null) asking = null }
        if (view != null && base != null) UpdateSheet(view, ready, lost, { asking = null }) { restart ->
            asking = null
            UpdatesStore.scope.launch { updates.install(id, restart) { updatesApi.install(base, it) } }
        }
    }
    if (power) PowerSheet(powerActions(config, side), { power = false }) { action ->
        power = false
        scope.launch {
            wake = wake.copy(power = attempt { HubApi(config).power(action) }.fold({ action.sent }, { "${action.label} didn't work. Try again." }))
        }
    }
}

private const val UpdatesRefreshMs = 15_000L
/** While an update runs, or is about to be confirmed. */
private const val UpdatesBusyMs = 3_000L
private const val UpdateArmMs = 700L

/** How long the PC's card says what the power button just did; a PC that goes away says it itself. */
private const val PowerWordsMs = 20_000L

private val PowerAction.sent get() = when (this) {
    PowerAction.Lock -> "The PC is locked."
    PowerAction.ScreenOff -> "The screens are off."
    PowerAction.Sleep -> "Putting the PC to sleep."
    PowerAction.Restart -> "Restarting the PC."
    PowerAction.Shutdown -> "Shutting down the PC."
    PowerAction.Windows -> "Switching to Windows. It takes a minute or two."
}

/** More problems than this fold behind one line. */
private const val ProblemsShown = 4

@Composable
internal fun MachinesList(ui: MachinesUi, wake: WakeState, actions: MachineActions, state: LazyListState = rememberLazyListState(),
    updates: UpdatesUi = UpdatesUi(), clock: HubClock = remember { HubClock() }) {
    var all by rememberSaveable { mutableStateOf(false) }
    val folded = !all && ui.problems.size > ProblemsShown + 1
    val problems = if (folded) ui.problems.take(ProblemsShown) else ui.problems
    val rows = problems.size + if (folded) 1 else 0
    LazyColumn(Modifier.fillMaxSize(), state, PaddingValues(start = HubSpace.gutter, end = HubSpace.gutter, top = 6.dp, bottom = HubSpace.xl)) {
        if (ui.offline) item("offline", "notice") {
            HubNotice("Can't reach your machines. Check that Tailscale is on.", hubItem(Modifier.padding(bottom = HubSpace.m)), HubTone.Warn, "Retry", actions.retry)
        }
        itemsIndexed(problems, key = { _, p -> p.key }, contentType = { _, _ -> "problem" }) { i, p ->
            ProblemRow(p, RowPlace.of(i, rows), hubItem(Modifier.padding(bottom = if (i == rows - 1) HubSpace.m else 0.dp))) { actions.open(p.machine) }
        }
        if (folded) item("more", "more") {
            SlimRow(RowPlace.Last, hubItem(Modifier.padding(bottom = HubSpace.m)), inset = true, onClick = { all = true }) {
                Text("${ui.problems.size - ProblemsShown} more", Modifier.padding(start = 30.dp), style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary)
            }
        }
        item("pc", "pc") { PcCard(ui.pc, updates.pc, clock, wake, actions, hubItem(Modifier.padding(bottom = HubSpace.m))) }
        if (ui.servers == null) items(2, key = { "skeleton$it" }, contentType = { "skeleton" }) {
            HubSkeleton(hubItem(Modifier.padding(bottom = HubSpace.m)).fillMaxWidth().height(148.dp))
        } else items(ui.servers, key = ServerView::id, contentType = { "server" }) { s ->
            ServerCard(s, actions, hubItem(Modifier.padding(bottom = HubSpace.m)))
        }
        updates.laptop?.let { item(LaptopId, "laptop") { LaptopCard(it, clock, actions, hubItem(Modifier.padding(bottom = HubSpace.m))) } }
    }
}

@Composable
internal fun ProblemRow(p: Problem, place: RowPlace, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    SlimRow(place, modifier, inset = true, onClick = onClick) {
        Glyph(if (p.tone == HubTone.Bad) Glyphs.Error else Glyphs.Warning, p.tone.color, 18.dp)
        Text(p.text, Modifier.weight(1f).padding(horizontal = HubSpace.m), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
        // The list says on which machine, unless the line already does. "ago" goes: beside "stopped" the bare time is clear.
        val where = p.where.takeIf { onClick != null && it !in p.text }
        val aside = if (where != null) p.aside?.removeSuffix(" ago") else p.aside
        val facts = listOfNotNull(where, aside).joinToString(", ")
        if (facts.isNotEmpty()) Text(facts, style = HubType.meta, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

// ---------------------------------------------------------------- the PC

@Composable
private fun PcCard(pc: PcView, updates: UpdatesView?, clock: HubClock, wake: WakeState, actions: MachineActions, modifier: Modifier) {
    HubCard(modifier, onClick = { actions.open("pc") }) {
        Column(Modifier.animateContentSize(HubMotion.move())) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HubTile(if (pc.mode == PcMode.Off) Glyphs.Moon else Glyphs.Monitor, if (pc.mode == PcMode.On) HubTone.Accent else HubTone.Neutral, 44.dp)
                Column(Modifier.weight(1f).padding(start = HubSpace.m)) {
                    CardTitle("pc", MaterialTheme.typography.titleLarge)
                    StateLine(pc.line, if (pc.mode == PcMode.On) HubTone.Good else HubTone.Neutral)
                }
                if (pc.mode == PcMode.On && pc.canPower) HubIconButton(Glyphs.Power, "Power options", CardEdge, filled = true, onClick = actions.power)
            }
            if (pc.mode == PcMode.Checking) HubSkeleton(Modifier.padding(top = HubSpace.l).fillMaxWidth().height(58.dp), HubShape.well)
            if (pc.meters.isNotEmpty()) BigMeters(pc.meters, Modifier.padding(top = HubSpace.l).dimmed(pc.mode == PcMode.Unknown))
            BrokenLines(pc.broken, Modifier.padding(top = HubSpace.m))
            UpdatesLine(updates, clock, Modifier.padding(top = HubSpace.m).dimmed(updates?.live == false && updates.run == null))
            PcButtons(pc, wake, actions, Modifier.padding(top = HubSpace.l))
        }
    }
}

/** What can be done with the PC as it is now; nothing at all while that is not known. */
@Composable
internal fun PcButtons(pc: PcView, wake: WakeState, actions: MachineActions, modifier: Modifier = Modifier) {
    Column {
        pc.note?.let { Text(it, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        // Side by side the two just fit at the normal text size; with larger text the second goes under the first.
        val stacked = LocalDensity.current.fontScale > 1.1f
        if (pc.mode == PcMode.On && (pc.canControl || pc.canTerm)) FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(HubSpace.s),
            verticalArrangement = Arrangement.spacedBy(HubSpace.s), maxItemsInEachRow = if (stacked) 1 else 2) {
            if (pc.canControl) HubButton("Remote control", Modifier.weight(1f), icon = Glyphs.Mouse, onClick = actions.remote)
            if (pc.canTerm) HubButton("Terminal", if (pc.canControl && !stacked) Modifier else Modifier.weight(1f), HubButtonKind.Tonal,
                Glyphs.Terminal.takeIf { !pc.canControl || stacked }) { actions.terminal("pc") }
        }
        if (pc.mode == PcMode.On) wake.power?.let {
            Text(it, Modifier.padding(top = HubSpace.s), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (pc.mode == PcMode.Off) {
            HubButton(if (wake.waking) "Waking" else "Wake", modifier.fillMaxWidth(), icon = Glyphs.Power, busy = wake.waking, onClick = actions.wake)
            (wake.message ?: "This can take a minute.".takeIf { wake.waking })?.let {
                Text(it, Modifier.padding(top = HubSpace.s), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

// ---------------------------------------------------------------- a server

@Composable
private fun ServerCard(s: ServerView, actions: MachineActions, modifier: Modifier) {
    HubCard(modifier, onClick = { actions.open(s.id) }) {
        Column(Modifier.animateContentSize(HubMotion.move())) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HubTile(s.icon)
                Column(Modifier.weight(1f).padding(start = HubSpace.m)) {
                    CardTitle(s.name, MaterialTheme.typography.titleMedium)
                    StateLine(s.line, s.tone)
                }
                s.terminal?.let { target -> HubIconButton(Glyphs.Terminal, "Terminal on ${s.name}", CardEdge, filled = true) { actions.terminal(target) } }
            }
            if (s.meters.isNotEmpty()) SmallMeters(s.meters, Modifier.padding(top = 14.dp).dimmed(!s.online))
            BrokenLines(s.broken, Modifier.padding(top = HubSpace.m))
            s.running?.let {
                Text(it, Modifier.padding(top = if (s.broken.isEmpty()) HubSpace.m else 4.dp).dimmed(!s.online), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** A round button's circle ends 4 dp inside its touch box: this puts it on the card's edge line. */
private val CardEdge = Modifier.offset(x = 4.dp)

/** A machine's name; the chevron says the card opens. */
@Composable
internal fun CardTitle(name: String, style: TextStyle) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f, fill = false), style = style, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Glyph(Glyphs.Chevron, MaterialTheme.colorScheme.onSurfaceVariant, 16.dp, Modifier.padding(start = 3.dp))
    }
}

@Composable
internal fun StateLine(text: String, tone: HubTone) {
    Row(Modifier.padding(top = 1.dp), verticalAlignment = Alignment.CenterVertically) {
        if (tone != HubTone.Neutral) { HubDot(tone, size = 7.dp); Spacer(Modifier.width(7.dp)) }
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** What is broken on a card, at most three; the list on top has them all. */
@Composable
private fun BrokenLines(broken: List<Problem>, modifier: Modifier) {
    AnimatedVisibility(broken.isNotEmpty(), enter = fadeIn(HubMotion.fade()) + expandVertically(HubMotion.move()),
        exit = fadeOut(HubMotion.fadeOut()) + shrinkVertically(HubMotion.move())) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            broken.take(3).forEach { p ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HubDot(p.tone, size = 7.dp)
                    Text(p.text, Modifier.padding(start = 9.dp), style = MaterialTheme.typography.bodySmall, color = p.tone.color, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
            }
            if (broken.size > 3) Text("and ${broken.size - 3} more", Modifier.padding(start = 16.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Old numbers fade back instead of leaving. */
@Composable
internal fun Modifier.dimmed(on: Boolean): Modifier {
    val alpha = animateFloatAsState(if (on) 0.45f else 1f, HubMotion.fade(), label = "dim")
    return graphicsLayer { this.alpha = alpha.value }
}
