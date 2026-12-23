package com.ikohub.machines

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.ikohub.HubColors
import com.ikohub.claude.ui.RegisterComponentActivity
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Nothing starts until the machine answered, and each button asks for exactly what it says. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi")
class UpdateConfirmUiTest {
    @get:Rule(order = 0) val register = RegisterComponentActivity()
    @get:Rule(order = 1) val rule = createComposeRule()

    private val picked = mutableListOf<Boolean>()
    private var ready by mutableStateOf(true)

    private fun show(status: UpdateStatus, lost: Boolean = false) {
        val view = updatesView(PcId, MachineUpdates(status, seenAt = 1), 1)
        rule.setContent { MaterialTheme(colorScheme = HubColors) { UpdateConfirm(view, ready, lost, {}) { picked += it } } }
    }
    private fun press(text: String) = rule.onNodeWithText(text).performScrollTo().performClick()

    @Test fun eachButtonAsksForWhatItSays() {
        show(parseUpdates(FullStatus).copy(working = emptyList(), run = null))
        press("Update and restart"); press("Install now, restart later")
        assertEquals(listOf(true, false), picked)
    }

    @Test fun withChatsAtWorkItSaysRestartAnyway() {
        show(parseUpdates(FullStatus).copy(run = null))
        rule.onAllNodesWithText("Update and restart").assertCountEquals(0)
        rule.onNodeWithText("Fix the app").assertExists()
        press("Restart anyway")
        assertEquals(listOf(true), picked)
    }

    @Test fun nothingCanBePressedBeforeTheAnswer() {
        ready = false
        show(parseUpdates(FullStatus).copy(run = null))
        rule.onNodeWithText("Update and restart").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Install now, restart later").performScrollTo().assertIsNotEnabled()
        press("Update and restart"); press("Install now, restart later")
        assertEquals(emptyList<Boolean>(), picked)
    }

    @Test fun aBatchWithoutRestartNeverRestarts() {
        show(parseUpdates("""{"count":2}"""))
        rule.onAllNodesWithText("Install now, restart later").assertCountEquals(0)
        press("Update")
        assertEquals(listOf(false), picked)
    }
}
