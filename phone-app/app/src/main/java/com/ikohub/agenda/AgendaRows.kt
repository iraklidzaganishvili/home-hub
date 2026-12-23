package com.ikohub.agenda

import androidx.compose.runtime.Immutable
import com.ikohub.ui.kit.RowPlace
import java.time.LocalDate
import java.time.ZoneId

// What the list draws, worked out before it is drawn. Rows compare by content, so a passing minute redraws only the rows
// whose words changed.

@Immutable
internal sealed interface AgendaRow { val key: String }

/** [id]: what stays the same when the words change. */
internal data class HeadingRow(val title: String, val first: Boolean, val id: String = title) : AgendaRow { override val key get() = "h:$id" }

/** [urgent]: its real deadline is today or over. [closed]: in the Done group. [wide]: its group holds times on the left, so the circle takes the same column and all titles line up. */
@Immutable
internal data class TodoRow(val id: String, val title: String, val bits: List<Bit>, val place: RowPlace, val ticked: Boolean = false,
    val repeats: Boolean = false, val wide: Boolean = false, val urgent: Boolean = false, val closed: Boolean = false) : AgendaRow { override val key get() = "i:$id" }

/** Late for so long that the question is whether the user still wants it. [choices]: the days one tap moves it to. */
@Immutable
internal data class AskRow(val todo: TodoRow, val choices: List<LaterChoice>) : AgendaRow { override val key get() = todo.key }

/** [time] null: a row of "Later", where the date stands in [line]. [soon]: "in 6 min" or "now". [underLine]: the now line is right above it. */
internal data class EventRow(val id: String, val title: String, val time: String?, val line: String?, val soon: String?, val past: Boolean,
    val place: RowPlace, val underLine: Boolean = false) : AgendaRow { override val key get() = "i:$id" }

/** A deadline from the mail to take or leave. [mailId]: the email it opens. [busy]: the server is being asked; [trouble]: why that did not work. */
@Immutable
internal data class OfferRow(val id: Long, val mailId: Long?, val title: String, val why: String?, val bits: List<Bit>, val place: RowPlace,
    val busy: Boolean = false, val trouble: String? = null) : AgendaRow { override val key get() = "m:$id" }

/** An Add of an offer under way ([trouble] null), or what went wrong with it. */
internal data class OfferTry(val trouble: String? = null)

/** The line between today's events that have started and those to come. */
internal data class NowRow(val time: String) : AgendaRow { override val key get() = "now" }

/** A quiet line in the list of a day that has nothing else. */
internal data class NoteRow(val text: String) : AgendaRow { override val key get() = "note" }

/** So many questions at once; each answer brings the next. */
private const val ASKS = 3

internal data class DoneFold(val count: Int, val open: Boolean) : AgendaRow { override val key get() = "done" }

/** The list as it stands at one minute. [waiting]: no list ever came, so an empty one says nothing. [day]: it is that day alone, null for the normal list. */
@Immutable
internal data class AgendaPage(val today: LocalDate, val title: String, val line: String, val rows: List<AgendaRow>, val notice: String?,
    val waiting: Boolean, val marks: AgendaMarks, val day: LocalDate? = null) {
    val empty get() = rows.isEmpty() || rows[0] is DoneFold
}

/** At least one list came from the server. */
internal val AgendaState.synced get() = lastSync != null && lastSync != AgendaState.LOST.lastSync

/** Days this far ahead stand under their own date; the rest is "Later". */
private const val NEAR_DAYS = 14L

internal fun agendaRows(view: AgendaView, now: Long, zone: ZoneId, ticked: Set<String> = emptySet(), showDone: Boolean = false,
    offers: List<AgendaOffer> = emptyList(), asking: Map<Long, OfferTry> = emptyMap()): List<AgendaRow> {
    val rows = ArrayList<AgendaRow>()
    fun heading(title: String) { rows += HeadingRow(title, rows.isEmpty()) }
    fun row(item: AgendaItem, place: RowPlace, wide: Boolean, dated: Boolean = false): AgendaRow =
        if (item.todo) TodoRow(item.id, item.title, todoBits(item, now, zone, dated), place, item.id in ticked, item.recurring, wide,
            urgent = item.hard != null && item.hard <= view.now)
        else eventRow(item, now, zone, place, dated)
    fun group(title: String, items: List<AgendaItem>, dated: Boolean = false) {
        if (items.isEmpty()) return
        heading(title)
        val wide = !dated && items.any { !it.todo }
        items.forEachIndexed { index, item -> rows += row(item, RowPlace.of(index, items.size), wide, dated) }
    }

    group("To do", view.todo)
    if (view.today.isNotEmpty()) {
        heading("Today")
        // By the clock: the line stands before the first event that has not started, when another one today has.
        val next = view.today.indexOfFirst { !it.allDay && it.start > now }
        val line = next.takeIf { it > 0 && !view.today[it - 1].allDay }
        view.today.forEachIndexed { index, item ->
            if (index == line) rows += NowRow(clockText(clockOf(now, zone)))
            rows += eventRow(item, now, zone, RowPlace.of(index, view.today.size), dated = false).copy(underLine = index == line)
        }
    }
    // A saved one can outlive its deadline while the phone is offline.
    val open = offers.filter { it.hard == null || it.hard >= view.now }
    if (open.isNotEmpty()) heading("From your mail")
    open.forEachIndexed { index, offer ->
        val asked = asking[offer.id]
        rows += OfferRow(offer.id, offer.mailId, offer.title, offer.why, offerBits(offer, now, zone), RowPlace.of(index, open.size),
            busy = asked != null && asked.trouble == null, trouble = asked?.trouble)
    }
    if (view.ask.isNotEmpty()) {
        val asked = view.ask.take(ASKS)
        val title = if (view.ask.size == 1) "Still want this?" else "Still want these?"
        rows += HeadingRow(if (view.ask.size > ASKS) "$title $ASKS of ${view.ask.size}" else title, rows.isEmpty(), "ask")
        asked.forEachIndexed { index, item ->
            // Today and Sunday are enough here; a tap on the title has every way to put it off.
            rows += AskRow(row(item, RowPlace.of(index, asked.size), wide = false) as TodoRow, laterChoices(item, now, zone).let { listOf(it.first(), it.last()).distinct() })
        }
    }
    val (near, far) = view.ahead.partition { it.day <= view.now.plusDays(NEAR_DAYS) }
    near.forEach { group(if (it.day == view.now.plusDays(1)) "Tomorrow" else dateText(it.day), it.items) }
    // Ten classes a week, two months ahead, would bury everything else here.
    group("Later", far.flatMap(AgendaDay::items).filterNot(AgendaItem::recurring), dated = true)
    if (view.done.isNotEmpty()) {
        rows += DoneFold(view.done.size, showDone)
        if (showDone) view.done.forEachIndexed { index, item ->
            rows += TodoRow(item.id, item.title, listOf(Bit(dateText(item.localDay(zone)))), RowPlace.of(index + 1, view.done.size + 1),
                ticked = true, repeats = item.recurring, closed = true)
        }
    }
    return rows
}

private fun AgendaItem.over(now: Long) = !allDay && maxOf(end, start) <= now

private const val SOON_MS = 60 * 60_000L

private fun soonText(item: AgendaItem, now: Long): String? = when {
    item.allDay || item.over(now) -> null
    item.start <= now -> "now"
    item.start - now <= SOON_MS -> "in ${(item.start - now + 59_999) / 60_000} min"
    else -> null
}

/** [on]: the day whose list it stands in. */
internal fun eventRow(item: AgendaItem, now: Long, zone: ZoneId, place: RowPlace, dated: Boolean, on: LocalDate = dayOf(now, zone)): EventRow {
    val day = item.localDay(zone)
    val start = clockText(clockOf(item.start, zone))
    val time = when {
        dated -> null
        day < on -> (if (item.start <= now) "Since " else "From ") + dateText(day).take(3)
        item.allDay -> "All day"
        else -> start
    }
    val at = if (dated) dateText(day) + if (item.allDay) "" else " at $start" else null
    val line = listOfNotNull(at, untilText(item, zone).takeUnless { dated && !item.allDay }, item.location).joinToString(" · ")
    return EventRow(item.id, item.title, time, line.ifEmpty { null }, soonText(item, now), item.over(now), place)
}

/** The header's line: the whole answer before anything is read. "3 to do, 1 late · 1:00 PM CS 1802". */
internal fun headerLine(view: AgendaView, now: Long, zone: ZoneId): String {
    val late = view.todo.count { it.late(now, zone) }
    val todo = if (view.todo.isEmpty()) "Nothing to do" else "${view.todo.size} to do" + if (late > 0) ", $late late" else ""
    val next = view.today.filter { !it.allDay && !it.over(now) }.minByOrNull { if (it.start <= now) it.end else it.start }
    val place = when {
        next == null -> if (view.today.any { it.over(now) }) "no more events today" else if (view.today.isEmpty()) "no events today" else null
        next.start <= now -> "now: ${next.title}"
        else -> (soonText(next, now)?.let { "$it:" } ?: clockText(clockOf(next.start, zone))) + " " + next.title
    }
    return listOfNotNull(todo, place).joinToString(" · ")
}
