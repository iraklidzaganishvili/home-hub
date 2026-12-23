package com.ikohub.machines

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.ikohub.HubColors
import com.ikohub.PcSide
import com.ikohub.claude.ui.RegisterComponentActivity
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The cards' buttons do what they say, and only exist where the PC can do it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi")
class MachinesCardUiTest {
    @get:Rule(order = 0) val register = RegisterComponentActivity()
    @get:Rule(order = 1) val rule = createComposeRule()

    private val did = mutableListOf<String>()
    private val actions = MachineActions(open = { did += "open $it" }, terminal = { did += "terminal $it" }, remote = { did += "remote" },
        power = { did += "power" }, wake = { did += "wake" })

    private fun show(pc: Machine, side: PcSide) {
        val store = MachinesStore { 1_797_900_000L }
        store.onServers(Result.success(listOf(Machine("laptop", "laptop", "Home server", online = true), Machine("pi", "pi", "Pi", online = true))))
        store.onPc(pc, side.url)
        // The header's live dot never rests; the list alone does.
        rule.setContent { MaterialTheme(colorScheme = HubColors) { MachinesList(machinesUi(store.snapshot, side), WakeState(), actions) } }
    }

    @Test fun eachButtonDoesItsOwnThingNotTheCards() {
        show(pcWithoutStats, PcSide("http://arch", "pc-arch", listOf("screen", "term")))
        rule.onNodeWithText("Remote control").performClick()
        rule.onNodeWithText("Terminal").performClick()
        rule.onNodeWithContentDescription("Power options").performClick()
        rule.onNodeWithContentDescription("Terminal on pi").performClick()
        rule.onNodeWithText("pi").performClick()
        assertEquals(listOf("remote", "terminal pc", "power", "terminal pi", "open pi"), did)
    }

    @Test fun aBareAgentOffersNothingItCannotDo() {
        show(pcWithoutStats, PcSide("http://arch", "pc-arch", listOf("cbox")))
        rule.onAllNodesWithText("Remote control").assertCountEquals(0)
        rule.onAllNodesWithText("Terminal").assertCountEquals(0)
        rule.onAllNodesWithText("Wake").assertCountEquals(0)
    }

    @Test fun aSleepingPcOffersOnlyWake() {
        show(offline("pc"), PcSide("http://arch", "pc-arch", listOf("screen", "term")))
        rule.onAllNodesWithText("Remote control").assertCountEquals(0)
        rule.onNodeWithText("Wake").performClick()
        assertEquals(listOf("wake"), did)
    }
}
