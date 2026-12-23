package com.ikohub.control

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.ikohub.ModifierKey
import com.ikohub.claude.ui.RegisterComponentActivity
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What reaches the PC's mouse for each touch: a wrong one here clicks or drags something real. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-mdpi")
class RemoteTouchTest {
    @get:Rule(order = 0) val register = RegisterComponentActivity()
    @get:Rule(order = 1) val rule = createComposeRule()

    private val log = mutableListOf<String>()
    private val view = PictureView().apply { picture = PcPicture(320, 180, 320, 180); viewport = IntSize(320, 180) }
    private val pointer = object : RemotePointer {
        override fun moveBy(x: Int, y: Int) { if (log.lastOrNull() != "move") log += "move" }
        override fun moveTo(position: String) { if (log.lastOrNull() != "to") log += "to" }
        override fun scrollBy(x: Float, y: Float) { if (log.lastOrNull() != "scroll") log += "scroll" }
        override fun fling(vx: Float, vy: Float) { log += "fling" }
        override fun stopFling() = Unit
        override fun sendButton(event: String, position: String?): Boolean { log += Regex("\"b\":\"(.)\"").find(event)!!.groupValues[1] + if (position != null) "@" else ""; return true }
        override fun beginDrag(position: String?): Boolean { log += "down" + if (position != null) "@" else ""; return true }
        override fun endDrag() { log += "up" }
    }

    private fun touch(role: TouchRole, act: TouchInjectionScope.() -> Unit): List<String> {
        rule.setContent { Box(Modifier.size(320.dp, 180.dp).testTag("pad").remoteTouch(role, view, pointer, true, {})) }
        rule.onNodeWithTag("pad").performTouchInput(act)
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitForIdle()
        return log.toList()
    }
    private fun TouchInjectionScope.tap(at: Offset = Offset(100f, 90f)) { down(at); advanceEventTime(40); up() }
    private fun TouchInjectionScope.drag() { repeat(6) { moveBy(Offset(12f, 0f)) } }

    @Test fun padTapPressesAtOnceAndLetsGo() = assertEquals(listOf("down", "up"), touch(TouchRole.Pad) { tap() })
    @Test fun padDoubleTapIsTwoWholeClicks() = assertEquals(listOf("down", "up", "down", "up"), touch(TouchRole.Pad) { tap(); advanceEventTime(80); tap() })
    @Test fun padTapThenHoldDragsAndLetsGoAtTheEnd() =
        assertEquals(listOf("down", "move", "up"), touch(TouchRole.Pad) { tap(); advanceEventTime(80); down(Offset(100f, 90f)); drag(); up() })
    @Test fun padMoveNeverClicks() = assertEquals(listOf("move"), touch(TouchRole.Pad) { down(Offset(100f, 90f)); drag(); up() })
    @Test fun padTwoFingerTapIsARightClick() = assertEquals(listOf("r"), touch(TouchRole.Pad) { down(0, Offset(100f, 90f)); down(1, Offset(160f, 90f)); advanceEventTime(40); up(0); up(1) })
    @Test fun touchTapClicksWhereItIs() = assertEquals(listOf("l@"), touch(TouchRole.Touch) { tap() })
    @Test fun touchHoldThenLiftIsARightClick() = assertEquals(listOf("r@"), touch(TouchRole.Touch) { down(Offset(100f, 90f)); advanceEventTime(700); up() })
    @Test fun touchHoldThenMoveDrags() =
        assertEquals(listOf("down@", "to", "up"), touch(TouchRole.Touch) { down(Offset(100f, 90f)); advanceEventTime(700); drag(); up() })
    @Test fun touchSwipeScrollsUnderTheFinger() = assertEquals(listOf("to", "scroll", "fling"), touch(TouchRole.Touch) { down(Offset(100f, 90f)); drag(); up() })

    @Test fun lookingNeverTouchesThePc() {
        assertTrue(touch(TouchRole.View) { tap(); advanceEventTime(80); tap() }.isEmpty())
        assertTrue("double tap zoomed in", view.zoomed)
    }

    @Test fun aPinchKeepsThePointUnderTheFingers() {
        val at = Offset(220f, 60f)
        fun under() = toRemote(view.frame(), at.x, at.y)!!
        val before = under()
        view.transform(at, Offset.Zero, 2f)
        assertEquals(before.first, under().first, .001f)
        assertEquals(before.second, under().second, .001f)
        view.transform(at, Offset(4000f, 4000f), 1f)
        assertEquals("held at the picture's edge", 0f, view.frame().left, .01f)
    }

    @Test fun theKeyboardLetsThePictureRise() {
        assertEquals(180f, fitFrame(320f, 180f, 320f, 180f, shiftY = -999f).bottom, .01f)
        assertEquals(100f, fitFrame(320f, 180f, 320f, 180f, shiftY = -999f, covered = 80f).bottom, .01f)
    }

    @Test fun modifiersHoldOnceLockOrLetGo() {
        val mods = StickyMods()
        mods.tap(ModifierKey.Ctrl, 0); mods.tap(ModifierKey.Win, 1_000); mods.tap(ModifierKey.Win, 1_200)
        assertEquals(mapOf(ModifierKey.Ctrl to Latch.Once, ModifierKey.Win to Latch.Locked), mods.held)
        mods.used()
        assertEquals(setOf(ModifierKey.Win), mods.held.keys)
        mods.tap(ModifierKey.Win, 9_000)
        assertTrue(mods.held.isEmpty())
    }

    @Test fun monitorsAreNamedByWhereTheyStand() {
        val two = parseMonitors("""{"monitors":[{"name":"HDMI-A-1","x":2560,"y":0},{"name":"DP-3","x":0,"y":0}],"current":"HDMI-A-1"}""")
        assertEquals(listOf("DP-3" to "Left", "HDMI-A-1" to "Right"), two.list.map { it.name to it.label })
        assertEquals("DP-3", two.next?.name)
        assertNull(parseMonitors("""{"monitors":[{"name":"DP-3","x":0,"y":0}],"current":null}""").next)
    }
}
