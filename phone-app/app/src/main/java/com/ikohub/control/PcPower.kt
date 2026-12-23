package com.ikohub.control

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.PcSide
import com.ikohub.ui.kit.Glyphs
import com.ikohub.ui.kit.HubButton
import com.ikohub.ui.kit.HubButtonKind
import com.ikohub.ui.kit.HubGroup
import com.ikohub.ui.kit.HubMotion
import com.ikohub.ui.kit.HubRow
import com.ikohub.ui.kit.HubSpace
import com.ikohub.ui.kit.HubTile
import com.ikohub.ui.kit.HubTone
import com.ikohub.ui.kit.RowPlace
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/** [question] = asked before doing it; [comesBack] = the PC answers again by itself afterwards. */
internal enum class PowerAction(val command: String, val label: String, val hint: String, val icon: Glyphs,
    val question: String? = null, val comesBack: Boolean = false) {
    Lock("lock", "Lock", "Asks for the password again", Glyphs.Lock),
    ScreenOff("screen_off", "Turn the screens off", "The PC keeps running", Glyphs.Monitor),
    Sleep("sleep", "Sleep", "Wake it from here any time", Glyphs.Moon),
    Restart("restart", "Restart", "Closes everything that is open", Glyphs.Restart, "Restart the PC?", comesBack = true),
    Shutdown("shutdown", "Shut down", "Closes everything that is open", Glyphs.Power, "Shut the PC down?"),
    Windows("windows", "Switch to Windows", "Arch is kept as it is", Glyphs.Swap, "Switch to Windows?", comesBack = true),
}

/** What this PC can do: turning only the screens off is the Windows agent's; going to Windows is Arch's. */
internal fun powerActions(arch: Boolean, toWindows: Boolean): List<PowerAction> = PowerAction.entries.filter {
    when (it) { PowerAction.ScreenOff -> !arch; PowerAction.Windows -> toWindows; else -> true }
}

/** What the booted side of [config]'s PC can do; nothing known yet = the Windows agent, as it always was. */
internal fun powerActions(config: HubConfig, side: PcSide?): List<PowerAction> {
    val here = side?.takeIf { it.url == config.pc }
    return powerActions(arch = here?.os == "Arch", toWindows = here?.features?.contains("to_windows") == true)
}

internal suspend fun HubApi.power(action: PowerAction) {
    val body = """{"action":"${action.command}"}""".toRequestBody("application/json".toMediaType())
    execute(pc("control", "power").post(body).build()) { }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PowerSheet(actions: List<PowerAction>, onDismiss: () -> Unit, asking: PowerAction? = null, onPick: (PowerAction) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) { PowerChoices(actions, asking, onPick) }
}

@Composable
internal fun PowerChoices(actions: List<PowerAction>, first: PowerAction? = null, onPick: (PowerAction) -> Unit) {
    var asking by remember { mutableStateOf(first) }
    AnimatedContent(asking, transitionSpec = { fadeIn(HubMotion.fade()) togetherWith fadeOut(HubMotion.fadeOut()) }, label = "power") { ask ->
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(start = HubSpace.gutter, end = HubSpace.gutter, bottom = HubSpace.l)) {
            if (ask == null) {
                Text("Power", Modifier.padding(start = 4.dp, bottom = 12.dp), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                HubGroup {
                    actions.forEachIndexed { index, action ->
                        HubRow(action.label, subtitle = action.hint, place = RowPlace.of(index, actions.size),
                            leading = { HubTile(action.icon, if (action.question != null && action != PowerAction.Windows) HubTone.Bad else HubTone.Neutral) },
                            onClick = { if (action.question != null) asking = action else onPick(action) })
                    }
                }
            } else {
                Text(ask.question.orEmpty(), Modifier.padding(start = 4.dp), style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(if (ask == PowerAction.Windows) "Arch goes to sleep with everything open and the PC starts Windows. The remote follows by itself."
                    else "Everything open on it closes. Unsaved work and running chats on the PC are lost.",
                    Modifier.padding(start = 4.dp, top = 6.dp, bottom = 20.dp), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    HubButton("Cancel", Modifier.weight(1f), HubButtonKind.Tonal) { asking = null }
                    HubButton(if (ask == PowerAction.Windows) "Switch" else ask.label, Modifier.weight(1f),
                        if (ask == PowerAction.Windows) HubButtonKind.Primary else HubButtonKind.Danger) { onPick(ask) }
                }
            }
        }
    }
}
