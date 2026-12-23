package com.ikohub

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.ikohub.notify.NotificationChoices
import com.ikohub.ui.kit.Glyph
import com.ikohub.ui.kit.Glyphs
import com.ikohub.ui.kit.HubButton
import com.ikohub.ui.kit.HubGroup
import com.ikohub.ui.kit.HubIconButton
import com.ikohub.ui.kit.HubMeter
import com.ikohub.ui.kit.HubMotion
import com.ikohub.ui.kit.HubRow
import com.ikohub.ui.kit.HubSection
import com.ikohub.ui.kit.HubShape
import com.ikohub.ui.kit.HubSpace
import com.ikohub.ui.kit.HubTextButton
import com.ikohub.ui.kit.HubTile
import com.ikohub.ui.kit.HubTone
import com.ikohub.ui.kit.HubType
import com.ikohub.ui.kit.RowPlace

/**
 * Settings, full screen over the tabs: Connection, Notifications, App. The addresses and the token sit one level down
 * ("Edit connection"), which opens first when the app has no token yet.
 */
@Composable
internal fun SettingsScreen(
    config: HubConfig,
    side: PcSide?,
    update: UpdateState,
    canCheck: Boolean,
    notificationAllowed: Boolean,
    liveAlerts: Boolean,
    onBack: () -> Unit,
    onCheck: () -> Unit,
    onUpdate: () -> Unit,
    enableNotifications: () -> Unit,
    setLiveAlerts: (Boolean) -> Unit,
    onSave: (HubConfig) -> Unit,
) {
    val firstRun = config.token.isBlank()
    var editing by rememberSaveable { mutableStateOf(firstRun) }
    val back = { if (editing && !firstRun) editing = false else onBack() }
    BackHandler(onBack = back)
    AnimatedContent(editing, Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).windowInsetsPadding(hubInsets),
        transitionSpec = {
            val way = if (targetState) 1 else -1
            (slideInHorizontally(tween(300, easing = HubMotion.easeOut)) { way * it / 6 } + fadeIn(HubMotion.fade())) togetherWith
                (slideOutHorizontally(tween(300, easing = HubMotion.easeOut)) { -way * it / 6 } + fadeOut(HubMotion.fadeOut())) using null
        }, label = "settings") { edit ->
        if (edit) SettingsPage("Connection", back) { EditConnection(config, onSave) }
        else SettingsPage("Settings", back) {
            ConnectionGroup(config, side) { editing = true }
            NotificationsGroup(notificationAllowed, liveAlerts, canCheck && !firstRun, enableNotifications, setLiveAlerts)
            AppGroup(update, canCheck, onCheck, onUpdate)
        }
    }
}

@Composable
private fun SettingsPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(start = 4.dp, end = HubSpace.gutter, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            HubIconButton(Glyphs.ArrowLeft, "Back", tint = MaterialTheme.colorScheme.onBackground, onClick = onBack)
            Text(title, Modifier.padding(start = 4.dp).semantics { heading() }, style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground, maxLines = 1)
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(start = HubSpace.gutter, end = HubSpace.gutter, bottom = HubSpace.xxl), content = content)
    }
}

// ---------------------------------------------------------------- connection

@Composable
private fun ConnectionGroup(config: HubConfig, side: PcSide?, onEdit: () -> Unit) {
    val booted = side?.takeIf { it.url == config.pc }
    HubSection("Connection")
    HubGroup {
        HubRow("Your PC", subtitle = if (booted != null) "Running ${booted.os} now" else "Hasn't answered yet", place = RowPlace.First,
            leading = { HubTile(Glyphs.Monitor, if (booted != null) HubTone.Good else HubTone.Neutral) })
        HubRow("Edit connection", subtitle = "Server addresses and token", place = RowPlace.Last, onClick = onEdit,
            leading = { HubTile(Glyphs.Link) }, trailing = { Glyph(Glyphs.Chevron, MaterialTheme.colorScheme.onSurfaceVariant, 18.dp) })
    }
}

@Composable
private fun ColumnScope.EditConnection(config: HubConfig, onSave: (HubConfig) -> Unit) {
    var hub by rememberSaveable { mutableStateOf(config.hub) }
    var pc by rememberSaveable { mutableStateOf(config.pcWindows) }
    var pcArch by rememberSaveable { mutableStateOf(config.pcArch) }
    var laptop by rememberSaveable { mutableStateOf(config.laptop) }
    // Never in the saved instance state: a token stays out of what Android writes to disk for us.
    var token by remember { mutableStateOf(config.token) }
    fun url(value: String) = attempt { baseUrl(value) }.isSuccess
    val hubOk = url(hub)
    val pcOk = url(pc)
    val archOk = pcArch.isBlank() || url(pcArch)
    val laptopOk = laptop.isBlank() || url(laptop)
    val tokenOk = token.trim().isNotEmpty() && token.trim().all { it in '!'..'~' }
    val rule = "Use HTTPS, or a Tailscale address over HTTP."
    if (config.token.isBlank()) Text("Enter the token once and the app can reach your machines. It stays on this phone.",
        Modifier.padding(start = 4.dp, top = 4.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    SettingField("Home server", hub, { hub = it }, error = rule.takeIf { !hubOk })
    SettingField("PC on Windows", pc, { pc = it }, error = rule.takeIf { !pcOk })
    SettingField("PC on Arch", pcArch, { pcArch = it }, hint = "Leave empty if the PC only runs one system.", error = rule.takeIf { !archOk })
    SettingField("Laptop", laptop, { laptop = it }, hint = "For its system updates. Leave empty to leave it out.", error = rule.takeIf { !laptopOk })
    SettingField("Token", token, { token = it }, secret = true, error = when {
        tokenOk || (token.isBlank() && config.token.isBlank()) -> null
        token.isBlank() -> "The app needs a token to connect."
        else -> "A token has no spaces or special letters."
    })
    HubButton("Save", Modifier.fillMaxWidth().padding(top = HubSpace.xl), enabled = hubOk && pcOk && archOk && laptopOk && tokenOk) {
        onSave(HubConfig(hub.trim(), pc.trim(), token.trim(), pcArch.trim(), laptop = laptop.trim()))
    }
}

/** A labelled field with room for one line under it: [error], else [hint]. */
@Composable
private fun SettingField(label: String, value: String, onValue: (String) -> Unit, secret: Boolean = false, hint: String? = null, error: String? = null) {
    val c = MaterialTheme.colorScheme
    Text(label, Modifier.padding(start = 4.dp, top = 18.dp, bottom = 6.dp), style = MaterialTheme.typography.labelLarge, color = c.onSurfaceVariant)
    BasicTextField(value, onValue, Modifier.fillMaxWidth().semantics { contentDescription = label }, singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.onSurface), cursorBrush = SolidColor(c.primary),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = if (secret) KeyboardType.Password else KeyboardType.Uri,
            imeAction = if (secret) ImeAction.Done else ImeAction.Next)) { field ->
        Box(Modifier.fillMaxWidth().clip(HubShape.well).background(c.surfaceContainerHigh).heightIn(min = 50.dp).padding(horizontal = 14.dp, vertical = 13.dp),
            contentAlignment = Alignment.CenterStart) { field() }
    }
    val under = error ?: hint
    if (under != null) Text(under, Modifier.padding(start = 4.dp, top = 5.dp), style = MaterialTheme.typography.bodySmall,
        color = if (error != null) c.error else c.onSurfaceVariant)
}

// ---------------------------------------------------------------- notifications

@Composable
private fun NotificationsGroup(allowed: Boolean, live: Boolean, canLive: Boolean, onEnable: () -> Unit, onLive: (Boolean) -> Unit) {
    Spacer(Modifier.height(HubSpace.section - 8.dp))
    HubSection("Notifications")
    if (!allowed) HubRow("Notifications are off", subtitle = "Turn them on to hear when something needs you.", subtitleLines = 3, place = RowPlace.Only,
        leading = { HubTile(Glyphs.BellOff, HubTone.Warn) }, trailing = { HubTextButton("Turn on", onClick = onEnable) })
    else {
        SettingSwitch("Live alerts", if (live) "Sent right away, also while the app is closed." else "Android checks about every 15 minutes. Turn on to hear sooner.",
            live, RowPlace.Only, enabled = canLive, icon = Glyphs.Zap, onChange = onLive)
        Text("Notify me about", Modifier.padding(start = 4.dp, top = 18.dp, bottom = 8.dp), style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        NotificationChoices()
    }
}

/** A row that is one switch: the whole row toggles, but for [aside], a button under the switch. */
@Composable
internal fun SettingSwitch(title: String, subtitle: String, checked: Boolean, place: RowPlace, enabled: Boolean = true, icon: Glyphs? = null,
    aside: (@Composable () -> Unit)? = null, onChange: (Boolean) -> Unit) {
    val c = MaterialTheme.colorScheme
    HubRow(title, Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(place.top, place.top, place.bottom, place.bottom))
        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange), subtitle = subtitle, subtitleLines = 4, place = place,
        leading = icon?.let { { HubTile(it, if (checked) HubTone.Accent else HubTone.Neutral) } },
        trailing = {
            Column(horizontalAlignment = Alignment.End) {
                // Material's switch, a size down: a column of them must not be the loudest thing on the screen.
                Switch(checked, null, Modifier.graphicsLayer { scaleX = 0.82f; scaleY = 0.82f; transformOrigin = TransformOrigin(1f, 0.5f) }, enabled = enabled, colors = SwitchDefaults.colors(
                    checkedThumbColor = c.onPrimary, checkedTrackColor = c.primary, checkedBorderColor = Color.Transparent,
                    uncheckedThumbColor = c.onSurfaceVariant, uncheckedTrackColor = c.surfaceContainerHighest, uncheckedBorderColor = Color.Transparent))
                aside?.invoke()
            }
        })
}

// ---------------------------------------------------------------- app

@Composable
private fun AppGroup(update: UpdateState, canCheck: Boolean, onCheck: () -> Unit, onUpdate: () -> Unit) {
    val release = update.release
    val line = when {
        update.checking -> "Checking for updates…"
        update.progress != null -> "Downloading ${release?.versionName.orEmpty()}"
        update.installing -> "Waiting for Android to install ${release?.versionName.orEmpty()}"
        update.message != null -> update.message
        release != null -> "Version ${release.versionName} is ready"
        else -> null
    }
    Spacer(Modifier.height(HubSpace.section - 8.dp))
    HubSection("App")
    HubGroup {
        HubRow("Version ${BuildConfig.VERSION_NAME}", titleLines = 2, subtitle = line, subtitleLines = 3, place = RowPlace.First,
            subtitleColor = if (update.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            leading = { HubTile(Glyphs.Phone, if (release != null) HubTone.Accent else HubTone.Neutral) },
            trailing = {
                if (update.progress != null) Text("${update.progress}%", style = HubType.meta, color = MaterialTheme.colorScheme.onSurfaceVariant)
                else if (release != null && !update.installing) HubTextButton(if (update.failed) "Try again" else "Update", onClick = onUpdate)
                else if (release == null) HubTextButton("Check for updates", enabled = canCheck && !update.busy, onClick = onCheck)
            })
        AnimatedVisibility(update.progress != null, enter = expandVertically(HubMotion.move()) + fadeIn(HubMotion.fade()),
            exit = shrinkVertically(HubMotion.move()) + fadeOut(HubMotion.fadeOut())) {
            HubMeter((update.progress ?: 100) / 100f, Modifier.padding(start = 64.dp, end = HubSpace.l, bottom = 14.dp), height = 4.dp)
        }
    }
}
