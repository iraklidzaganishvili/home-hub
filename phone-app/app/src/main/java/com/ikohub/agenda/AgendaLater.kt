package com.ikohub.agenda

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

// Where a tap on Later or Add puts something on the user's calendar. Only plain functions, so tests can pin every one.

/** Most of the user's to-dos end here, and "Tonight" means it. */
internal val EVENING: LocalTime = LocalTime.of(22, 30)

/** The calendar's own time zone: an all-day item is a date there, wherever the phone is. */
private val CALENDAR_ZONE: ZoneId = ZoneId.of("America/New_York")

internal fun dayOf(ms: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
internal fun clockOf(ms: Long, zone: ZoneId): LocalTime = Instant.ofEpochMilli(ms).atZone(zone).toLocalTime()

/** A clock time the spring change skips becomes the one an hour later. */
internal fun momentOf(day: LocalDate, time: LocalTime, zone: ZoneId): Long = ZonedDateTime.of(day, time, zone).toInstant().toEpochMilli()

/** The new start when this item goes to [day], at its own clock time unless [time] says another. */
internal fun AgendaItem.startOn(day: LocalDate, zone: ZoneId, time: LocalTime = clockOf(start, zone)): Long =
    if (allDay) day.atStartOfDay(CALENDAR_ZONE).toInstant().toEpochMilli() else momentOf(day, time, zone)

/** The coming Sunday; on a Sunday, the next one. */
internal fun comingSunday(today: LocalDate): LocalDate = today.with(TemporalAdjusters.next(DayOfWeek.SUNDAY))

/** One tap that moves an item to [start], which is on [day]. */
internal data class LaterChoice(val label: String, val day: LocalDate, val start: Long)

/** Leaves out what is already past and what would change nothing. An event has no "Tonight": nothing happens at 10:30 PM. */
internal fun laterChoices(item: AgendaItem, now: Long, zone: ZoneId): List<LaterChoice> {
    val today = dayOf(now, zone)
    val sunday = comingSunday(today)
    fun to(label: String, day: LocalDate, start: Long = item.startOn(day, zone)) = LaterChoice(label, day, start)
    return listOfNotNull(
        when {
            item.allDay -> to("Today", today)
            item.todo -> to("Tonight", today, item.startOn(today, zone, EVENING)).takeIf { it.start > now }
            else -> null
        },
        to("Tomorrow", today.plusDays(1)),
        to(if (today.dayOfWeek == DayOfWeek.SUNDAY) "Next Sunday" else "Sunday", sunday).takeIf { sunday != today.plusDays(1) },
    ).filter { it.start != item.start && !(item.allDay && it.day == item.localDay(zone)) }
}

/** On the real deadline's own day it is still in time. */
internal fun AgendaItem.passesDeadline(day: LocalDate): Boolean = hard != null && day > hard

/** The default reminders in minutes before [start], without those whose moment is already past. */
internal fun defaultRemind(todo: Boolean, start: Long, now: Long): List<Int> =
    (if (todo) listOf(1440, 120) else listOf(1440, 60)).filter { start - it * 60_000L > now }

/** An end at or before the start's clock time is on the next day. */
internal fun endOf(day: LocalDate, start: LocalTime, end: LocalTime, zone: ZoneId): Long =
    momentOf(if (end > start) day else day.plusDays(1), end, zone)

/**
 * What to send when Add is tapped again after [earlier] got no answer: the very same request if the user changed nothing. The
 * server makes the item's id from the request, so the same one can't make a second item; reminders counted anew could,
 * when one of them went past in between.
 */
internal fun AgendaNew.again(earlier: AgendaNew?): AgendaNew =
    if (earlier != null && copy(remind = earlier.remind) == earlier) earlier else this
