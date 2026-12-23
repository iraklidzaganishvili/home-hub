package com.ikohub.agenda

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToLong

// The agenda the way the user reads it: what to do, today by the clock, then the days ahead. The screen and the widget both
// draw this, so they never disagree about what is due.

/** The day an item belongs to. An all-day item has a date and no moment, so the server's date counts, not the time zone's. */
internal fun AgendaItem.localDay(zone: ZoneId): LocalDate =
    day?.takeIf { allDay } ?: Instant.ofEpochMilli(start).atZone(zone).toLocalDate()

private const val DAY_MS = 24 * 3_600_000.0

/**
 * An event's last day: one that ends at midnight does not reach into the next day. All-day ones are counted in days (23
 * to 25 hours each): their midnight is the calendar's, which in another time zone is the middle of a day.
 */
internal fun AgendaItem.lastDay(zone: ZoneId): LocalDate =
    if (allDay) localDay(zone).plusDays(((end - start) / DAY_MS).roundToLong().coerceAtLeast(1) - 1)
    else maxOf(localDay(zone), Instant.ofEpochMilli(maxOf(start, end - 1)).atZone(zone).toLocalDate())

/** How long a to-do rolls along in To do once it is late. */
private const val ROLLS_DAYS = 7L

/**
 * A week past its do-by day, and past its real deadline if that came later: worth one question, not a place in To do for
 * ever. A repeating one can't be answered (the server refuses), so it is never asked.
 */
internal fun AgendaItem.stale(today: LocalDate, zone: ZoneId): Boolean =
    todo && open && !recurring && maxOf(localDay(zone), hard ?: LocalDate.MIN) <= today.minusDays(ROLLS_DAYS)

/** Its real deadline went by and it was never ticked. */
internal fun AgendaItem.missed(today: LocalDate): Boolean = todo && open && hard != null && hard < today

internal data class AgendaDay(val day: LocalDate, val items: List<AgendaItem>)

/**
 * [todo]: open to-dos for today or late, the ones whose real deadline is closest first, then what is longest late (a missed
 * deadline no longer pushes one up). [ask]: those late for so long that the question is whether the user still wants them,
 * latest first. [today]: today's events, all-day ones first, also those already over. [ahead]: open to-dos and events by day, from tomorrow on. [done]: every ticked
 * to-do the server still sends (60 days back), latest first, so a wrong tick can be taken back also on one long late.
 */
internal data class AgendaView(val now: LocalDate, val todo: List<AgendaItem>, val ask: List<AgendaItem>, val today: List<AgendaItem>,
    val ahead: List<AgendaDay>, val done: List<AgendaItem>)

internal fun agendaView(items: List<AgendaItem>, now: Long, zone: ZoneId = ZoneId.systemDefault()): AgendaView {
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val open = items.filter(AgendaItem::open)
    val byClock = compareBy<AgendaItem>({ !it.allDay }, AgendaItem::start, AgendaItem::title)
    val (ask, todo) = open.filter { it.todo && it.localDay(zone) <= today }.partition { it.stale(today, zone) }
    return AgendaView(today,
        todo.sortedWith(compareBy<AgendaItem, LocalDate?>(nullsLast()) { it.hard?.takeIf { hard -> hard >= today } }
            .thenBy(AgendaItem::start).thenBy(AgendaItem::title)),
        ask.sortedWith(compareByDescending(AgendaItem::start).thenBy(AgendaItem::title)),
        open.filter { !it.todo && it.localDay(zone) <= today && it.lastDay(zone) >= today }.sortedWith(byClock),
        open.filter { it.localDay(zone) > today }.groupBy { it.localDay(zone) }.toSortedMap()
            .map { (day, of) -> AgendaDay(day, of.sortedWith(byClock)) },
        items.filter { it.todo && it.done && !it.dropped }.sortedByDescending(AgendaItem::start))
}
