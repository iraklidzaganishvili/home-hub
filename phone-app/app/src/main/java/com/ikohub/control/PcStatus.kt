package com.ikohub.control

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.attempt
import com.ikohub.ui.kit.Glyphs
import com.ikohub.ui.kit.HubButton
import com.ikohub.ui.kit.HubButtonKind
import com.ikohub.ui.kit.HubTile
import com.ikohub.ui.kit.HubTone
import okhttp3.RequestBody.Companion.toRequestBody

/** Where the remote stands. [live] = there is a PC to steer, so the pad and the keys belong on screen. */
internal enum class PcState(val live: Boolean) {
    Checking(true), Online(true), Locked(true), DisplayAsleep(true), Reconnecting(true), NoPicture(true),
    Waking(false), Offline(false), Unsupported(false), Busy(false), Denied(false), Leaving(false),
}

/** What went wrong beyond "no connection yet". */
internal enum class PcProblem { Unsupported, Busy, Denied, NoPicture }

/**
 * Pure state derivation.
 * @param online last health result after hysteresis (null = not known yet)
 * @param inputReady the input WebSocket is open
 * @param videoStatus the agent's `status` code on the video socket ("locked", "waking", "retrying") or null
 * @param showingFrame a live picture is on screen
 * @param wakeSentAgoMs milliseconds since a wake packet was sent, or null
 * @param seen a picture was shown before (so this is a reconnect, not the first connection)
 * @param leaving a sleep, restart or OS switch was sent from here, so losing the PC is expected
 */
internal fun pcState(
    online: Boolean?,
    inputReady: Boolean,
    videoStatus: String?,
    showingFrame: Boolean,
    wakeSentAgoMs: Long? = null,
    problem: PcProblem? = null,
    seen: Boolean = true,
    leaving: PowerAction? = null,
): PcState {
    val waking = wakeSentAgoMs != null && wakeSentAgoMs in 0..WakeWindowMs
    val gone = online == false && !inputReady
    if (leaving != null && !(inputReady && showingFrame) && (leaving.comesBack || !gone)) return PcState.Leaving
    if (gone) return if (waking) PcState.Waking else PcState.Offline
    when (problem) {
        PcProblem.Unsupported -> return PcState.Unsupported
        PcProblem.Denied -> return PcState.Denied
        PcProblem.Busy -> if (!showingFrame || !inputReady) return PcState.Busy
        else -> Unit
    }
    if (online == null && !inputReady) return if (waking) PcState.Waking else PcState.Checking
    return when (videoStatus) {
        "locked" -> PcState.Locked
        "waking" -> PcState.DisplayAsleep
        // The agent answers but can't read the screen: nobody logged in, or the desktop is down.
        "retrying" -> PcState.NoPicture
        else -> when {
            inputReady && showingFrame -> PcState.Online
            problem == PcProblem.NoPicture && inputReady -> PcState.NoPicture
            seen -> PcState.Reconnecting
            else -> PcState.Checking
        }
    }
}

internal const val WakeWindowMs = 120_000L

/** Exponential reconnect delay: 0.5 s, 1 s, 2 s … capped at [maxMs]. */
internal fun backoffMs(failures: Int, baseMs: Long = 500, maxMs: Long = 5_000): Long {
    if (failures <= 0) return baseMs
    val shift = failures.coerceAtMost(16)
    return (baseMs shl shift).coerceAtMost(maxMs)
}

internal suspend fun wakePc(config: HubConfig, api: HubApi): Result<Unit> = attempt {
    api.execute(api.request(config.hub, "api", "pc", "wake").post("".toRequestBody()).build()) { }
}

/** One sentence, what to do about it, and a wait ([icon] null = a spinner) or a state. */
internal class PcMessage(val text: String, val hint: String? = null, val action: String? = null, val icon: Glyphs? = null,
    val tone: HubTone = HubTone.Neutral)

internal fun pcMessage(state: PcState, arch: Boolean, leaving: PowerAction? = null): PcMessage? = when (state) {
    PcState.Online -> null
    PcState.Checking -> PcMessage("Connecting to the PC")
    PcState.DisplayAsleep -> PcMessage("Waking the PC's screens")
    PcState.Reconnecting -> PcMessage("Lost the PC, reconnecting", action = "Try now")
    PcState.Locked -> PcMessage("The PC is locked", "The picture comes back when it is unlocked.", icon = Glyphs.Lock, tone = HubTone.Warn)
    PcState.NoPicture -> PcMessage("The PC answers, but sends no picture", action = "Try again", icon = Glyphs.EyeOff, tone = HubTone.Warn)
    PcState.Waking -> PcMessage("Waking the PC", "This can take a minute.", action = "Send again")
    PcState.Offline -> PcMessage("The PC is asleep or off", action = "Wake it", icon = Glyphs.Moon)
    PcState.Unsupported -> PcMessage(if (arch) "Arch can't share its screen yet" else "This PC can't share its screen yet",
        "Its agent needs an update.", action = "Check again", icon = Glyphs.Monitor)
    PcState.Busy -> PcMessage("The PC is being used from another device", "Close the remote there first.", action = "Try again", icon = Glyphs.Phone, tone = HubTone.Warn)
    PcState.Denied -> PcMessage("The PC didn't accept this app's key", action = "Open settings", icon = Glyphs.Key, tone = HubTone.Bad)
    PcState.Leaving -> when (leaving) {
        PowerAction.Windows -> PcMessage("Switching to Windows", "The picture comes back in a minute or two.")
        PowerAction.Restart -> PcMessage("Restarting the PC", "The picture comes back in a minute or two.")
        PowerAction.Shutdown -> PcMessage("Shutting down the PC")
        else -> PcMessage("Putting the PC to sleep")
    }
}

/** The state's sentence in the middle of the picture. Nothing while the picture is live. */
@Composable
internal fun PcStateMessage(message: PcMessage, modifier: Modifier = Modifier, note: String? = null, onAction: () -> Unit) {
    Column(modifier.padding(horizontal = 24.dp).widthIn(max = 320.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally) {
        if (message.icon == null) CircularProgressIndicator(Modifier.size(26.dp), color = MaterialTheme.colorScheme.primary, strokeWidth = 2.5.dp)
        else HubTile(message.icon, message.tone, 48.dp)
        Text(message.text, Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
        (note ?: message.hint)?.let {
            Text(it, Modifier.padding(top = 3.dp), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        }
        if (message.action != null) HubButton(message.action, Modifier.padding(top = 14.dp), HubButtonKind.Tonal, onClick = onAction)
    }
}
