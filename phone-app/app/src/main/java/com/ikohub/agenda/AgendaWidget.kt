package com.ikohub.agenda

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Paint
import android.os.Bundle
import android.text.SpannableString
import android.text.style.StrikethroughSpan
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import androidx.core.os.BundleCompat
import com.ikohub.HubColors
import com.ikohub.R
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One line of the widget. [label]: the time or day in front, empty under a line of the same day; null for a to-do of
 * today, which has its ring there. [trail]: the quiet word at the end. [spoken]: the whole line for TalkBack.
 */
internal data class WidgetRow(val item: AgendaItem, val label: String?, val trail: String?, val urgent: Boolean, val ticked: Boolean,
    val spoken: String)

/** [more]: how many of today's did not fit. [free]: nothing is left for today, which takes a line of its own. */
internal data class WidgetRows(val rows: List<WidgetRow>, val more: Int, val free: Boolean)

private val date = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)
private val weekday = DateTimeFormatter.ofPattern("EEE", Locale.US)
private val short = DateTimeFormatter.ofPattern("MMM d", Locale.US)
private val clock = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
private val bare = DateTimeFormatter.ofPattern("h:mm", Locale.US)

/** An event that is over leaves the widget; the app still shows it. */
private fun AgendaView.coming(now: Long) = today.filter { it.allDay || it.end > now || it.start > now }

/**
 * What fits in [lines]: to-dos, today's coming events, then the days ahead. When today alone is too long the last line
 * says how much is missing, and the next event keeps a line: a pile of late to-dos must not hide the next class.
 * [ticked]: the uids just ticked. [wide]: room for a word at the end and for AM or PM.
 */
internal fun widgetRows(view: AgendaView, now: Long, lines: Int, wide: Boolean, ticked: Set<String> = emptySet(),
    zone: ZoneId = ZoneId.systemDefault()): WidgetRows {
    val today = view.now
    fun time(at: Long) = Instant.ofEpochMilli(at).atZone(zone).format(clock)

    fun todo(item: AgendaItem): WidgetRow {
        val day = item.localDay(zone)
        val late = if (item.allDay) day < today else item.start <= now
        val urgent = late || item.hard?.let { it <= today } == true
        val word = when {
            item.hard == today -> "Last day"
            day < today -> day.format(short)
            item.allDay -> null
            else -> time(item.start)
        }
        val gone = item.uid in ticked
        return WidgetRow(item, null, word.takeIf { wide && !gone }, urgent, gone,
            listOfNotNull(item.title, if (gone) "done" else if (late) "late" else null, word).joinToString(", "))
    }

    fun event(item: AgendaItem): WidgetRow {
        val on = !item.allDay && item.start <= now
        val said = if (item.allDay) "All day" else if (on) "Now" else time(item.start)
        val label = if (item.allDay || on || wide) said else Instant.ofEpochMilli(item.start).atZone(zone).format(bare)
        val until = item.end.takeIf { on && Instant.ofEpochMilli(it).atZone(zone).toLocalDate() == today }?.let { "until ${time(it)}" }
        return WidgetRow(item, label, until.takeIf { wide }, false, false, listOfNotNull(said, item.title, until).joinToString(", "))
    }

    fun ahead(day: LocalDate, item: AgendaItem, first: Boolean): WidgetRow {
        val name = when {
            day == today.plusDays(1) && wide -> "Tomorrow"
            day < today.plusDays(7) -> day.format(weekday)
            else -> day.format(short)
        }
        val at = if (item.todo || item.allDay) null else time(item.start)
        return WidgetRow(item, if (first) name else "", at.takeIf { wide }, false, false, listOfNotNull(name, item.title, at).joinToString(", "))
    }

    val events = view.coming(now)
    val all = view.todo.size + events.size
    if (all > lines) {
        val room = maxOf(1, lines - 1)
        val kept = minOf(events.size, maxOf(room - view.todo.size, if (room > 1) 1 else 0))
        val rows = view.todo.take(room - kept).map(::todo) + events.take(kept).map(::event)
        return WidgetRows(rows, all - rows.size, false)
    }
    val next = view.ahead.flatMap { day -> day.items.mapIndexed { i, item -> ahead(day.day, item, i == 0) } }
    return WidgetRows(view.todo.map(::todo) + events.map(::event) + next.take(maxOf(0, lines - maxOf(1, all))), 0, all == 0)
}

/** When the widget says something else though nothing changed: a to-do turns late, an event starts or ends, midnight. */
internal fun nextLook(view: AgendaView, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
    (view.todo.map { it.start } + view.today.flatMap { listOf(it.start, it.end) }).filter { it > now }
        .plus(view.now.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()).min()

/**
 * What to do today and what is next, on the home screen. Plain RemoteViews like the usage widget. It draws the phone's
 * saved copy; [Agenda.settle] redraws it after every change, and an alarm of its own when only time has passed.
 */
class AgendaWidget : AppWidgetProvider() {
    companion object {
        private const val LOOK = "com.ikohub.agenda.LOOK"
        /** A ticked row stays in its place this long, so the rows below don't slide under a finger on its way to them. */
        private const val STAY_MS = 10_000L
        private const val HEAD_DP = 40f
        private const val FOOT_DP = 6f
        private const val EDGE_DP = 16f
        private const val ADD_DP = 52f
        /** The least and the most a line takes; between them the lines share the height. */
        private const val LINE_DP = 34f
        private const val LINE_MAX_DP = 48f
        private const val WIDE_DP = 240f
        private val USUAL = SizeF(320f, 180f)

        private val drawing = Mutex()
        /** Uid and moment of what was just ticked. */
        private val ticked = HashMap<String, Long>()

        /**
         * Redraws every placed widget and sets the alarm for its next look. Never throws, whatever goes wrong: reminders
         * run through the caller.
         */
        internal suspend fun refresh(context: Context, now: Long = System.currentTimeMillis()) {
            runCatching {
                // One at a time, each reading the state itself, so the last one drawn is the newest.
                drawing.withLock {
                    val manager = AppWidgetManager.getInstance(context)
                    val ids = manager.getAppWidgetIds(ComponentName(context, AgendaWidget::class.java))
                    if (ids.isEmpty()) return
                    val state = Agenda.state(context)
                    state.edits.filter { it.change == AgendaChange.Done && it.value != 0L && now - it.at in 0 until STAY_MS }
                        .forEach { ticked[it.uid] = it.at }
                    val leave = ticked.values.maxOrNull()?.plus(STAY_MS)
                    if (leave != null && leave - now !in 1..STAY_MS) ticked.clear()
                    val view = agendaView(state.items.map { if (it.done && it.uid in ticked) it.copy(done = false) else it }, now)
                    // Before the drawing: one that fails is tried again at the next look.
                    arm(context, minOf(nextLook(view, now), leave?.takeIf { ticked.isNotEmpty() } ?: Long.MAX_VALUE))
                    // A lost copy knows no items, which does not mean there is nothing to do.
                    val synced = (state.lastSync ?: 0L) != 0L
                    for (id in ids) {
                        val sizes = sizes(manager.getAppWidgetOptions(id)).associateWith { draw(context, view, synced, now, it, ticked.keys) }
                        manager.updateAppWidget(id, sizes.values.singleOrNull() ?: RemoteViews(sizes))
                    }
                }
            }
        }

        private fun look(context: Context): PendingIntent = PendingIntent.getBroadcast(context, 0,
            Intent(context, AgendaWidget::class.java).setAction(LOOK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        /**
         * Not a waking alarm: with the screen off nobody looks, and Android delivers it as soon as the phone is awake.
         * It is no while-idle alarm either, so it takes nothing from what [AgendaAlarms] may use of those.
         */
        private fun arm(context: Context, at: Long) {
            val alarms = context.getSystemService(AlarmManager::class.java)
            if (alarms.canScheduleExactAlarms()) alarms.setExact(AlarmManager.RTC, at, look(context))
            else alarms.set(AlarmManager.RTC, at, look(context))
        }

        /** The sizes the launcher may show it at; one that tells only the limits means portrait and landscape by them. */
        private fun sizes(options: Bundle): List<SizeF> {
            val told = BundleCompat.getParcelableArrayList(options, AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java).orEmpty()
            fun of(width: String, height: String) = SizeF(options.getInt(width).toFloat(), options.getInt(height).toFloat())
            val limits = listOf(of(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT),
                of(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT))
            return listOf(told, limits).map { all -> all.filter { it.width > 0 && it.height > 0 }.distinct().take(4) }
                .firstOrNull { it.isNotEmpty() } ?: listOf(USUAL)
        }

        internal fun draw(context: Context, view: AgendaView, synced: Boolean, now: Long, size: SizeF, ticked: Set<String> = emptySet()):
            RemoteViews {
            val screen = context.resources.displayMetrics
            fun px(sp: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, screen)
            val height = size.height - HEAD_DP - FOOT_DP
            // The font size the user set decides how many lines fit, not only how big they are.
            val line = maxOf(LINE_DP, px(15f) / screen.density * 1.35f + 8)
            val wide = size.width * 15 * screen.density / px(15f) >= WIDE_DP

            val rv = RemoteViews(context.packageName, R.layout.widget_agenda)
            val head = Paint().apply { textSize = px(14f); isFakeBoldText = true }
            val fits = head.measureText(view.now.format(date)) / screen.density < size.width - ADD_DP - EDGE_DP - 4
            rv.setTextViewText(R.id.agenda_date, view.now.format(if (fits) date else short))
            rv.setOnClickPendingIntent(R.id.agenda_date, AgendaNotify.open(context))
            rv.setOnClickPendingIntent(android.R.id.background, AgendaNotify.open(context))
            rv.setOnClickPendingIntent(R.id.agenda_add, AgendaNotify.open(context, add = true))
            rv.removeAllViews(R.id.agenda_rows)
            fun note(text: String, lines: Int = 1) = rv.addView(R.id.agenda_rows, RemoteViews(context.packageName, R.layout.widget_agenda_note).apply {
                setTextViewText(R.id.agenda_note, text)
                setInt(R.id.agenda_note, "setMaxLines", lines)
                setOnClickPendingIntent(R.id.agenda_note, AgendaNotify.open(context))
            })
            if (!synced) {
                note(context.getString(R.string.agenda_widget_first), lines = 5)
                return rv
            }
            val shown = widgetRows(view, now, maxOf(1, (height / line).toInt()), wide, ticked)
            val lines = shown.rows.size + (if (shown.free) 1 else 0) + (if (shown.more > 0) 1 else 0)
            rv.setFloat(R.id.agenda_rows, "setWeightSum", maxOf(lines.toFloat(), height / maxOf(line, LINE_MAX_DP)))
            val pen = Paint().apply { textSize = px(13f) }
            val column = shown.rows.maxOfOrNull { pen.measureText(it.label.orEmpty()) / screen.density } ?: 0f
            if (shown.free) note(if (wide) "Nothing to do today" else "Nothing today")
            shown.rows.forEach { rv.addView(R.id.agenda_rows, row(context, it, column + 2, wide)) }
            if (shown.more > 0) note("+${shown.more} more")
            return rv
        }

        /** [column]: the width all labels share, so the titles line up. */
        private fun row(context: Context, row: WidgetRow, column: Float, wide: Boolean): RemoteViews {
            val rv = RemoteViews(context.packageName, R.layout.widget_agenda_row)
            val item = row.item
            fun show(id: Int, on: Boolean) = rv.setViewVisibility(id, if (on) View.VISIBLE else View.GONE)
            val quiet = HubColors.onSurfaceVariant.toArgb()
            val word = if (row.urgent && !row.ticked) HubColors.error.toArgb() else quiet

            // The server refuses to change one occurrence of a recurring item, so it gets no ring.
            val ring = row.label == null && !item.recurring
            show(R.id.agenda_ring, ring)
            if (ring) {
                rv.setCompoundButtonChecked(R.id.agenda_ring, row.ticked)
                rv.setBoolean(R.id.agenda_ring, "setEnabled", !row.ticked)
                rv.setContentDescription(R.id.agenda_ring, item.title)
                rv.setColorStateList(R.id.agenda_ring, "setButtonTintList", ColorStateList.valueOf(
                    if (row.ticked || row.urgent) word else HubColors.primary.toArgb()))
                if (!row.ticked) rv.setOnCheckedChangeResponse(R.id.agenda_ring,
                    RemoteViews.RemoteResponse.fromPendingIntent(AgendaNotify.act(context, item.id, AgendaReceiver.DONE)))
            }
            show(R.id.agenda_repeat, row.label == null && item.recurring)
            rv.setInt(R.id.agenda_repeat, "setColorFilter", word)
            show(R.id.agenda_label, row.label != null)
            rv.setTextViewText(R.id.agenda_label, row.label)
            rv.setViewLayoutWidth(R.id.agenda_label, column, TypedValue.COMPLEX_UNIT_DIP)
            if (!wide) {
                // Two cells wide: every dp goes to the title.
                for (side in listOf(RemoteViews.MARGIN_START, RemoteViews.MARGIN_END))
                    rv.setViewLayoutMargin(R.id.agenda_bar, side, 6f, TypedValue.COMPLEX_UNIT_DIP)
                rv.setViewPadding(R.id.agenda_row, 0, 0, (8 * context.resources.displayMetrics.density).toInt(), 0)
            }
            rv.setViewVisibility(R.id.agenda_bar, if (row.label == null) View.GONE else if (item.todo) View.INVISIBLE else View.VISIBLE)
            rv.setTextViewText(R.id.agenda_title, if (!row.ticked) item.title
                else SpannableString(item.title).apply { setSpan(StrikethroughSpan(), 0, length, 0) })
            if (row.ticked) rv.setTextColor(R.id.agenda_title, quiet)
            show(R.id.agenda_trail, row.trail != null)
            rv.setTextViewText(R.id.agenda_trail, row.trail)
            rv.setTextColor(R.id.agenda_trail, word)
            rv.setContentDescription(R.id.agenda_row, row.spoken)
            rv.setOnClickPendingIntent(R.id.agenda_row, AgendaNotify.open(context, item.id))
            return rv
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == LOOK) redraw(context) else super.onReceive(context, intent)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = redraw(context)

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle?) = redraw(context)

    override fun onDisabled(context: Context) = context.getSystemService(AlarmManager::class.java).cancel(look(context))

    private fun redraw(context: Context) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try { refresh(context.applicationContext) } finally { pending?.finish() }
        }
    }
}
