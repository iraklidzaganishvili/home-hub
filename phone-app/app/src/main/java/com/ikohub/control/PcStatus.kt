package com.ikohub.control

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.ikohub.HubApi
import com.ikohub.HubConfig
import com.ikohub.attempt
import okhttp3.RequestBody.Companion.toRequestBody

/** What the Control tab tells the user about the PC. */
internal enum class PcState(val label: String, val color: Long) {
    Checking("Checking PC…", 0xFF9E9E9E),
    Online("PC online", 0xFF4CAF50),
    Locked("PC is locked", 0xFFFFB300),
    DisplayAsleep("Display asleep · waking", 0xFFFFB300),
    Reconnecting("Reconnecting…", 0xFF42A5F5),
    Waking("Waking PC…", 0xFF42A5F5),
    Offline("PC asleep or offline", 0xFFE53935),
}

/**
 * Pure state derivation.
 * @param online last health result after hysteresis (null = not known yet)
 * @param inputReady the input WebSocket is open
 * @param videoStatus the agent's `status` code on the video socket ("locked", "waking", "retrying") or null
 * @param showingFrame a picture is on screen
 * @param wakeSentAgoMs milliseconds since a wake packet was sent, or null
 */
internal fun pcState(
    online: Boolean?,
    inputReady: Boolean,
    videoStatus: String?,
    showingFrame: Boolean,
    wakeSentAgoMs: Long? = null,
): PcState {
    val waking = wakeSentAgoMs != null && wakeSentAgoMs in 0..WakeWindowMs
    if (online == false && !inputReady) return if (waking) PcState.Waking else PcState.Offline
    if (online == null && !inputReady) return if (waking) PcState.Waking else PcState.Checking
    return when (videoStatus) {
        "locked" -> PcState.Locked
        "waking" -> PcState.DisplayAsleep
        "retrying" -> PcState.Reconnecting
        else -> if (!inputReady || !showingFrame) PcState.Reconnecting else PcState.Online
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

@Composable
internal fun PcStatusChip(state: PcState, onClick: () -> Unit) {
    AssistChip(onClick = onClick, label = { Text(state.label) }, leadingIcon = {
        Box(Modifier.size(9.dp).clip(CircleShape).background(Color(state.color)))
    })
}

/** Centred explanation over the stream for every state except a live picture. */
@Composable
internal fun PcStatusOverlay(state: PcState, detail: String?, wakeMessage: String?, onWake: () -> Unit, modifier: Modifier) {
    val (title, hint) = when (state) {
        PcState.Online -> return
        PcState.Checking -> "Checking PC…" to null
        PcState.Locked -> "PC is locked" to "Unlock it on the PC. The picture comes back by itself."
        PcState.DisplayAsleep -> "PC display is asleep" to "Waking it up…"
        PcState.Reconnecting -> "Reconnecting…" to detail
        PcState.Waking -> "Waking PC…" to "This can take up to a minute."
        PcState.Offline -> "PC is asleep or offline" to "The agent is not reachable."
    }
    Column(modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state == PcState.Reconnecting || state == PcState.Checking || state == PcState.Waking ||
            state == PcState.DisplayAsleep) CircularProgressIndicator(Modifier.size(28.dp), color = Color.White, strokeWidth = 3.dp)
        Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        hint?.let { Text(it, color = Color(0xFFCFCFCF), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center) }
        if (state == PcState.Offline || state == PcState.Waking) Button(onClick = onWake) { Text("Wake PC") }
        wakeMessage?.let { Text(it, color = Color(0xFFCFCFCF), style = MaterialTheme.typography.bodySmall) }
    }
}
