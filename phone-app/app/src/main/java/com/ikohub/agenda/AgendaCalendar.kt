package com.ikohub.agenda

import androidx.compose.runtime.Immutable
import com.ikohub.ui.kit.HubTone
import com.ikohub.ui.kit.RowPlace
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

// The other days of the Agenda tab: what the week strip and the month grid mark, and the list of one day.

/** The days the server sends, from today: single items, and the occurrences of repeating ones. */
private const val BACK_DAYS = 60L
private const val AHEAD_DAYS = 400L
private const val REPEATS_BACK_DAYS = 7L
private const val REPEATS_AHEAD_DAYS = 60L

/** What is on a day. An open to-do counts once: as a real deadline on that very day, else as late, else as a plain one. */
internal data class DayMarks(val events: Int = 0, val todos: Int = 0, val late: Int = 0, val deadlines: Int = 0) {
    val urgent get() = late + deadlines > 0
}

/** [first] to [last]: the days anything is known of. [since] to [until]: those with their repeating items, null when nothing repeats. */
@Immutable
internal data class AgendaMarks(val today: LocalDate, val days: Map<LocalDate, DayMarks> = emptyMap(), val since: LocalDate? = null, val until: LocalDate? = null) {
    val first: LocalDate get() = today.minusDays(BACK_DAYS)
    val last: LocalDate get() = today.plusDays(AHEAD_DAYS)

    /** The day that stands for a week or a month: the one the user picked, today, or its first. */
    fun standIn(from: LocalDate, to: LocalDate, picked: LocalDate?): LocalDate =
        listOfNotNull(picked, today).firstOrNull { it in from..to } ?: from.coerceIn(first, last)

    /** Why days that look free may not be. The past only when all of it is: nobody plans the first half of this month. */
    fun repeatsNote(from: LocalDate, to: LocalDate): String? = when {
        until != null && to > until -> "Repeating events are shown up to ${shortDate(until)}."
        since != null && to < since -> "Repeating events are shown from ${shortDate(since)}."
        else -> null
    }
}

internal fun LocalDate.monday(): LocalDate = with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

/** [read]: when the server read the calendar: it looked ahead from there. */
internal fun agendaMarks(items: List<AgendaItem>, now: Long, zone: ZoneId, read: Long = now): AgendaMarks {
    val none = AgendaMarks(dayOf(now, zone))
    val days = HashMap<LocalDate, DayMarks>()
    fun mark(day: LocalDate, change: DayMarks.() -> DayMarks) { if (day in none.first..none.last) days[day] = (days[day] ?: DayMarks()).change() }
    items.filter(AgendaItem::open).forEach { item ->
        val own = item.localDay(zone)
        if (item.todo) {
            if (item.hard != own) mark(own) { if (item.late(now, zone)) copy(late = late + 1) else copy(todos = todos + 1) }
            item.hard?.let { mark(it) { copy(deadlines = deadlines + 1) } }
        } else {
            var day = maxOf(own, none.first)
            val end = minOf(item.lastDay(zone), none.last)
            while (day <= end) { mark(day) { copy(events = events + 1) }; day = day.plusDays(1) }
        }
    }
    if (items.none(AgendaItem::recurring)) return none.copy(days = days)
    val from = dayOf(read, zone)
    return none.copy(days = days, since = from.minusDays(REPEATS_BACK_DAYS), until = from.plusDays(REPEATS_AHEAD_DAYS))
}

/**
 * One day: its events, its to-dos (ticked ones too) and those whose real deadline it is, by the clock. What has no clock
 * time on this day is first: all-day items and the deadlines of to-dos planned for another one.
 */
internal fun dayItems(items: List<AgendaItem>, day: LocalDate, zone: ZoneId): List<AgendaItem> = items
    .filter { if (it.todo) !it.dropped && (it.localDay(zone) == day || it.hard == day) else it.open && day in it.localDay(zone)..it.lastDay(zone) }
    .sortedWith(compareBy<AgendaItem>({ !it.allDay && !(it.todo && it.localDay(zone) != day) }, AgendaItem::start, AgendaItem::title))

internal fun dayRows(items: List<AgendaItem>, day: LocalDate, now: Long, zone: ZoneId, ticked: Set<String>): List<AgendaRow> {
    if (items.isEmpty()) return listOf(NoteRow("No to-dos and no events."))
    val today = dayOf(now, zone)
    val wide = items.any { !it.todo }
    return items.mapIndexed { index, item ->
        val place = RowPlace.of(index, items.size)
        if (item.todo) TodoRow(item.id, item.title, dayBits(item, day, now, zone), place, item.id in ticked || item.done, item.recurring, wide,
            urgent = item.hard != null && item.hard <= maxOf(day, today), closed = item.done)
        else eventRow(item, now, zone, place, dated = false, on = day)
    }
}

/** A to-do's second line on [day], which the header names: its deadline there is red like its dot, a do-by day elsewhere is said. */
private fun dayBits(item: AgendaItem, day: LocalDate, now: Long, zone: ZoneId): List<Bit> {
    if (item.done) return listOf(Bit("Done"))
    if (item.hard != day) return todoBits(item, now, zone)
    val own = item.localDay(zone)
    val today = dayOf(now, zone)
    val plan = if (own == day || item.late(now, zone)) todoBits(item.copy(hard = null), now, zone)
        else listOf(Bit(if (own == today) "Do it today" else "Do it by ${dayWord(own, today)}"))
    return listOf(Bit("Real deadline", HubTone.Bad)) + plan
}

/** The header's line about one day: "1 to do, 1 late · 4 events". */
internal fun dayLine(items: List<AgendaItem>, now: Long, zone: ZoneId): String {
    val (todos, events) = items.partition(AgendaItem::todo)
    val (open, done) = todos.partition(AgendaItem::open)
    val late = open.count { it.late(now, zone) }
    return listOfNotNull(
        if (open.isNotEmpty()) "${open.size} to do" + if (late > 0) ", $late late" else "" else "${done.size} done".takeIf { done.isNotEmpty() },
        count(events.size, "event").takeIf { events.isNotEmpty() },
    ).joinToString(" · ").ifEmpty { "Nothing planned" }
}

private fun count(number: Int, what: String) = if (number == 1) "1 $what" else "$number ${what}s"

/** A day for a screen reader: "Friday, January 15, today, 2 events, 1 to do, 1 real deadline". */
internal fun DayMarks?.spoken(day: LocalDate, today: LocalDate): String = listOfNotNull(longDate(day), "today".takeIf { day == today },
    this?.events?.takeIf { it > 0 }?.let { count(it, "event") }, this?.todos?.takeIf { it > 0 }?.let { "$it to do" },
    this?.late?.takeIf { it > 0 }?.let { "$it late" }, this?.deadlines?.takeIf { it > 0 }?.let { count(it, "real deadline") }).joinToString(", ")
