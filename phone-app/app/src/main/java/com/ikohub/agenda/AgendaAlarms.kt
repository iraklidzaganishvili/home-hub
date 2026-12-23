package com.ikohub.agenda

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.ikohub.attempt
import java.time.ZoneId

/**
 * When reminders fire. The phone works it out from its own copy and sets an exact alarm for the next moment; whatever
 * wakes it posts everything due by then, so it does not matter which alarm came late or was lost.
 */
internal object AgendaAlarms {
    /** A reminder missed for this long (the phone was off) no longer fires. */
    const val LATE_MS = 12 * 3600_000L
    private const val MINUTE_MS = 60_000L
    private const val REMEMBER_MS = 7 * 86_400_000L
    /** One of the item's own reminders this close, before or after, makes a ping useless. */
    private const val NEAR_MS = 3 * 3600_000L

    /**
     * [post]: items to notify about now, once each, first those in [own]: a reminder of theirs or an "In 1 hour" came, not
     * just a ping. [due]: the latest moment of each that came. [wakeAt]: the next moment, null when nothing is ahead;
     * [ownAt]: the next one that is not a ping.
     */
    data class Plan(val post: List<AgendaItem>, val fired: Set<AgendaMoment>, val snoozes: Map<String, AgendaSnooze>, val wakeAt: Long?,
        val due: Map<String, Long>, val own: Set<String>, val ownAt: Long?)

    private fun moments(item: AgendaItem) = item.remind.map { AgendaMoment(item.id, item.start - it * MINUTE_MS) }

    private fun alone(item: AgendaItem, at: Long) = moments(item).none { it.at in at - NEAR_MS..at + NEAR_MS }

    private fun mornings(item: AgendaItem, times: AgendaTimes, zone: ZoneId): List<Long> =
        if (!item.todo || !item.open || item.hard == null) emptyList() else (2L downTo 0L).map { momentOf(item.hard.minusDays(it), times.morning, zone) }

    private fun evening(item: AgendaItem, times: AgendaTimes, zone: ZoneId): Long? =
        if (!item.todo || !item.open || item.recurring || !times.evenings) null else momentOf(item.localDay(zone), times.evening, zone)

    /** In the morning of the real deadline's day and of the 2 days before it. */
    fun deadlinePings(item: AgendaItem, times: AgendaTimes, zone: ZoneId): List<Long> = mornings(item, times, zone).filter { alone(item, it) }

    /** In the evening of the day to do it, also when its clock time is past by then. A repeating one can't be ticked, so it has none. */
    fun eveningPing(item: AgendaItem, times: AgendaTimes, zone: ZoneId): Long? = evening(item, times, zone)?.takeIf { alone(item, it) }

    /** What rings beside the items' own reminders, by item. An item whose dates make no sense has none, and costs the others nothing. */
    private fun pings(items: List<AgendaItem>, times: AgendaTimes?, zone: ZoneId): Map<String, Set<AgendaMoment>> =
        if (times == null) emptyMap() else items.filter { it.todo && it.open }.onePerSeries().associate { item ->
            item.id to attempt { (deadlinePings(item, times, zone) + listOfNotNull(eveningPing(item, times, zone))).mapTo(HashSet()) { AgendaMoment(item.id, it) } }
                .getOrDefault(emptySet())
        }

    /**
     * Pings already past when the phone first hears of them, to be remembered silently: the item is new, opened again or has
     * other dates than [before], or the times are others than they [was] (null: the first run of a version that has pings).
     */
    fun overtaken(before: List<AgendaItem>, was: AgendaTimes?, items: List<AgendaItem>, times: AgendaTimes, now: Long, zone: ZoneId): Set<AgendaMoment> {
        val known = pings(before, was, zone).values.flatten().toSet()
        return pings(items, times, zone).values.flatten().filterTo(HashSet()) { it.at in (now - REMEMBER_MS)..now && it !in known }
    }

    /**
     * Pings dealt with by the clock of the time zone he has left ([from], [was]), as the moments they are here: that same
     * morning comes once more when he lands further west, and is missed when he lands further east.
     */
    fun carried(items: List<AgendaItem>, fired: Set<AgendaMoment>, was: AgendaTimes, from: ZoneId, times: AgendaTimes, zone: ZoneId): Set<AgendaMoment> =
        items.flatMapTo(HashSet()) { item ->
            attempt {
                val evenings = evening(item, was, from)?.let { old -> evening(item, times, zone)?.let { old to it } }
                (mornings(item, was, from).zip(mornings(item, times, zone)) + listOfNotNull(evenings))
                    .filter { (old, _) -> AgendaMoment(item.id, old) in fired }.map { (_, here) -> AgendaMoment(item.id, here) }
            }.getOrDefault(emptyList())
        }

    /** Every reminder of it is past, so nothing would ring any more. */
    fun spent(item: AgendaItem, now: Long) = moments(item).none { it.at > now }

    /** What the first sync remembers silently. */
    fun past(items: List<AgendaItem>, now: Long): Set<AgendaMoment> =
        items.flatMap(::moments).filterTo(HashSet()) { it.at in (now - REMEMBER_MS)..now }

    /** Without [times], only the items' own reminders. */
    fun plan(items: List<AgendaItem>, fired: Set<AgendaMoment>, snoozes: Map<String, AgendaSnooze>, now: Long, times: AgendaTimes? = null,
        zone: ZoneId = ZoneId.systemDefault()): Plan {
        val pings = pings(items, times, zone)
        val post = ArrayList<AgendaItem>()
        val ahead = ArrayList<Long>()
        val ownAhead = ArrayList<Long>()
        val own = HashSet<String>()
        val handled = HashSet<AgendaMoment>()
        val latest = HashMap<String, Long>()
        for (item in items.filter(AgendaItem::open)) {
            val (past, future) = moments(item).filter { it !in fired }.partition { it.at <= now }
            val due = past.filter { now - it.at < LATE_MS }
            val snooze = snoozes[item.id]?.takeIf { it.start == item.start }?.at
            val (pingsPast, pingsAhead) = pings[item.id].orEmpty().filter { it !in fired }.partition { it.at <= now }
            // Missed, it still says something on its own day, never on another.
            val pinged = pingsPast.filter { dayOf(it.at, zone) == dayOf(now, zone) }
            // "In 1 hour" is still running: he has said when to ring.
            val rings = if (snooze != null && snooze > now) due else due + pinged
            val again = snooze?.takeIf { it <= now && now - it < LATE_MS }
            val came = rings.map { it.at } + listOfNotNull(again)
            if (due.isNotEmpty() || again != null) own += item.id
            if (came.isNotEmpty()) { post += item; latest[item.id] = came.max() }
            handled += due + pinged
            pingsAhead.mapTo(ahead) { it.at }
            future.mapTo(ownAhead) { it.at }
            if (snooze != null && snooze > now) ownAhead += snooze
        }
        // Moments ahead of now stay remembered too: the clock may have been set back.
        return Plan(post.sortedWith(compareBy({ it.id !in own }, AgendaItem::start)), fired.filterTo(handled) { it.at > now - REMEMBER_MS },
            snoozes.filterValues { it.at > now }, (ahead + ownAhead).minOrNull(), latest, own, ownAhead.minOrNull())
    }

    /**
     * Replaces the alarm for the next moment. An exact while-idle alarm fires in Doze; an app that holds USE_EXACT_ALARM
     * gets 72 of them an hour there (AOSP AlarmManagerService), so reminders minutes apart each fire on time.
     */
    fun arm(context: Context, at: Long?) = set(context, AgendaReceiver.ALARM, at)

    /**
     * A second alarm a minute after [from], for when the work of the first is never finished (Android ended the app, a
     * post or the save failed). It is moved on only once everything due is posted and saved, so it normally never rings.
     */
    fun recover(context: Context, from: Long?) = set(context, AgendaReceiver.RECOVER, from?.plus(MINUTE_MS))

    private fun set(context: Context, action: String, at: Long?) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val wake = PendingIntent.getBroadcast(context, 0, Intent(context, AgendaReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        when {
            at == null -> alarms.cancel(wake)
            alarms.canScheduleExactAlarms() -> alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, wake)
            // Only Android 12, where the exact-alarm permission is a different one.
            else -> alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, wake)
        }
    }
}
