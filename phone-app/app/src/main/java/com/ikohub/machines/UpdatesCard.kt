package com.ikohub.machines

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ikohub.attempt
import com.ikohub.ui.HubClock
import com.ikohub.ui.live
import com.ikohub.ui.kit.*

/** A machine's updates on its card in the list: one line, nothing to press. */
@Composable
internal fun UpdatesLine(v: UpdatesView?, clock: HubClock, modifier: Modifier = Modifier) {
    v ?: return
    val line by clock.live(v) { updatesLine(v, it.epochSecond) }
    val text = line ?: return
    val tone = if (v.run?.stuck == true) HubTone.Warn else if (v.failed != null) HubTone.Bad else HubTone.Neutral
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (v.run != null && !v.run.stuck) HubDot(HubTone.Accent, Modifier.padding(horizontal = 4.dp), live = true) else Glyph(Glyphs.Package, tone.color, 16.dp)
        Text(text, Modifier.padding(start = 9.dp), style = MaterialTheme.typography.bodySmall, color = tone.color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The laptop in the list: its name, whether it is there, its updates. */
@Composable
internal fun LaptopCard(v: UpdatesView, clock: HubClock, actions: MachineActions, modifier: Modifier) {
    val line by clock.live(v) { laptopLine(v, it.epochSecond) }
    HubCard(modifier, onClick = { actions.open(LaptopId) }) {
        Column(Modifier.animateContentSize(HubMotion.move())) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HubTile(if (v.live || v.trouble == null) Glyphs.Laptop else Glyphs.Moon)
                Column(Modifier.weight(1f).padding(start = HubSpace.m)) {
                    CardTitle("laptop", MaterialTheme.typography.titleMedium)
                    StateLine(line, if (v.live) HubTone.Good else HubTone.Neutral)
                }
            }
            UpdatesLine(v, clock, Modifier.padding(top = HubSpace.m).dimmed(!v.live && v.run == null))
        }
    }
}

/** Everything about one machine's updates, and the buttons. */
@Composable
internal fun UpdatesCard(v: UpdatesView, clock: HubClock, actions: MachineActions, modifier: Modifier = Modifier) {
    val links = LocalUriHandler.current
    HubCard(modifier) {
        Column(Modifier.animateContentSize(HubMotion.move()), verticalArrangement = Arrangement.spacedBy(HubSpace.m)) {
            val updated by clock.live(v) { now -> v.updatedAt?.let { "Updated ${formatAgo(now.epochSecond - it)}" } }
            val since by clock.live(v) { now -> v.run?.since?.let { soFar(now.epochSecond - it) } }
            val old = !v.live && v.run == null
            Row(Modifier.dimmed(old && v.waiting != null), verticalAlignment = Alignment.CenterVertically) {
                HubTile(Glyphs.Package, if (v.live && v.step != null) HubTone.Accent else HubTone.Neutral)
                Column(Modifier.weight(1f).padding(start = HubSpace.m)) {
                    Text(v.run?.text ?: v.waiting ?: updatesLine(v, 0) ?: "No word yet about its updates", style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Row(Modifier.padding(top = 1.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (v.run != null && !v.run.stuck) { HubDot(HubTone.Accent, size = 7.dp, live = true); Spacer(Modifier.width(7.dp)) }
                        (if (v.run != null) since?.let { "$it so far" } else updated)?.let { Quiet(it) }
                    }
                }
            }
            v.run?.note?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = if (v.run.stuck) HubTone.Warn.color else MaterialTheme.colorScheme.onSurfaceVariant) }
            v.failed?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = HubTone.Bad.color) }
            if (v.run == null) {
                if (v.news.isNotEmpty()) News(v.news) { attempt { links.openUri(it) } }
                v.security?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface) }
                if (v.quiet.isNotEmpty() || v.checkError != null) Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    v.quiet.forEach { Quiet(it) }
                    v.checkError?.let { Quiet(it) }
                }
            }
            v.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = HubTone.Warn.color) }
            if (v.run == null && (v.live || v.checkedAt != null)) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val checked by clock.live(v) { now -> v.checkedAt?.let { "Checked ${formatAgo(now.epochSecond - it)}" }.orEmpty() }
                Quiet(if (v.checking) "Looking for updates. This can take a minute." else checked, Modifier.weight(1f))
                if (v.live) HubTextButton(if (v.checking) "Checking…" else "Check now", enabled = !v.checking) { actions.check(v.id) }
            }
            // Quiet on purpose: the button that really starts it is on the sheet this one opens.
            v.step?.let { step ->
                HubButton(step.label, Modifier.fillMaxWidth(), HubButtonKind.Tonal, if (step.restarts) Glyphs.Restart else Glyphs.Download, enabled = !v.checking) { actions.update(v.id) }
            }
        }
    }
}

@Composable
private fun Quiet(text: String, modifier: Modifier = Modifier) = Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** Arch wants something done by hand: said first, each entry a link to its steps. */
@Composable
private fun News(news: List<ArchNews>, open: (String) -> Unit) {
    HubWell {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Glyph(Glyphs.Warning, HubTone.Warn.color, 17.dp)
            Text("Arch asks for steps by hand", Modifier.padding(start = HubSpace.s), style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface)
        }
        news.forEach { n ->
            if (n.url == null) Text(n.title, Modifier.padding(horizontal = HubSpace.m, vertical = 9.dp), style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface)
            else Row(Modifier.fillMaxWidth().hubPress(HubShape.well, label = "Open in the browser") { open(n.url) }.padding(horizontal = HubSpace.m, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(n.title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, maxLines = 3,
                    overflow = TextOverflow.Ellipsis)
                Glyph(Glyphs.External, MaterialTheme.colorScheme.primary, 15.dp, Modifier.padding(start = HubSpace.s))
            }
        }
    }
}

/** What waits, name by name; folded until asked for. */
internal fun LazyListScope.packages(v: UpdatesView, unfolded: Set<String>, onFold: (String) -> Unit) {
    fun group(title: String, prefix: String, packs: List<Pack>) {
        val open = prefix in unfolded
        if (packs.isEmpty()) return
        item("t/$title", "title") {
            HubSection(title, hubItem(Modifier.padding(top = HubSpace.l)), packs.size, if (open) "Hide" else "Show") { onFold(prefix) }
        }
        if (open) itemsIndexed(packs, key = { _, p -> "$prefix/${p.name}" }, contentType = { _, _ -> "pack" }) { i, p ->
            SlimRow(RowPlace.of(i, packs.size), hubItem()) {
                Column(Modifier.weight(1f)) {
                    Text(p.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(if (p.old.isEmpty()) p.new else "${p.old} → ${p.new}", style = HubType.meta, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
    group("Packages", "u", v.packages)
    group("From the AUR", "aur", v.aur)
}

// ---------------------------------------------------------------- the sheet

/**
 * The question before anything starts. [ready]: the machine answered after the sheet opened, so the chats listed are the
 * ones at work now; until then nothing can be pressed. [lost]: it didn't answer.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UpdateSheet(v: UpdatesView, ready: Boolean, lost: Boolean, onDismiss: () -> Unit, onPick: (Boolean) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) { UpdateConfirm(v, ready, lost, onDismiss, onPick) }
}

private const val ChatsShown = 5

@Composable
internal fun UpdateConfirm(v: UpdatesView, ready: Boolean, lost: Boolean, onDismiss: () -> Unit, onPick: (Boolean) -> Unit) {
    val step = v.step
    val links = LocalUriHandler.current
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
        .padding(start = HubSpace.gutter, end = HubSpace.gutter, bottom = HubSpace.l), verticalArrangement = Arrangement.spacedBy(HubSpace.m)) {
        Text(if (step == null || lost) "Not now" else "${step.label} ${v.name}?", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface)
        if (step == null || lost) {
            Say("${v.name.replaceFirstChar(Char::uppercase)} isn't answering, so nothing can start.")
            HubButton("Close", Modifier.fillMaxWidth().padding(top = HubSpace.s), HubButtonKind.Tonal, onClick = onDismiss)
            return@Column
        }
        if (v.news.isNotEmpty() && v.count > 0) News(v.news) { attempt { links.openUri(it) } }
        Say(confirmText(v))
        // Only the PC runs Claude chats; an update without a restart leaves them alone.
        val chats = v.working.takeIf { step.restarts && ready }.orEmpty()
        if (step.restarts && v.id == PcId) Say(when {
            !ready -> "Checking which Claude chats are working…"
            chats.isEmpty() -> "No Claude chat is working right now."
            chats.size == 1 -> "1 Claude chat is working right now. The restart cuts it off:"
            else -> "${chats.size} Claude chats are working right now. The restart cuts them off:"
        }, strong = chats.isNotEmpty())
        if (chats.isNotEmpty()) HubGroup {
            val rows = minOf(chats.size, ChatsShown) + if (chats.size > ChatsShown) 1 else 0
            chats.take(ChatsShown).forEachIndexed { i, chat ->
                HubRow(chat.title, subtitle = if (chat.onPhone) "On the phone" else "On the PC", place = RowPlace.of(i, rows), titleLines = 2,
                    leading = { HubTile(if (chat.onPhone) Glyphs.Phone else Glyphs.Monitor) }, trailing = { HubDot(HubTone.Good) })
            }
            if (chats.size > ChatsShown) HubRow("${chats.size - ChatsShown} more", place = RowPlace.Last)
        }
        Column(Modifier.padding(top = HubSpace.s), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            HubButton(if (chats.isNotEmpty()) "Restart anyway" else step.label, Modifier.fillMaxWidth(),
                if (chats.isNotEmpty()) HubButtonKind.Danger else HubButtonKind.Primary, busy = !ready) { onPick(step.restarts) }
            if (step == UpdateStep.UpdateAndRestart) HubButton("Install now, restart later", Modifier.fillMaxWidth(), HubButtonKind.Tonal, enabled = ready) { onPick(false) }
            HubTextButton("Cancel", Modifier.align(Alignment.CenterHorizontally), onClick = onDismiss)
        }
    }
}

@Composable
private fun Say(text: String, strong: Boolean = false) = Text(text, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodyMedium,
    color = if (strong) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
