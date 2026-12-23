package com.ikohub.claude

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import com.ikohub.HubColors
import com.ikohub.HubTab
import com.ikohub.OpenTab
import com.ikohub.R
import com.ikohub.attempt

/** What the widget says, worked out from the last fetch at the phone's [phoneNow] (no Android; tested). */
internal data class UsageWidgetView(
    val big: String,
    val tone: UsageTone = UsageTone.Normal,
    val reset: String = "",
    /** The bar's fill (0..1); null = no bar. */
    val fill: Double? = null,
    /** The even-pace tick (0..1). */
    val pace: Double? = null,
    val foot: String = "",
) {
    companion object {
        fun of(s: UsageSnapshot, phoneNow: Double): UsageWidgetView {
            val now = phoneNow + s.skew
            val age = readingAgeWords(s.at, now)
            val ctx = if (s.ctxUsed != null && s.ctxTarget != null && s.ctxTarget > 0) CBoxCtx(s.ctxUsed, s.ctxTarget, null) else null
            val ctxWords = ctx?.let { "newest chat " + it.words }
            return when (s.status) {
                UsageSnapshot.Status.None -> UsageWidgetView("—", foot = "Open home hub once to connect")
                UsageSnapshot.Status.Unavailable -> UsageWidgetView("—", foot = "Not available (update pc-agent)")
                UsageSnapshot.Status.NoReading -> UsageWidgetView("—", foot = "No reading yet")
                UsageSnapshot.Status.Ok -> {
                    val reset = s.resetsAt!!
                    if (now > reset) UsageWidgetView("New week", foot = "no reading yet")
                    else {
                        val pct = s.pct ?: 0.0
                        val pace = weekElapsed(reset, now)
                        UsageWidgetView(pctWords(pct), weekTone(pct, pace * 100), "resets " + weekdayTime(reset), pct / 100, pace,
                            listOfNotNull(ctxWords, age).joinToString(" · "))
                    }
                }
            }
        }
    }
}

/**
 * 1.10.2: the "This week" card on the home screen: the weekly % with the in-app card's bar, even-pace tick and reset time,
 * and the newest chat's context left. Plain RemoteViews (no Glance: not in the offline cache); refreshed by
 * [ClaudeUsageWorker] every 15 minutes and once when placed. Tap = open the app.
 */
class ClaudeUsageWidget : AppWidgetProvider() {
    companion object {
        fun any(context: Context): Boolean = attempt {
            AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, ClaudeUsageWidget::class.java)).isNotEmpty()
        }.getOrDefault(false)

        /** Redraws every placed widget from the saved snapshot. */
        fun refresh(context: Context) {
            attempt {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, ClaudeUsageWidget::class.java))
                if (ids.isEmpty()) return
                val snap = ClaudeUsageAlerts.loadSnapshot(ClaudeUsageAlerts.prefs(context))
                val now = System.currentTimeMillis() / 1000.0
                for (id in ids) manager.updateAppWidget(id, views(context, snap, now, widthDp(manager.getAppWidgetOptions(id))))
            }
        }

        private fun widthDp(o: Bundle?): Int = o?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH)?.takeIf { it > 0 } ?: 300

        private fun toneArgb(t: UsageTone): Int = when (t) {
            UsageTone.Normal -> HubColors.primary
            UsageTone.Amber -> Term.waiting
            UsageTone.Red -> Term.failed
            UsageTone.Strong -> UsageStrongRed
        }.toArgb()

        /** The widget for [s] at [phoneNow]; [widthDp] sizes the bar's bitmap (the % column and padding taken off). */
        internal fun views(context: Context, s: UsageSnapshot, phoneNow: Double, widthDp: Int): RemoteViews {
            val v = UsageWidgetView.of(s, phoneNow)
            val rv = RemoteViews(context.packageName, R.layout.widget_claude_usage)
            val color = toneArgb(v.tone)
            rv.setTextViewText(R.id.usage_pct, v.big)
            rv.setTextColor(R.id.usage_pct, if (v.fill != null) color else HubColors.onSurface.toArgb())
            rv.setTextViewTextSize(R.id.usage_pct, android.util.TypedValue.COMPLEX_UNIT_SP, if (v.fill != null) 26f else 20f)
            rv.setTextViewText(R.id.usage_reset, v.reset)
            rv.setTextViewText(R.id.usage_foot, v.foot)
            if (v.fill != null) {
                val d = context.resources.displayMetrics.density
                val w = ((widthDp - 32 - 76).coerceAtLeast(60) * d).toInt()
                rv.setImageViewBitmap(R.id.usage_bar, bar(w, (14 * d).toInt(), d, v.fill, v.pace, color))
                rv.setViewVisibility(R.id.usage_bar, android.view.View.VISIBLE)
            } else rv.setViewVisibility(R.id.usage_bar, android.view.View.GONE)
            rv.setContentDescription(R.id.usage_root, "Claude weekly usage " + v.big + (v.reset.takeIf { it.isNotEmpty() }?.let { ", $it" } ?: ""))
            rv.setOnClickPendingIntent(R.id.usage_root, OpenTab.intent(context, HubTab.Claude))
            return rv
        }

        /** The in-app [UsageBar] drawn to a bitmap: a rounded 8 dp bar on the well, the pace tick 3 dp past it each side. */
        private fun bar(w: Int, h: Int, d: Float, fill: Double, pace: Double?, color: Int): Bitmap {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val barH = 8 * d
            val top = (h - barH) / 2
            val r = barH / 2
            p.color = HubColors.background.toArgb()
            c.drawRoundRect(RectF(0f, top, w.toFloat(), top + barH), r, r, p)
            val f = fill.coerceIn(0.0, 1.0).toFloat()
            if (f > 0f) {
                p.color = color
                c.drawRoundRect(RectF(0f, top, maxOf(barH, w * f), top + barH), r, r, p)
            }
            pace?.let { t ->
                val x = (w * t.coerceIn(0.0, 1.0).toFloat()).coerceIn(d, w - d)
                p.color = HubColors.onSurface.copy(alpha = 0.85f).toArgb()
                p.strokeWidth = 2 * d
                p.strokeCap = Paint.Cap.ROUND
                c.drawLine(x, top - 3 * d + d, x, top + barH + 3 * d - d, p)
            }
            return bmp
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val snap = ClaudeUsageAlerts.loadSnapshot(ClaudeUsageAlerts.prefs(context))
        val now = System.currentTimeMillis() / 1000.0
        for (id in ids) attempt { manager.updateAppWidget(id, views(context, snap, now, widthDp(manager.getAppWidgetOptions(id)))) }
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle?) {
        val snap = ClaudeUsageAlerts.loadSnapshot(ClaudeUsageAlerts.prefs(context))
        attempt { manager.updateAppWidget(id, views(context, snap, System.currentTimeMillis() / 1000.0, widthDp(options))) }
    }

    override fun onEnabled(context: Context) {
        ClaudeUsageAlerts.sync(context)
        ClaudeUsageAlerts.checkSoon(context)
    }

    override fun onDisabled(context: Context) {
        ClaudeUsageAlerts.sync(context)
    }
}
