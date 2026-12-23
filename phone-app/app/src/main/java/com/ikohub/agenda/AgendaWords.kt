package com.ikohub.agenda

import com.ikohub.ui.kit.HubTone
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

// The short human lines of the Agenda tab: "Late since Friday", "Tonight at 10:30", "3 days left".

/** A piece of a second line. Red is only for a late item and a real deadline today or passed, warn for one within 3 days. */
internal data class Bit(val text: String, val tone: HubTone = HubTone.Neutral)

private fun pattern(text: String) = DateTimeFormatter.ofPattern(text, Locale.US)
private val clock = pattern("h:mm a")
private val bareClock = pattern("h:mm")
private val shortDay = pattern("MMM d")
private val fullDay = pattern("EEE, MMM d")
private val weekday = pattern("EEEE")
private val shortWeekday = pattern("EEE")
private val spokenDay = pattern("EEEE, MMMM d")
private val month = pattern("MMMM yyyy")
private val shortMonth = pattern("MMM yyyy")

internal fun clockText(time: LocalTime): String = time.format(clock)
internal fun dateText(day: LocalDate): String = day.format(fullDay)
internal fun shortDate(day: LocalDate): String = day.format(shortDay)
internal fun weekdayText(day: LocalDate): String = day.format(shortWeekday)
internal fun longDate(day: LocalDate): String = day.format(spokenDay)
internal fun monthText(day: LocalDate): String = day.format(month)

/** The month a week is in, or both: "Dec 2026 – Jan 2027". */
internal fun weekText(monday: LocalDate): String {
    val sunday = monday.plusDays(6)
    return if (monday.month == sunday.month) monthText(monday) else "${monday.format(shortMonth)} – ${sunday.format(shortMonth)}"
}

/** "today", "tomorrow", "yesterday", "Friday" for the days around, else "Dec 2". */
internal fun dayWord(day: LocalDate, today: LocalDate): String = when (ChronoUnit.DAYS.between(today, day)) {
    0L -> "today"
    1L -> "tomorrow"
    -1L -> "yesterday"
    in -6..6 -> day.format(weekday)
    else -> day.format(shortDay)
}

internal fun AgendaItem.late(now: Long, zone: ZoneId): Boolean =
    todo && open && if (allDay) localDay(zone) < dayOf(now, zone) else start < now

internal fun deadlineBit(hard: LocalDate, today: LocalDate): Bit = when (val left = ChronoUnit.DAYS.between(today, hard)) {
    0L -> Bit("Real deadline today", HubTone.Bad)
    1L -> Bit("Real deadline tomorrow", HubTone.Warn)
    in 2..3 -> Bit("$left days left", HubTone.Warn)
    else -> if (left < 0) Bit("Missed the ${shortDate(hard)} deadline", HubTone.Bad) else Bit("Real deadline ${shortDate(hard)}")
}

/** A to-do's second line. [dated]: it stands in "Later", where no heading names its day. */
internal fun todoBits(item: AgendaItem, now: Long, zone: ZoneId, dated: Boolean = false): List<Bit> {
    val today = dayOf(now, zone)
    val day = item.localDay(zone)
    val time = clockOf(item.start, zone)
    val plan = when {
        item.late(now, zone) -> Bit("Late since ${if (day == today) clockText(time) else dayWord(day, today)}", HubTone.Bad)
        day == today && item.allDay -> Bit("Today")
        day == today -> Bit(if (time.hour >= 17) "Tonight at ${time.format(bareClock)}" else "Today at ${clockText(time)}")
        // Nearly everything is at 10:30 PM: only another time is worth reading.
        item.allDay || time == EVENING -> if (dated) Bit(dateText(day)) else null
        else -> Bit(if (dated) "${dateText(day)} at ${clockText(time)}" else "At ${clockText(time)}")
    }
    return listOfNotNull(plan, item.hard?.let { deadlineBit(it, today) })
}

/** An offer's dates. The do-by day is left out once it is past: the real deadline is what counts then. */
internal fun offerBits(offer: AgendaOffer, now: Long, zone: ZoneId): List<Bit> {
    val today = dayOf(now, zone)
    val day = dayOf(offer.start, zone)
    val plan = if (day < today) null else Bit(if (day == today) "Do it today" else "Do it by ${dayWord(day, today)}")
    return listOfNotNull(plan, offer.hard?.let { deadlineBit(it, today) })
}

/** "until 9:40", "until 1:05 PM" when noon is between, "until Wed, Dec 23" over days; null when it has no length. */
internal fun untilText(item: AgendaItem, zone: ZoneId): String? {
    val from = item.localDay(zone)
    val lastDay = item.lastDay(zone)
    if (item.allDay) return if (lastDay > from) "until ${dateText(lastDay)}" else null
    if (item.end <= item.start) return null
    val start = clockOf(item.start, zone)
    val end = clockOf(item.end, zone)
    return when {
        lastDay > from.plusDays(1) -> "until ${dateText(lastDay)}"
        lastDay == from && (start.hour < 12) == (end.hour < 12) && end > start -> "until ${end.format(bareClock)}"
        else -> "until ${clockText(end)}"
    }
}

/** "The day before and 2 hours before". */
internal fun remindText(item: AgendaItem): String {
    val each = item.remind.sortedDescending().map {
        when {
            it <= 0 -> if (item.todo) "at the time" else "when it starts"
            it == 1440 -> "the day before"
            it % 10_080 == 0 -> if (it == 10_080) "a week before" else "${it / 10_080} weeks before"
            it % 1440 == 0 -> "${it / 1440} days before"
            it == 60 -> "1 hour before"
            it % 60 == 0 -> "${it / 60} hours before"
            else -> "$it min before"
        }
    }
    if (each.isEmpty()) return "No reminder"
    return (if (each.size == 1) each[0] else each.dropLast(1).joinToString(", ") + " and " + each.last()).replaceFirstChar(Char::uppercase)
}

/** What the Add sheet writes as the source, with the moment it was opened. */
internal const val FROM_PHONE = "Home Hub "
/** The server's source of an item made from an offer, with the email's number. */
private const val FROM_MAIL = "mail:"

/** Where an item came from, never as a path: a project's file was written by one of the user's Claude sessions. */
internal fun sourceText(source: String): String {
    if (source.startsWith(FROM_PHONE)) return "You, on the phone"
    if (source.startsWith(FROM_MAIL)) return "Your mail"
    if (source.startsWith("http")) return source.substringAfter("://").substringBefore('/').removePrefix("www.")
    val parts = source.replace('\\', '/').split('/').filter(String::isNotBlank)
    val path = parts.size > 1 || source.endsWith(".md")
    val name = parts.getOrNull(parts.indexOf("projects") + 1)?.takeIf { "projects" in parts } ?: parts.lastOrNull() ?: source
    val words = name.substringBefore(".md").let { if (path || ' ' !in it) it.replace('-', ' ').replace('_', ' ') else it }
    return words.trim().replaceFirstChar(Char::uppercase) + if (path) " · added by Claude" else ""
}

private val address = Regex("https://[^\\s<>\"]+")

/** The page to do it on: the item's own link, else the first one in its notes, unless an email had a hand in those. */
internal fun linkOf(item: AgendaItem): String? = item.link?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
    ?: item.notes?.takeUnless { item.source?.startsWith(FROM_MAIL) == true }?.let { address.find(it) }?.value?.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '\'')
