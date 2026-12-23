package com.ikohub.agenda

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.ikohub.ui.kit.*
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.launch

private enum class Asking { Day, Time, End, Deadline }

/** The calendar takes one line of at most 500 characters; a pasted line break becomes a space. */
private fun oneLine(text: String) = text.map { if (it.isISOControl()) ' ' else it }.joinToString("").take(500)

/**
 * One line and a day are enough for a to-do. [on]: the day it starts on, unless that is over. [send] returns null once the item is on the calendar; until then the sheet
 * stays with everything typed.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgendaAddSheet(now: () -> Long, zone: ZoneId, on: LocalDate? = null, send: suspend (AgendaNew, Boolean) -> AgendaModel.AddTrouble?, onClose: () -> Unit) {
    val opened = remember { now() }
    // Names this sheet to the server, see AgendaNew.
    val source = rememberSaveable { FROM_PHONE + java.time.Instant.ofEpochMilli(opened).atZone(zone).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)) }
    var title by rememberSaveable { mutableStateOf("") }
    var todo by rememberSaveable { mutableStateOf(true) }
    var dayAt by rememberSaveable { mutableStateOf(on?.takeIf { it > dayOf(opened, zone) }?.toEpochDay()) }
    var time by rememberSaveable { mutableStateOf<LocalTime?>(null) }
    var end by rememberSaveable { mutableStateOf<LocalTime?>(null) }
    var hard by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    var place by rememberSaveable { mutableStateOf("") }
    var asking by remember { mutableStateOf<Asking?>(null) }
    var busy by remember { mutableStateOf(false) }
    var trouble by remember { mutableStateOf<AgendaModel.AddTrouble?>(null) }
    // The last try nobody confirmed: the next one repeats it to the letter, unless the user changed something.
    var tried by remember { mutableStateOf<AgendaNew?>(null) }

    // While it is being sent the sheet can't go: what was typed would be lost if it fails.
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { it != SheetValue.Hidden || !busy })
    val scope = rememberCoroutineScope()
    val field = remember { FocusRequester() }
    LaunchedEffect(Unit) { field.requestFocus() }

    val at = now()
    val today = dayOf(at, zone)
    // At 11 PM "today" has no evening left.
    val firstDay = if (momentOf(today, EVENING, zone) > at) today else today.plusDays(1)
    val day = dayAt?.let(LocalDate::ofEpochDay) ?: firstDay
    val from = time ?: EVENING.takeIf { todo }
    val until = end ?: from?.plusHours(1)
    val start = from?.let { momentOf(day, it, zone) }
    val past = start != null && start <= at
    val remind = start?.let { defaultRemind(todo, it, at) }.orEmpty()

    fun add() {
        if (start == null || past || busy || title.isBlank()) return
        val fresh = AgendaNew(title.trim(), todo, start, if (todo || until == null) null else endOf(day, from, until, zone),
            place.trim().takeIf { !todo && it.isNotEmpty() }, hard.takeIf { todo }, remind, source)
        val new = fresh.again(tried)
        val changed = tried != null && tried != new
        busy = true; trouble = null
        scope.launch {
            val result = send(new, changed)
            busy = false
            if (result == null) { sheet.hide(); onClose() } else { trouble = result; if (result.maybe) tried = new }
        }
    }

    ModalBottomSheet(onDismissRequest = { if (!busy) onClose() }, sheetState = sheet, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(horizontal = HubSpace.gutter).padding(bottom = HubSpace.l),
            verticalArrangement = Arrangement.spacedBy(HubSpace.m)) {
            HubField(title, { title = oneLine(it) }, if (todo) "What do you have to do?" else "What is it?", Modifier.focusRequester(field), enabled = !busy,
                keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done))
            HubSegmented(listOf(true, false), todo, { if (it) "To-do" else "Event" }) { if (!busy) todo = it }
            Chips {
                val sunday = comingSunday(today)
                val near = listOfNotNull("Today" to today, "Tomorrow" to today.plusDays(1), ("Sunday" to sunday).takeIf { sunday > today.plusDays(1) })
                near.forEach { (name, on) -> HubChip(name, day == on) { if (!busy) dayAt = on.toEpochDay() } }
                val other = near.none { it.second == day }
                HubChip(if (other) dateText(day) else "Pick", other) { if (!busy) asking = Asking.Day }
            }
            Chips {
                HubChip(from?.let(::clockText) ?: "Set a time", from != null, icon = Glyphs.Clock) { if (!busy) asking = Asking.Time }
                if (!todo && until != null) HubChip("until ${clockText(until)}", end != null) { if (!busy) asking = Asking.End }
                if (todo) HubChip(hard?.let { "Real deadline ${shortDate(it)}" } ?: "Real deadline", hard != null) { if (!busy) asking = Asking.Deadline }
            }
            AnimatedVisibility(!todo) { HubField(place, { place = oneLine(it) }, "Where (optional)", enabled = !busy) }
            val word = Modifier.padding(horizontal = 4.dp)
            when {
                from == null -> Bit("An event needs a time.")
                past -> Bit("That time is already past.", HubTone.Bad)
                todo && hard?.let { day > it } == true -> Bit("That is after its real deadline.", HubTone.Warn)
                remind.isEmpty() -> Bit("Too soon for a reminder: nothing will ring.", HubTone.Warn)
                else -> Bit("Reminds you " + remind.joinToString(" and ") { if (it == 1440) "the day before" else if (it == 60) "1 hour before" else "${it / 60} hours before" } + ".")
            }.let { BitLine(listOf(it), word) }
            trouble?.let { HubNotice(it.text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            HubButton(if (busy) "Adding" else if (trouble == null) "Add" else "Add again", Modifier.fillMaxWidth(),
                enabled = title.isNotBlank() && start != null && !past, busy = busy, onClick = ::add)
        }
    }

    fun close() { asking = null }
    when (asking) {
        Asking.Day -> DayDialog(day, today, "Choose", ::close) { dayAt = it.toEpochDay(); close() }
        Asking.Deadline -> DayDialog(hard, today, "Choose", ::close, clear = "No deadline".takeIf { hard != null }, onClear = { hard = null; close() }) { hard = it; close() }
        Asking.Time -> ClockDialog(if (todo) "Do it by" else "Starts", from ?: clockOf(at, zone).plusHours(1).withMinute(0), "Set", ::close) { time = it; close() }
        Asking.End -> ClockDialog("Ends", until ?: LocalTime.of(13, 0), "Set", ::close) { end = it; close() }
        null -> Unit
    }
}

@Composable
private fun Chips(content: @Composable () -> Unit) =
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(HubSpace.s), verticalArrangement = Arrangement.spacedBy(HubSpace.s),
        itemVerticalAlignment = Alignment.CenterVertically) { content() }
