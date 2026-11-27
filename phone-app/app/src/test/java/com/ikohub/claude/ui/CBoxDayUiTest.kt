package com.ikohub.claude.ui

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import com.ikohub.claude.CBoxDay
import com.ikohub.claude.rememberCBoxDay
import com.ikohub.claude.roundTimeLabel
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper

/**
 * 1.9.1 (Codex P2): the round labels' day moves on by itself. "22:40" becomes "Yesterday 22:40" after midnight, on
 * resume, and when the phone's zone changes; nothing else redraws them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CBoxDayUiTest {
    @get:Rule(order = 0) val register = RegisterComponentActivity()
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()

    private val ny = ZoneId.of("America/New_York")
    private fun ms(d: Int, h: Int, mi: Int, s: Int = 0, z: ZoneId = ny) =
        LocalDateTime.of(2026, 11, d, h, mi, s).atZone(z).toInstant().toEpochMilli()
    private val message = ms(22, 22, 40) / 1000.0

    private var clock = ms(22, 23, 0)
    private var zone: ZoneId = ny
    private val days = mutableListOf<CBoxDay>()

    private fun show() {
        rule.setContent {
            val day = rememberCBoxDay(clock = { clock }, zone = { zone }, is24Hour = { true })
            days += day
            Text(roundTimeLabel(message, day).orEmpty(), Modifier.testTag("label"))
        }
        rule.waitForIdle()
    }

    private fun label() = rule.onNodeWithTag("label").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text]
        .joinToString { it.text }

    @Test
    fun resumeOnTheNextDayRelabels() {
        show()
        assertEquals("22:40", label())
        clock = ms(23, 9, 0)
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        rule.waitForIdle()
        assertEquals("Yesterday 22:40", label())
    }

    @Test
    fun midnightRelabelsWithoutAnyOtherChange() {
        rule.mainClock.autoAdvance = false
        clock = ms(22, 23, 59, 30)
        show()
        assertEquals("22:40", label())
        clock = ms(23, 0, 0, 31)
        rule.mainClock.advanceTimeBy(40_000)
        rule.waitForIdle()
        assertEquals("Yesterday 22:40", label())
    }

    @Test
    fun aZoneChangeRelabels() {
        show()
        assertEquals("22:40", label())
        // Flying to Tbilisi: 23:00 NY on the 22nd is 08:00 on the 23rd there; the message (22:40 NY) is 07:40 today.
        zone = ZoneId.of("Asia/Tbilisi")
        rule.activity.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
        shadowOf(Looper.getMainLooper()).idle()
        rule.waitForIdle()
        assertEquals("07:40", label())
    }

    @Test
    fun theDayDoesNotChangeWithinTheDay() {
        show()
        val first = days.last()
        clock = ms(22, 23, 30)
        rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        rule.waitForIdle()
        assertEquals("same day, same value: the labels don't redraw", first, days.last())
    }
}
