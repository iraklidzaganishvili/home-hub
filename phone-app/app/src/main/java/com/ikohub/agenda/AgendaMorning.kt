package com.ikohub.agenda

import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/**
 * What the phone remembers of the morning summary. [said]: the moment of the last one that is dealt with: posted, without
 * anything to say, or passed over. [up]: when the one in the shade was posted, null once it is gone.
 */
internal data class AgendaSummary(val said: Long = 0, val up: Long? = null)

/** The morning summary: one notification for the day, not for an item. It comes once a day, again only at a later time he has just chosen. */
internal object AgendaMorning {
    /** Later than this the morning is over, and the summary is left out. */
    private const val LATE_MS = 4 * 3600_000L

    private fun on(day: LocalDate, times: AgendaTimes, zone: ZoneId) = momentOf(day, times.morning, zone)

    /** Today's moment when it has come and is not dealt with. */
    fun due(now: Long, said: Long, times: AgendaTimes, zone: ZoneId): Long? {
        val today = dayOf(now, zone)
        return on(today, times, zone).takeIf { times.summary && now - it in 0 until LATE_MS && dayOf(said, zone) != today }
    }

    /** The next moment to wake up for. */
    fun next(now: Long, said: Long, times: AgendaTimes, zone: ZoneId): Long? {
        val today = dayOf(now, zone)
        return if (!times.summary) null
        else on(today, times, zone).takeIf { it > now && dayOf(said, zone) != today } ?: on(today.plusDays(1), times, zone)
    }

    /**
     * After a change in Settings, or on the first run of a version that has the summary ([was] null): today's moment is
     * passed over when it is already past, and comes when it is still ahead, also if he had one at the old time.
     */
    fun said(said: Long, was: AgendaTimes?, times: AgendaTimes, now: Long, zone: ZoneId): Long {
        if (was != null && was.morning == times.morning && was.summary == times.summary) return said
        val today = on(dayOf(now, zone), times, zone)
        return if (today <= now) today else if (was?.morning != times.morning) 0 else said
    }
}

/** [short]: what fits while the notification is folded. */
internal class MorningWords(val title: String, val lines: List<String>) {
    val short get() = lines.take(3).joinToString(" · ")
}

private const val LINES = 6
private const val TITLE_MAX = 48

/** Null when there is nothing to say. What it counts and calls late is what the Agenda tab shows. */
internal fun morningWords(state: AgendaState, now: Long, zone: ZoneId): MorningWords? {
    val view = agendaView(state.items, now, zone)
    val today = view.now
    val deadlines = state.items.filter { it.todo && it.open && it.hard != null && it.hard in today.minusDays(1)..today.plusDays(2) }.onePerSeries()
        .sortedWith(compareBy({ if (it.hard == today) 0 else 1 }, AgendaItem::hard, AgendaItem::start))
    val (late, due) = (view.todo - deadlines.toSet()).sortedBy(AgendaItem::start).partition { it.localDay(zone) < today }
    // One that began on an earlier day was news then: a winter break is not worth a line every morning.
    val events = view.today.filter { it.localDay(zone) == today && (it.allDay || maxOf(it.start, it.end) > now) }
    val lines = deadlines.map { "${deadlineWords(checkNotNull(it.hard), today)}: ${it.cut}" } +
        (due + late).map { "${dueWords(it, now, zone)}: ${it.cut}" } +
        events.map { if (it.allDay) "All day: ${it.cut}" else if (it.start <= now) "Now: ${it.cut}" else "${clockText(clockOf(it.start, zone))} ${it.cut}" }
    val offers = state.offered.size
    val asks = view.ask.size
    val all = lines.take(LINES) + listOfNotNull(
        if (lines.size > LINES) "+${lines.size - LINES} more" else null,
        if (offers > 0) "$offers ${if (offers == 1) "deadline" else "deadlines"} found in your mail" else null,
        if (asks == 1) "1 old to-do: still want it?" else if (asks > 1) "$asks old to-dos: still want them?" else null)
    if (all.isEmpty()) return null
    // A real deadline today counts, also when he had planned it for a later day.
    val todo = (view.todo + deadlines.filter { it.hard == today }).distinct().size
    val from = events.firstOrNull { !it.allDay }?.let { " ${if (events.size == 1) "at" else "from"} ${clockText(clockOf(it.start, zone))}" }.orEmpty()
    val counts = listOfNotNull(if (todo > 0) "$todo to do" else null,
        if (events.isEmpty()) null else "${events.size} ${if (events.size == 1) "event" else "events"}$from")
    return MorningWords("${today.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.US)}: ${counts.joinToString(", ").ifEmpty { "nothing due today" }}", all)
}

/** Why a to-do for today or an earlier day is in the list. */
private fun dueWords(item: AgendaItem, now: Long, zone: ZoneId): String {
    val today = dayOf(now, zone)
    val time = clockOf(item.start, zone)
    return when {
        item.missed(today) -> deadlineWords(checkNotNull(item.hard), today)
        item.late(now, zone) -> todoBits(item, now, zone).first().text
        item.allDay -> "Today"
        time.hour >= 17 -> "Tonight"
        else -> "By ${clockText(time)}"
    }
}

/** A title in one short line: the reason before it must stay in sight. */
private val AgendaItem.cut: String get() = title.replace(Regex("\\s+"), " ").let { if (it.length > TITLE_MAX) it.take(TITLE_MAX - 1).trimEnd() + "…" else it }

/** "Real deadline today", "Real deadline Friday", "Missed the Dec 18 deadline". */
internal fun deadlineWords(hard: LocalDate, today: LocalDate): String =
    if (hard < today) deadlineBit(hard, today).text else "Real deadline ${dayWord(hard, today)}"

/** The occurrences of a repeating item carry the same real deadline: it counts once, for the first of them. */
internal fun List<AgendaItem>.onePerSeries(): List<AgendaItem> =
    sortedBy(AgendaItem::start).distinctBy { if (it.recurring) it.uid to it.hard else it.id }
