package com.ikohub.agenda

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ikohub.attempt
import com.ikohub.ui.kit.*
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.launch

/** What a tap in the detail asks for. */
internal class DetailActions(val tick: (AgendaItem) -> Unit, val move: (AgendaItem, Long) -> Unit, val drop: (AgendaItem) -> Unit,
    val restore: (AgendaItem) -> Unit)

/** Everything about one item, with its actions always in reach under it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgendaDetail(live: AgendaItem, now: Long, zone: ZoneId, actions: DetailActions, onClose: () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    // Once acted on, the sheet slides away as it was; a second tap on the way out does nothing.
    var left by remember { mutableStateOf<AgendaItem?>(null) }
    val item = left ?: live
    fun leave(act: (AgendaItem) -> Unit) {
        if (left != null) return
        left = live
        act(live)
        scope.launch { sheet.hide() }.invokeOnCompletion { onClose() }
    }
    ModalBottomSheet(onDismissRequest = onClose, sheetState = sheet, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(horizontal = HubSpace.gutter)) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                Text(item.title, Modifier.padding(horizontal = 4.dp).semantics { heading() }, style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface)
                Facts(item, now, zone)
            }
            Spacer(Modifier.height(HubSpace.l))
            when {
                item.recurring -> Text("Repeats, change it on the calendar site.", Modifier.padding(horizontal = 4.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                item.dropped -> HubButton("Put it back", Modifier.fillMaxWidth(), HubButtonKind.Tonal) { leave(actions.restore) }
                item.done -> HubButton("Not done yet", Modifier.fillMaxWidth(), HubButtonKind.Tonal) { leave(actions.tick) }
                else -> {
                    if (item.todo) HubButton("Done", Modifier.fillMaxWidth().padding(bottom = HubSpace.m), icon = Glyphs.Tick) { leave(actions.tick) }
                    LaterCard(item, now, zone, onDrop = { leave(actions.drop) }) { start -> leave { actions.move(it, start) } }
                }
            }
            Spacer(Modifier.height(HubSpace.l))
        }
    }
}

@Composable
private fun Facts(item: AgendaItem, now: Long, zone: ZoneId) {
    val today = dayOf(now, zone)
    val day = item.localDay(zone)
    val time = if (item.allDay) null else clockText(clockOf(item.start, zone))
    val links = LocalUriHandler.current
    val context = LocalContext.current
    val link = remember(item) { linkOf(item) }
    HubGroup(Modifier.padding(top = HubSpace.l)) {
        val near = dayWord(day, today).takeIf { ChronoUnit.DAYS.between(today, day) in -1..1 }?.replaceFirstChar(Char::uppercase)
        Fact(if (item.todo) "Do it by" else "When", listOfNotNull(near ?: dateText(day), time).joinToString(", "),
            when {
                item.todo -> Bit("Late since ${dayWord(day, today)}", HubTone.Bad).takeIf { item.late(now, zone) && day < today }
                else -> untilText(item, zone)?.let { Bit(it) }
            }, first = true)
        item.hard?.let { hard ->
            val days = ChronoUnit.DAYS.between(today, hard)
            Fact("Real deadline", dateText(hard), when {
                item.done || item.dropped -> null
                days < 0 -> Bit("Missed", HubTone.Bad)
                days == 0L -> Bit("Today", HubTone.Bad)
                days == 1L -> Bit("Tomorrow", HubTone.Warn)
                else -> Bit("$days days left", if (days <= 3) HubTone.Warn else HubTone.Neutral)
            })
        }
        val over = item.open && item.remind.isNotEmpty() && item.remind.all { item.start - it * 60_000L <= now }
        val pings = pingLines(item, remember { AgendaTimes.read(context) }, now, zone)
        // With a ping still ahead, what has passed or was never set is not worth a line.
        val own = remindText(item).takeUnless { pings.isNotEmpty() && (over || item.remind.isEmpty()) }
        Fact("Reminds you", (listOfNotNull(own) + pings).joinToString("\n"), if (over && own != null) Bit("Those times have passed") else null)
        item.location?.let { Fact("Where", it) }
        item.source?.let { Fact("From", sourceText(it)) }
    }
    if (item.notes != null || link != null) HubCard(Modifier.padding(top = HubSpace.m)) {
        item.notes?.let { SelectionContainer { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface) } }
        link?.let { url ->
            HubTextButton("Open ${url.substringAfter("://").substringBefore('/').substringBefore('?').removePrefix("www.")}",
                Modifier.offset(x = (-12).dp).padding(top = if (item.notes != null) 4.dp else 0.dp)) { attempt { links.openUri(url) } }
        }
    }
}

@Composable
private fun Fact(label: String, value: String, note: Bit? = null, first: Boolean = false) {
    if (!first) HubRule(Modifier.padding(horizontal = HubSpace.l))
    Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(horizontal = HubSpace.l, vertical = 11.dp)) {
        Text(label, Modifier.weight(0.36f).padding(end = HubSpace.s), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column(Modifier.weight(0.64f)) {
            Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            if (note != null) BitLine(listOf(note))
        }
    }
}

private enum class Picking { Day, Time }

/** The ways to put it off. A move past the real deadline first says so and waits for a second tap. */
@Composable
private fun LaterCard(item: AgendaItem, now: Long, zone: ZoneId, onDrop: () -> Unit, onMove: (Long) -> Unit) {
    var late by remember(item.id) { mutableStateOf<Long?>(null) }
    var picking by remember(item.id) { mutableStateOf<Picking?>(null) }
    var day by remember(item.id) { mutableStateOf<LocalDate?>(null) }
    fun moveTo(day: LocalDate, start: Long) { if (item.passesDeadline(day)) late = start else onMove(start) }

    HubCard(padding = HubSpace.m) {
        AnimatedContent(late, transitionSpec = { fadeIn(HubMotion.fade()) togetherWith fadeOut(HubMotion.fadeOut()) using SizeTransform(clip = false) },
            label = "later") { start ->
            Column {
                Text(if (start == null) (if (item.todo) "Later" else "Move") else "That is after the real deadline, ${item.hard?.let(::dateText)}.",
                    Modifier.padding(start = 4.dp, bottom = HubSpace.s), style = MaterialTheme.typography.bodyMedium,
                    color = if (start == null) MaterialTheme.colorScheme.onSurfaceVariant else HubTone.Warn.color)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(HubSpace.s), verticalArrangement = Arrangement.spacedBy(HubSpace.s)) {
                    if (start == null) {
                        laterChoices(item, now, zone).forEach { choice -> HubButton(choice.label, kind = HubButtonKind.Tonal) { moveTo(choice.day, choice.start) } }
                        HubButton(if (item.allDay) "Pick a day" else "Pick a time", kind = HubButtonKind.Tonal) { picking = Picking.Day }
                        HubButton("Drop it", kind = HubButtonKind.Tonal, onClick = onDrop)
                    } else {
                        HubButton("Move it anyway", kind = HubButtonKind.Tonal) { onMove(start) }
                        HubButton("Keep it", kind = HubButtonKind.Tonal) { late = null }
                    }
                }
            }
        }
    }

    val today = dayOf(now, zone)
    when (picking) {
        Picking.Day -> DayDialog(day ?: maxOf(item.localDay(zone), today), today, if (item.allDay) "Move" else "Next", onClose = { picking = null }) {
            if (item.allDay) { picking = null; moveTo(it, item.startOn(it, zone)) } else { day = it; picking = Picking.Time }
        }
        Picking.Time -> day?.let { on ->
            ClockDialog(dateText(on), clockOf(item.start, zone), "Move", onClose = { picking = null },
                note = { time: LocalTime -> "That time is already past.".takeIf { momentOf(on, time, zone) <= now } }) {
                picking = null; moveTo(on, item.startOn(on, zone, it))
            }
        }
        null -> Unit
    }
}
