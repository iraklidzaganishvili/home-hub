package com.ikohub.claude

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 1.10.2 weekly usage alerts: thresholds once per week (across a restart), the reset, stale readings, 404. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClaudeUsageAlertsTest {
    private val week = 1_796_079_600.0
    private val t = week - 3 * 86_400

    private fun prefs() = RuntimeEnvironment.getApplication().getSharedPreferences("t-usage", Context.MODE_PRIVATE)
    private fun usage(pct: Double, at: Double, resets: Double = week, now: Double = at + 5) =
        CBoxUsage(now, CBoxUsageAccount(".claude-2", at, CBoxUsageWindow(pct, resets)))

    private fun check(u: CBoxUsage, phoneNow: Double = u.now) =
        ClaudeUsageAlerts.check(prefs(), true, phoneNow) { u }

    @Test fun thresholdsFireOnceEvenAcrossARestart() {
        assertTrue(check(usage(70.0, t)).isEmpty())   // baseline
        assertEquals(listOf(UsageNotice.Crossed(80, 81.0, week)), check(usage(81.0, t + 100)))
        // "Restart": the state is only what SharedPreferences hold.
        assertEquals(UsageAlertState(week, 80, t + 100, null), ClaudeUsageAlerts.loadState(prefs()))
        assertTrue(check(usage(84.0, t + 200)).isEmpty())
        assertEquals(listOf(UsageNotice.Crossed(100, 101.0, week)), check(usage(101.0, t + 300)))   // a jump: only the highest
        assertTrue(check(usage(102.0, t + 400)).isEmpty())
    }

    @Test fun staleReadingNeverAlerts() {
        check(usage(70.0, t))
        check(usage(75.0, t + 500))
        assertTrue(check(usage(95.0, t + 100, now = t + 600)).isEmpty())
    }

    @Test fun resetSaidOnceByClockThenNotAgainByTheNewReading() {
        check(usage(97.0, t))
        // The PC still has only last week's reading, but its resets_at passed.
        assertEquals(listOf(UsageNotice.WeekReset(week)), check(usage(97.0, t, now = week + 60)))
        assertTrue(check(usage(97.0, t, now = week + 900)).isEmpty())
        assertTrue(check(usage(0.0, week + 1000, resets = week + 7 * 86_400)).isEmpty())
    }

    @Test fun newWeekReadingSaysNewWeek() {
        check(usage(97.0, t))
        assertEquals(listOf(UsageNotice.NewWeek(0.0, week + 7 * 86_400)), check(usage(0.0, t + 100, resets = week + 7 * 86_400)))
        assertTrue(check(usage(1.0, week + 100, resets = week + 7 * 86_400)).isEmpty())
    }

    @Test fun notFoundMeansNothingAndNotAvailable() {
        val out = ClaudeUsageAlerts.check(prefs(), true, t) { throw CBoxHttpException(404, "not_found", "no") }
        assertTrue(out.isEmpty())
        assertEquals(UsageSnapshot.Status.Unavailable, ClaudeUsageAlerts.loadSnapshot(prefs()).status)
        assertEquals("Not available (update pc-agent)", UsageWidgetView.of(ClaudeUsageAlerts.loadSnapshot(prefs()), t).foot)
    }
}
