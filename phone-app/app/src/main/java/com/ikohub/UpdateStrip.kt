package com.ikohub

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.ikohub.notify.PhoneWake
import com.ikohub.ui.kit.Glyph
import com.ikohub.ui.kit.Glyphs
import com.ikohub.ui.kit.HubMeter
import com.ikohub.ui.kit.HubMotion
import com.ikohub.ui.kit.HubShape
import com.ikohub.ui.kit.HubTextButton
import com.ikohub.ui.kit.HubTone
import com.ikohub.ui.kit.HubType
import com.ikohub.ui.kit.color
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Why nothing answers, when the reason is the phone itself. */
internal enum class PhoneLink { Up, NoNetwork, NoTailscale }

/** The phone's own connection, watched while [active]. Trouble has to last a moment (a Wi-Fi to 5G switch is not one). */
@Composable
internal fun rememberPhoneLink(config: HubConfig?, active: Boolean): PhoneLink {
    val context = LocalContext.current
    val tailnet = config != null && !config.hub.trim().startsWith("https", ignoreCase = true)
    var now by remember { mutableStateOf(PhoneLink.Up) }
    var shown by remember { mutableStateOf(PhoneLink.Up) }
    DisposableEffect(context, active, tailnet) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        fun read() = when {
            manager.activeNetwork == null -> PhoneLink.NoNetwork
            tailnet && PhoneWake.tailnetAddress(context) == null -> PhoneLink.NoTailscale
            else -> PhoneLink.Up
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { now = read() }
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) { now = read() }
            override fun onLost(network: Network) { now = read() }
        }
        val watching = active && attempt { manager.registerDefaultNetworkCallback(callback) }.isSuccess
        if (watching && manager.activeNetwork == null) now = PhoneLink.NoNetwork   // no callback comes without a network
        onDispose { if (watching) attempt { manager.unregisterNetworkCallback(callback) } }
    }
    LaunchedEffect(now, config?.hub) {
        if (now != PhoneLink.Up) delay(2_500)
        shown = if (now == PhoneLink.NoTailscale && config != null && answers(config.hub)) PhoneLink.Up else now
    }
    return shown
}

/** The server can be reached although the phone has no Tailscale address (a router can do it for the phone). */
private suspend fun answers(base: String): Boolean = withContext(Dispatchers.IO) {
    attempt { baseUrl(base).let { url -> Socket().use { it.connect(InetSocketAddress(url.host, url.port), 3_000) } } }.isSuccess
}

/** What the strip says; [progress] 0..1 draws the bar under it. */
private data class StripLine(val icon: Glyphs, val tone: HubTone, val text: String, val action: String? = null, val percent: Int? = null)

private fun stripLine(update: UpdateState, link: PhoneLink): StripLine? {
    val release = update.release
    return when {
        link == PhoneLink.NoNetwork -> StripLine(Glyphs.WifiOff, HubTone.Warn, "The phone is offline")
        link == PhoneLink.NoTailscale -> StripLine(Glyphs.WifiOff, HubTone.Warn, "Tailscale is off on this phone")
        release == null -> null
        update.progress != null -> StripLine(Glyphs.Download, HubTone.Accent, "Downloading ${release.versionName}", percent = update.progress)
        update.installing -> StripLine(Glyphs.Download, HubTone.Accent, "Waiting for Android to install ${release.versionName}")
        update.failed && update.message != null -> StripLine(Glyphs.Error, HubTone.Bad, update.message, "Try again")
        else -> StripLine(Glyphs.Download, HubTone.Accent, "Version ${release.versionName} is ready", "Update")
    }
}

/**
 * One line on top of the bottom bar: an update that is waiting, or that the phone itself is offline. It grows out of the
 * bar, so a list above it stays where it is and only shows a little less at its end.
 */
@Composable
internal fun HubStrip(update: UpdateState, link: PhoneLink, onUpdate: () -> Unit, modifier: Modifier = Modifier) {
    val line = stripLine(update, link)
    // The last line stays drawn while the strip closes.
    val last = remember { arrayOfNulls<StripLine>(1) }
    if (line != null) last[0] = line
    AnimatedVisibility(line != null, modifier, enter = expandVertically(HubMotion.move(), Alignment.Top) + fadeIn(HubMotion.fade()),
        exit = shrinkVertically(HubMotion.move(), Alignment.Top) + fadeOut(HubMotion.fadeOut())) {
        (line ?: last[0])?.let { StripRow(it, onUpdate) }
    }
}

@Composable
private fun StripRow(line: StripLine, onUpdate: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp).clip(HubShape.card).background(c.surfaceContainerHigh)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = if (line.action != null) 6.dp else 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Glyph(line.icon, line.tone.color, 19.dp)
            Spacer(Modifier.width(12.dp))
            AnimatedContent(line.text, Modifier.weight(1f).padding(vertical = 10.dp).semantics { liveRegion = LiveRegionMode.Polite },
                transitionSpec = { fadeIn(HubMotion.fade()) togetherWith fadeOut(HubMotion.fadeOut()) }, label = "strip") {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = c.onSurface, maxLines = 3)
            }
            if (line.percent != null) Text("${line.percent}%", style = HubType.meta, color = c.onSurfaceVariant)
            if (line.action != null) HubTextButton(line.action, onClick = onUpdate)
        }
        if (line.percent != null) HubMeter(line.percent / 100f, Modifier.align(Alignment.BottomCenter), height = 3.dp)
    }
}
