package com.ikohub.agenda

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.ikohub.MainActivity
import com.ikohub.R
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One notification per item: a later reminder takes the place of the earlier one and sounds again. And one for the morning. */
internal object AgendaNotify {
    const val OPEN = "com.ikohub.OPEN_AGENDA"
    const val ID = "agenda_id"
    /** With [OPEN]: true opens the Agenda ready to add something. */
    const val ADD = "agenda_add"
    const val CHANNEL = "agenda"
    private const val TAG = "agenda:"
    /** The group's own entry, not a reminder. Cancelling it takes every reminder with it. */
    const val GROUP = "agenda-group"
    /** The morning summary. Not under [TAG], so nothing takes it for an item. */
    const val MORNING = "agenda-morning"
    private const val EXTRA_START = "com.ikohub.agenda.start"
    private const val EXTRA_DUE = "com.ikohub.agenda.due"
    /** Without one Android 16 takes a notification away after 3 days, and the group takes every reminder along. */
    private const val STAYS_MS = 365 * 86_400_000L
    /** Android still reports a group for a moment after it was cancelled. */
    private const val LINGERS_MS = 2_000L
    @Volatile private var ungrouped = -LINGERS_MS

    /** What the shade shows for one item. [due]: the moment it rang for. */
    data class Shown(val start: Long, val text: String, val due: Long = 0)

    /** Opening the app must not clear a reminder: nothing in the app shows it yet as something to act on. The morning summary goes. */
    fun isAgenda(tag: String?) = tag != null && (tag.startsWith(TAG) || tag == GROUP)

    fun shown(context: Context): Map<String, Shown> = manager(context).activeNotifications.filter { it.tag?.startsWith(TAG) == true }.associate {
        val extras = it.notification.extras
        it.tag.removePrefix(TAG) to Shown(extras.getLong(EXTRA_START), extras.getCharSequence(NotificationCompat.EXTRA_TEXT).toString(),
            extras.getLong(EXTRA_DUE))
    }

    /** The moment the summary in the shade is for; null when there is none. */
    fun morning(context: Context): Long? = manager(context).activeNotifications.find { it.tag == MORNING }?.notification?.extras?.getLong(EXTRA_DUE)

    /** Shown reminders that no longer hold: the item is done, dropped, gone or moved. */
    fun outdated(shown: Map<String, Shown>, items: List<AgendaItem>): Set<String> {
        val open = items.filter(AgendaItem::open).associateBy(AgendaItem::id)
        return shown.filter { (id, was) -> open[id]?.start != was.start }.keys
    }

    private val day = DateTimeFormatter.ofPattern("EEEE, MMM d", Locale.US)
    private val clock = DateTimeFormatter.ofPattern("h:mm a", Locale.US)

    /** "Due tonight at 10:30 PM", "Was due at 10:30 PM" later that night, "Tomorrow at 9:00 AM", "Due Sunday, Jan 10 · Real deadline Jan 17", "Was due yesterday at 10:30 PM · Real deadline today". */
    fun text(item: AgendaItem, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val start = Instant.ofEpochMilli(item.start).atZone(zone)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val date: LocalDate = item.day?.takeIf { item.allDay } ?: start.toLocalDate()
        val name = when (date) {
            today -> if (!item.allDay && start.hour >= 17) "tonight" else "today"
            today.plusDays(1) -> "tomorrow"
            today.minusDays(1) -> "yesterday"
            else -> date.format(day)
        }
        val past = if (item.allDay) date < today else now - item.start >= 60_000
        val time = "at ${start.format(clock)}"
        val at = if (item.allDay) name else if (past && date == today) time else "$name $time"
        val line = when {
            item.todo -> if (past) "Was due $at" else "Due $at"
            past -> if (item.allDay) "Was $at" else "Started $at"
            else -> at.replaceFirstChar(Char::uppercase)
        }
        return listOfNotNull(line, item.hard?.let { deadlineWords(it, today) }).joinToString(" · ")
    }

    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)

    /**
     * The group goes with the last thing in it, and would take any other along: hence only under the settle lock, and
     * [ringing] says what must stay, because Android reports a reminder as shown only a while after it was posted.
     * [morning]: the summary stands; without it, it goes too.
     */
    fun cancel(context: Context, ids: Set<String>, ringing: Set<String>, morning: Boolean) {
        ids.forEach { manager(context).cancel(TAG + it, 0) }
        if (!morning) manager(context).cancel(MORNING, 0)
        if (morning || (shown(context).keys + ringing - ids).isNotEmpty()) return
        manager(context).cancel(GROUP, 0)
        ungrouped = SystemClock.elapsedRealtime()
    }

    /**
     * There before any reminder is: Android 16 puts an app's loose notifications in a group of its own making and
     * silences each one that joins, so a reminder beside an unanswered one made no sound.
     */
    private fun group(context: Context) {
        if (SystemClock.elapsedRealtime() - ungrouped !in 0 until LINGERS_MS && manager(context).activeNotifications.any { it.tag == GROUP }) return
        ungrouped = -LINGERS_MS
        manager(context).notify(GROUP, 0, NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_hub_notification).setContentTitle("Agenda")
            .setGroup(GROUP).setGroupSummary(true).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setContentIntent(open(context)).setTimeoutAfter(STAYS_MS).build())
    }

    /** The data URI keeps each item's PendingIntents its own, so a tap never acts on another item. */
    private fun uri(id: String): Uri = Uri.Builder().scheme("ikohub").authority("agenda").appendPath(id).build()

    fun act(context: Context, id: String, action: String): PendingIntent = PendingIntent.getBroadcast(context, 0,
        Intent(context, AgendaReceiver::class.java).setAction(action).setData(uri(id)).putExtra(ID, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Opens the Agenda, on one item when [id] is given. Extras don't tell PendingIntents apart, so [add] has its own code. */
    fun open(context: Context, id: String? = null, add: Boolean = false): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).setAction(OPEN)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (id != null) intent.setData(uri(id)).putExtra(ID, id)
        if (add) intent.putExtra(ADD, true)
        return PendingIntent.getActivity(context, if (add) 1 else 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /**
     * [silent]: only the words changed ("tomorrow" became "today"), or it already rang for [due]. It stays until the user acts
     * on it or swipes it away.
     */
    fun post(context: Context, item: AgendaItem, text: String, silent: Boolean = false, due: Long = 0) {
        val open = open(context, item.id)
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_hub_notification)
            .setContentTitle(item.title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setGroup(GROUP).setSilent(silent).setContentIntent(open).setTimeoutAfter(STAYS_MS)
            .setDeleteIntent(act(context, item.id, AgendaReceiver.SWIPED))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addExtras(Bundle().apply { putLong(EXTRA_START, item.start); putLong(EXTRA_DUE, due) })
        // The server refuses to change one occurrence of a recurring item, so Done would never stick there.
        if (item.todo && !item.recurring) builder.addAction(0, "Done", act(context, item.id, AgendaReceiver.DONE))
        builder.addAction(0, "In 1 hour", act(context, item.id, AgendaReceiver.SNOOZE)).addAction(0, "Open", open)
        send(context, TAG + item.id, builder)
    }

    /**
     * The day in a few lines, for the moment [at]. It goes at midnight ([until]), when he swipes it or opens the app, and
     * the receiver hears of the first two, so the group does not stay behind alone.
     */
    fun postMorning(context: Context, words: MorningWords, at: Long, now: Long, until: Long, silent: Boolean) = send(context, MORNING,
        NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_hub_notification)
            .setContentTitle(words.title).setContentText(words.short)
            .setStyle(NotificationCompat.BigTextStyle().bigText(words.lines.joinToString("\n")))
            .setGroup(GROUP).setSilent(silent).setContentIntent(open(context)).setAutoCancel(true).setTimeoutAfter(until - now)
            .setDeleteIntent(act(context, "$now", AgendaReceiver.MORNING_GONE))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addExtras(Bundle().apply { putLong(EXTRA_DUE, at) }))

    private fun send(context: Context, tag: String, builder: NotificationCompat.Builder) = manager(context).run {
        createNotificationChannel(NotificationChannel(CHANNEL, "Agenda", NotificationManager.IMPORTANCE_HIGH))
        group(context)
        notify(tag, 0, builder.build())
    }
}
