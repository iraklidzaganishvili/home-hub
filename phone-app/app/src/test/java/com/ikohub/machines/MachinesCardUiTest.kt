package com.ikohub.machines

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.ikohub.claude.ui.RegisterComponentActivity
import androidx.compose.ui.test.assertCountEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real MachinesList: closed cards stay short, opening one shows grouped sections and folds. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class MachinesCardUiTest {
    @get:Rule(order = 0) val register = RegisterComponentActivity()
    @get:Rule(order = 1) val rule = createComposeRule()

    internal fun sample(): List<Machine> {
        val stats = Stats(uptimeS = 3720624, load = listOf(2.24, 1.15, 0.82), cores = 8, cpuPct = 10.8,
            memory = Usage(16485613568, 8089526272), swap = Usage(17179148288, 8524034048), swapLabel = "Swap",
            disks = listOf(Disk("/", 484000000000, 141000000000, 320000000000)),
            temps = listOf(Temp("CPU", 45.0), Temp("B0D4", 45.1)), gpu = null,
            network = Network("100.64.0.10", "192.168.1.50", 8433, 165235),
            os = "Debian GNU/Linux 13 (trixie)", kernel = "6.12.111+deb13-amd64",
            topCpu = listOf(Proc(10, "chrome", "u", 662700032, 49.0, 4)), topMem = emptyList())
        val services = (1..6).map { Service("s$it", "hub-svc-$it", "", true, "active", "running", 1795243219) } +
            Service("pay", "backup.timer", "", false, "failed", "failed", null)
        return listOf(
            Machine("laptop", "laptop", "Home server", online = true, stats = stats, services = services),
            Machine("pi", "pi", "Raspberry Pi", online = false, error = "timed out"),
        )
    }

    internal val colors = darkColorScheme(primary = Color(0xFFFFAD77), background = Color(0xFF151210),
        surface = Color(0xFF1C1714), surfaceContainer = Color(0xFF241C18), surfaceContainerHigh = Color(0xFF30241D),
        surfaceVariant = Color(0xFF352922), onSurface = Color(0xFFF8EEE8), onSurfaceVariant = Color(0xFFD3BCAD))

    @Test fun openingACardShowsGroupedSectionsAndFoldsHealthyServices() {
        rule.setContent {
            var expanded by remember { mutableStateOf(setOf<String>()) }
            MaterialTheme(colorScheme = colors) {
                MachinesList(sample(), expanded, now = 1795300000) { id -> expanded = if (id in expanded) expanded - id else expanded + id }
            }
        }
        rule.onNodeWithText("backup.timer failed").assertIsDisplayed()
        rule.onNodeWithText("Not reachable: timed out").assertIsDisplayed()
        rule.onNodeWithText("Hardware").assertDoesNotExist()

        rule.onNodeWithText("laptop").performClick()
        rule.onNodeWithText("Hardware").assertIsDisplayed()
        rule.onNodeWithText("7.5 / 15.4 GB").assertIsDisplayed()
        rule.onNodeWithText("6/7 up").assertExists()
        rule.onNodeWithText("hub-svc-1").assertDoesNotExist()
        rule.onNodeWithText("Show 6 running").performScrollTo().performClick()
        rule.onNodeWithText("hub-svc-1").assertExists()
        rule.onNodeWithText("Hide 6 running").assertExists()

        rule.onNodeWithText("laptop").performScrollTo().performClick()
        rule.onNodeWithText("Hardware").assertDoesNotExist()
    }

    @Test fun terminalButtonOnlyOnConsoleMachinesAndOpensThatTarget() {
        val opened = mutableListOf<String>()
        val machines = sample() + Machine("pc", "pc", PcRole, online = true) +
            Machine("guest-arch", "guest-arch", "GUEST", online = true) + Machine("nas", "nas", "", online = true)
        rule.setContent {
            MaterialTheme(colorScheme = colors) {
                MachinesList(machines, emptySet(), now = 1795300000, onTerminal = { opened += it }) { }
            }
        }
        rule.onAllNodesWithText("Terminal").assertCountEquals(3)
        rule.onAllNodesWithText("Terminal")[1].performClick()
        rule.onAllNodesWithText("Terminal")[2].performScrollTo().performClick()
        assertEquals(listOf("pi", "pc"), opened)
        // Opening a card doesn't happen through the Terminal strip.
        rule.onNodeWithText("Hardware").assertDoesNotExist()
    }

    @Test fun noTerminalButtonsWithoutAHandler() {
        rule.setContent { MaterialTheme(colorScheme = colors) { MachinesList(sample(), emptySet(), now = 1795300000) { } } }
        rule.onAllNodesWithText("Terminal").assertCountEquals(0)
    }
}
