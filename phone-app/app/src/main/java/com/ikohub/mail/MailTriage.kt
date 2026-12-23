package com.ikohub.mail

import androidx.compose.runtime.Immutable
import com.ikohub.ui.kit.HubTone
import com.ikohub.ui.kit.RowPlace
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

// What the Mail list shows, worked out once when mail arrives: sections, folded groups, due dates. No Compose here.

private const val RECENT_DAYS = 3L
private const val SOON_DAYS = 7L

private val CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
private val WEEKDAY = DateTimeFormatter.ofPattern("EEEE", Locale.US)
private val DAY = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)
private val DAY_YEAR = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US)
private val DUE = DateTimeFormatter.ofPattern("MMM d", Locale.US)
private val DUE_YEAR = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

internal val MailItem.urgent get() = level == "urgent"
internal val MailItem.strong get() = level == "urgent" || level == "important"
internal val MailItem.junk get() = level == "junk"

/** The day it came; never after today, or a phone clock a minute behind would make a second "Today". */
private fun MailItem.day(today: LocalDate, zone: ZoneId): LocalDate = minOf(at.atZone(zone).toLocalDate(), today)
private fun MailItem.recent(today: LocalDate, zone: ZoneId) = day(today, zone) > today.minusDays(RECENT_DAYS)

/**
 * Urgent or important, and either new (the last three days) or with its due date still ahead. The database doesn't know
 * what the user has dealt with, so an old important email without a date stops counting instead of piling up forever.
 */
internal fun MailItem.needsYou(today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Boolean =
    strong && (recent(today, zone) || (deadline != null && deadline >= today))

/** New mail without a label yet (it takes a minute or two): it may still need him, so "nothing needs you" is not the whole truth. */
internal fun MailItem.unsorted(today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Boolean = level == null && recent(today, zone)

@Immutable
internal data class DueLabel(val text: String, val tone: HubTone)

internal fun dueLabel(due: LocalDate, today: LocalDate): DueLabel {
    val days = ChronoUnit.DAYS.between(today, due)
    val date = due.format(if (due.year == today.year || days in 0..180) DUE else DUE_YEAR)
    return when {
        days < -1 -> DueLabel("was due $date", HubTone.Neutral)
        days == -1L -> DueLabel("was due yesterday", HubTone.Neutral)
        days == 0L -> DueLabel("due today", HubTone.Bad)
        days == 1L -> DueLabel("due tomorrow", HubTone.Warn)
        days < SOON_DAYS -> DueLabel("due ${due.format(WEEKDAY)}", HubTone.Warn)
        else -> DueLabel("due $date", HubTone.Neutral)
    }
}

internal fun mailClock(at: Instant, zone: ZoneId = ZoneId.systemDefault()): String = at.atZone(zone).format(CLOCK)

internal fun dayTitle(day: LocalDate, today: LocalDate): String {
    val ago = ChronoUnit.DAYS.between(day, today)
    return when {
        ago <= 0 -> "Today"
        ago == 1L -> "Yesterday"
        ago < 7 -> day.format(WEEKDAY)
        day.year == today.year -> day.format(DAY)
        else -> day.format(DAY_YEAR)
    }
}

/** How the header says when Gmail was last read. Null when the server didn't say. */
internal fun checkedAgo(lastOk: Instant?, now: Instant): String? {
    val minutes = ChronoUnit.MINUTES.between(lastOk ?: return null, now)
    return when {
        minutes < 1 -> "checked just now"
        minutes < 60 -> "checked $minutes min ago"
        minutes < 48 * 60 -> "checked ${minutes / 60} h ago"
        else -> "checked ${minutes / (24 * 60)} days ago"
    }
}

/** One lazy item of the list. */
@Immutable
internal sealed interface MailEntry { val key: String }
@Immutable
internal data class MailHeading(val title: String, val count: Int? = null) : MailEntry { override val key get() = "h:$title" }
/** [byDue]: its section is sorted by due date, so that stands where the time does elsewhere. */
@Immutable
internal data class MailLine(val mail: MailItem, val time: String, val due: DueLabel?, val place: RowPlace, val byDue: Boolean = false) : MailEntry { override val key get() = "m:${mail.id}" }
/** Mail tucked away under one row; [id] names the fold, its rows follow it when [open]. */
@Immutable
internal data class MailFold(val id: String, val text: String, val open: Boolean, val place: RowPlace) : MailEntry { override val key get() = "f:$id" }
/** The good moment: nothing needs him. */
internal data object MailClear : MailEntry { override val key = "clear" }

internal const val EARLIER = "earlier"

private class Group(val rows: List<Pair<MailItem, String>>, val fold: Triple<String, String, List<Pair<MailItem, String>>>? = null)

private fun MutableList<MailEntry>.add(group: Group, today: LocalDate, unfolded: Set<String>, byDue: Boolean = false) {
    val open = group.fold != null && group.fold.first in unfolded
    val hidden = if (open) group.fold!!.third else emptyList()
    val count = group.rows.size + (if (group.fold != null) 1 else 0) + hidden.size
    var at = 0
    fun line(row: Pair<MailItem, String>) = MailLine(row.first, row.second, row.first.deadline?.let { dueLabel(it, today) }, RowPlace.of(at++, count), byDue)
    group.rows.forEach { add(line(it)) }
    group.fold?.let { add(MailFold(it.first, it.second, open, RowPlace.of(at++, count))) }
    hidden.forEach { add(line(it)) }
}

/**
 * The "Needs you" list: what is due within a week by due date, then new mail by day with urgent first, then later due
 * dates; important mail that no longer needs him waits under one row at the end.
 */
internal fun triageEntries(page: MailPage, now: Instant, unfolded: Set<String>, zone: ZoneId = ZoneId.systemDefault()): List<MailEntry> {
    val today = now.atZone(zone).toLocalDate()
    val (needs, earlier) = page.items.partition { it.needsYou(today, zone) }
    fun short(items: List<MailItem>) = items.map { it to mailTime(it.at, now, zone) }
    val soon = needs.filter { it.deadline != null && it.deadline >= today && it.deadline < today.plusDays(SOON_DAYS) }.sortedBy { it.deadline }
    val rest = needs - soon.toSet()
    val (fresh, later) = rest.partition { it.recent(today, zone) }
    return buildList {
        if (needs.isEmpty()) add(MailClear)
        if (soon.isNotEmpty()) { add(MailHeading("Due soon", soon.size)); add(Group(short(soon)), today, unfolded, byDue = true) }
        fresh.groupBy { it.day(today, zone) }.forEach { (day, items) ->
            add(MailHeading(dayTitle(day, today)))
            add(Group(items.sortedByDescending { it.urgent }.map { it to mailClock(it.at, zone) }), today, unfolded)
        }
        if (later.isNotEmpty()) { add(MailHeading("Due later")); add(Group(short(later.sortedBy { it.deadline })), today, unfolded, byDue = true) }
        if (earlier.isNotEmpty()) {
            add(MailHeading("Earlier"))
            val text = if (page.next == null) (if (earlier.size == 1) "1 important email" else "${earlier.size} important emails") else "Important emails"
            add(Group(emptyList(), Triple(EARLIER, text, short(earlier))), today, unfolded)
        }
    }
}

/** Everything by day, each day's junk under one row at its end (once the whole day is loaded, or the row would wander). */
internal fun dayEntries(page: MailPage, now: Instant, unfolded: Set<String>, zone: ZoneId = ZoneId.systemDefault()): List<MailEntry> {
    val today = now.atZone(zone).toLocalDate()
    val days = page.items.groupBy { it.day(today, zone) }.entries.toList()
    return buildList {
        days.forEachIndexed { index, (day, items) ->
            val timed = items.map { it to mailClock(it.at, zone) }
            val whole = index < days.lastIndex || page.next == null
            val junk = timed.filter { it.first.junk }
            val rows = timed.filter { !it.first.junk }
            if (rows.isEmpty() && !whole) return@forEachIndexed
            add(MailHeading(dayTitle(day, today)))
            add(Group(rows, if (junk.isEmpty() || !whole) null else Triple("junk:$day", "${junk.size} filtered out", junk)), today, unfolded)
        }
    }
}

/** Search hits: one list, newest first, nothing hidden. */
internal fun foundEntries(page: MailPage, now: Instant, zone: ZoneId = ZoneId.systemDefault()): List<MailEntry> = buildList {
    add(Group(page.items.map { it to mailTime(it.at, now, zone) }), now.atZone(zone).toLocalDate(), emptySet())
}
