package com.ikohub

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.content.IntentCompat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.ikohub.agenda.Agenda
import com.ikohub.agenda.AgendaNotify
import com.ikohub.agenda.AgendaOpen
import com.ikohub.machines.UpdateAlerts
import com.ikohub.mail.MailAlerts
import com.ikohub.notify.HubAlerts
import com.ikohub.ui.kit.Glyphs
import com.ikohub.ui.kit.HubEmpty
import com.ikohub.ui.kit.HubMotion
import com.ikohub.ui.kit.HubShell
import com.ikohub.ui.kit.HubTone
import com.ikohub.ui.kit.LocalHubShell
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch

private val Context.preferences by preferencesDataStore("hub_settings")
private val hubKey = stringPreferencesKey("hub")
private val pcKey = stringPreferencesKey("pc")
private val pcArchKey = stringPreferencesKey("pc_arch")
private val laptopKey = stringPreferencesKey("laptop")
private val tokenKey = stringPreferencesKey("token")
internal const val localNetwork = "android.permission.ACCESS_LOCAL_NETWORK"

/** The saved settings; [HubConfig.pc] is still the Windows base here ([hubConfigs] resolves it). */
private fun Context.savedHubConfigs() = preferences.data.map {
    val defaults = HubConfig.defaults
    val pc = it[pcKey] ?: defaults.pc
    // The built-in Arch base belongs with the built-in Windows one: a phone set to another PC gets no Arch side.
    val pcArch = it[pcArchKey] ?: if (pc == defaults.pc) defaults.pcArch else ""
    HubConfig(it[hubKey] ?: defaults.hub, pc, it[tokenKey] ?: defaults.token, pcArch, laptop = it[laptopKey] ?: defaults.laptop)
}.distinctUntilChanged()

/**
 * The settings with [HubConfig.pc] = the booted side of pc ([PcHost]); re-emits when pc switches OS. Never waits on
 * the PC: with no side known yet (first launch of 1.17.0) it starts on Windows and a background probe moves it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Context.hubConfigs(): Flow<HubConfig> {
    PcHost.restore(this)
    return savedHubConfigs().onEach(PcHost::ensure)
        .flatMapLatest { raw -> PcHost.side.map { PcHost.apply(raw, it) } }.distinctUntilChanged()
}

/** [hubConfigs] that also re-checks pc's side every [PcHost.WATCH_MS] while collected (the open app, Claude's watch). */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun Context.watchedHubConfigs(): Flow<HubConfig> = channelFlow {
    launch { savedHubConfigs().collectLatest { raw -> while (true) { PcHost.check(raw); delay(PcHost.WATCH_MS) } } }
    hubConfigs().collect { send(it) }
}

class MainActivity : ComponentActivity() {
    private val transfers by viewModels<FilesModel>()
    private val updates by viewModels<UpdatesModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Always the dark bars: the app has one, dark, theme whatever the phone's own is.
        val clear = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(clear, clear)
        if (savedInstanceState == null) receive(intent)
        com.ikohub.voice.LocalWhisper.warm()
        setContent { Hub(transfers, updates) }
    }

    // 12-08: the on-device voice model (~1.1 GB) goes soon after the app leaves the screen, so Android keeps the
    // process (no slow cold start next time) and the phone gets the memory back.
    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) com.ikohub.voice.LocalWhisper.background()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent) {
        if (intent.action == OpenTab.ACTION) {
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
            OpenTab.request.value = OpenTab.of(intent)
            // The group of new emails: their list, not the email that was still open in the tab.
            if (OpenTab.of(intent) == HubTab.Mail) MailAlerts.openMail.value = MailAlerts.LIST
            return
        }
        // A reminder or the widget: the Agenda tab takes it from AgendaOpen.request and clears it.
        if (intent.action == AgendaNotify.OPEN) {
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
            AgendaOpen.request.value = AgendaOpen.from(intent)
            return
        }
        if (intent.action == MailAlerts.OPEN_MAIL) {
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
            MailAlerts.openMail.value = intent.getLongExtra(MailAlerts.MAIL_ID, 0).takeIf { it > 0 }
            return
        }
        // Updates are ready on a machine: the Machines tab opens it.
        if (intent.action == UpdateAlerts.OPEN_MACHINE) {
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
            intent.getStringExtra(UpdateAlerts.MACHINE)?.let { UpdateAlerts.opened(this, it) }
            return
        }
        // R3: a "Claude finished / needs you" tap opens that chat (not again when reopened from Recents).
        if (intent.action == com.ikohub.claude.ClaudeAlerts.OPEN_CHAT) {
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
            com.ikohub.claude.ClaudeAlerts.openChat.value = intent.getStringExtra(com.ikohub.claude.ClaudeAlerts.SESSION_ID)?.takeIf { it.isNotBlank() }
            return
        }
        // 1.11.0: side key / "Talk to Claude" (via AssistActivity): the Claude tab listens for a new chat.
        if (intent.action == com.ikohub.claude.ClaudeVoice.START) {
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
            com.ikohub.claude.ClaudeVoice.request.value = com.ikohub.claude.ClaudeVoice.Request(
                android.os.SystemClock.elapsedRealtimeNanos(), intent.getBooleanExtra(com.ikohub.claude.ClaudeVoice.FROM_LOCK, false))
            return
        }
        val uris = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat
                .getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return
        }.ifEmpty {
            intent.clipData?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri } }.orEmpty()
        }.filter {
            it.scheme == "content" && checkUriPermission(
                it, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION
            ) == PackageManager.PERMISSION_GRANTED
        }.distinct()
        transfers.receive(uris)
    }
}

/**
 * One warm palette for every tab. 12-03: every role M3 reads is set (secondary, tertiary, error, the low / lowest /
 * highest containers, the inverse trio): left out, they fell back to Material's lavender and purple-grey (the selected
 * bottom-nav label, Settings' sheet backgrounds) and pink (errors).
 */
internal val HubColors = darkColorScheme(
    primary = Color(0xFFFFAD77),
    onPrimary = Color(0xFF49240E),
    primaryContainer = Color(0xFF653C24),
    onPrimaryContainer = Color(0xFFFFDBC6),
    secondary = Color(0xFFE7BFA6),
    onSecondary = Color(0xFF442A1B),
    secondaryContainer = Color(0xFF49372B),
    onSecondaryContainer = Color(0xFFFFDDCA),
    tertiary = Color(0xFF5AA9E6), // Term.agy
    onTertiary = Color(0xFF0B2236),
    error = Color(0xFFFF7A6B),
    onError = Color(0xFF3A0B05),
    errorContainer = Color(0xFF5C1E16),
    onErrorContainer = Color(0xFFFFDAD4),
    inverseSurface = Color(0xFFF8EEE8),
    inverseOnSurface = Color(0xFF2A211C),
    inversePrimary = Color(0xFF8A4F2B),
    background = Color(0xFF151210),
    surface = Color(0xFF1C1714),
    surfaceContainerLowest = Color(0xFF151210),
    surfaceContainerLow = Color(0xFF1F1915),
    surfaceContainer = Color(0xFF241C18),
    surfaceContainerHigh = Color(0xFF30241D),
    surfaceContainerHighest = Color(0xFF3A2C24),
    surfaceVariant = Color(0xFF352922),
    onBackground = Color(0xFFF8EEE8),
    onSurface = Color(0xFFF8EEE8),
    onSurfaceVariant = Color(0xFFD3BCAD),
    outline = Color(0xFF9D8473),
    outlineVariant = Color(0xFF4D3C31),
)

private const val SlideMs = 300

/** The frame: the tabs over the bottom bar, and over both Settings or the PC's remote control. */
@Composable
private fun Hub(transfers: FilesModel, updater: UpdatesModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    val lifecycle by owner.lifecycle.currentStateAsState()
    val foreground = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val configFlow = remember(context) { context.watchedHubConfigs() }
    val config by configFlow.collectAsStateWithLifecycle(initialValue = null)
    val shared by transfers.shared.collectAsStateWithLifecycle()
    val update by updater.updates.collectAsStateWithLifecycle()
    val pcSide by PcHost.side.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(StartTab) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var remote by rememberSaveable { mutableStateOf(false) }
    /** Something outside the app asked for [destination]: whatever covers the tabs goes. */
    fun goTo(destination: HubTab) {
        settings = false
        remote = false
        tab = destination
    }
    fun canConnect() = Build.VERSION.SDK_INT < 37 ||
        context.checkSelfPermission(localNetwork) == PackageManager.PERMISSION_GRANTED
    var allowed by remember { mutableStateOf(canConnect()) }
    var refused by rememberSaveable { mutableStateOf(false) }
    val requestNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        allowed = it
        refused = !it
    }
    val requestInstall = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val activeConfig = config
        if (activeConfig != null && context.packageManager.canRequestPackageInstalls()) {
            updater.download(activeConfig)
        } else {
            updater.installPermissionNeeded()
        }
    }
    val startUpdate: () -> Unit = {
        config?.let {
            if (context.packageManager.canRequestPackageInstalls()) {
                updater.download(it)
            } else {
                attempt {
                    requestInstall.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.fromParts("package", context.packageName, null)))
                }.onFailure { updater.installPermissionNeeded() }
            }
        }
    }
    LaunchedEffect(foreground) { if (foreground) allowed = canConnect() }
    val askedTab by OpenTab.request.collectAsStateWithLifecycle()
    LaunchedEffect(askedTab) { askedTab?.let { goTo(it); OpenTab.request.value = null } }
    // An email notification tap: the Mail tab takes the email from MailAlerts.openMail and clears it.
    val mail by MailAlerts.openMail.collectAsStateWithLifecycle()
    LaunchedEffect(mail) { if (mail != null) goTo(HubTab.Mail) }
    // Likewise a tap on "updates are ready": the Machines tab takes the machine from UpdateAlerts.openMachine.
    val machine by UpdateAlerts.openMachine.collectAsStateWithLifecycle()
    LaunchedEffect(machine) { if (machine != null) goTo(HubTab.Machines) }
    val agenda by AgendaOpen.request.collectAsStateWithLifecycle()
    LaunchedEffect(agenda) {
        val asked = agenda ?: return@LaunchedEffect
        goTo(HubTab.Agenda)
        // Nothing left for the tab to take: left standing, the same tap again would change nothing and do nothing.
        if (asked.id == null && !asked.add) AgendaOpen.request.value = null
    }
    // R3: a Claude notification tap: the Claude tab takes the chat from ClaudeAlerts.openChat and clears it.
    val claudeChat by com.ikohub.claude.ClaudeAlerts.openChat.collectAsStateWithLifecycle()
    LaunchedEffect(claudeChat) { if (claudeChat != null) goTo(HubTab.Claude) }
    // 1.11.0: a spoken new chat was asked for: the Claude tab takes it from ClaudeVoice.request and clears it.
    val voiceChat by com.ikohub.claude.ClaudeVoice.request.collectAsStateWithLifecycle()
    LaunchedEffect(voiceChat) { if (voiceChat != null) goTo(HubTab.Claude) }
    var notificationAllowed by remember { mutableStateOf(HubAlerts.allowed(context)) }
    var liveAlerts by remember { mutableStateOf(HubAlerts.running(context)) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationAllowed = HubAlerts.allowed(context)
    }
    LaunchedEffect(foreground) {
        if (foreground) {
            notificationAllowed = HubAlerts.allowed(context)
            liveAlerts = HubAlerts.running(context)
            // 12-05 reform: opening the app is seeing its notifications; the in-app lists are where to act.
            attempt { HubAlerts.clearOnOpen(context) }
            Agenda.start(context)
        }
    }
    LaunchedEffect(config, foreground, allowed, notificationAllowed) {
        val active = config?.takeIf { it.token.isNotBlank() }
        if (foreground && allowed && notificationAllowed && active != null) {
            HubAlerts.schedule(context)
        }
    }
    LaunchedEffect(config, allowed, update.busy) {
        if (allowed) config?.let(updater::checkOnLaunch)
    }
    LaunchedEffect(foreground, update.confirmation) {
        val confirmation = update.confirmation
        if (foreground && confirmation != null) {
            updater.confirmationShown()
            attempt { context.startActivity(confirmation) }.onFailure { updater.confirmationFailed() }
        }
    }
    LaunchedEffect(shared, config, allowed) {
        if (shared.isNotEmpty() && config != null && allowed) {
            goTo(HubTab.Files)
            transfers.uploadShared(config!!)
        }
    }

    MaterialTheme(colorScheme = HubColors, typography = com.ikohub.ui.kit.HubTypography) {
      CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground, LocalHubShell provides remember {
          HubShell(openSettings = { settings = true }, openRemote = { remote = true }, closeRemote = { remote = false })
      }) {
        // Settings and remote control cover the tabs. Once they stand still the tab under them keeps its state but stops
        // polling and drawing; it wakes as soon as they start to leave.
        val settingsAt = remember { MutableTransitionState(settings) }.apply { targetState = settings }
        val remoteAt = remember { MutableTransitionState(remote) }.apply { targetState = remote }
        val covered = (settings && settingsAt.currentState) || (remote && remoteAt.currentState)
        val behind = animateFloatAsState(if (settings) 1f else 0f, tween(SlideMs, easing = HubMotion.easeOut), label = "behind")
        val focus = LocalFocusManager.current
        LaunchedEffect(settings, remote) { if (settings || remote) focus.clearFocus() }

        val activeConfig = config
        val ready = allowed && activeConfig?.token?.isBlank() != true
        val link = rememberPhoneLink(activeConfig, foreground && ready)
        val reselect = remember { TabReselect() }
        // The bar's height, read only while measuring: a tab's imePadding must not add the bar (it is under the keyboard) again.
        val below = remember { mutableIntStateOf(0) }
        val barInsets = remember { BottomInsets(below) }
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            Column(Modifier.fillMaxSize().graphicsLayer { translationX = -0.2f * size.width * behind.value }
                .drawWithContent { if (!covered) drawContent() }
                .then(if (covered) Modifier.clearAndSetSemantics {} else Modifier)) {
                Box(Modifier.fillMaxWidth().weight(1f).windowInsetsPadding(hubInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
                    .consumeWindowInsets(barInsets)) {
                    when {
                        activeConfig == null -> Unit   // the saved settings take a few ms: no spinner to flash
                        !allowed -> NetworkGate(refused) { requestNetwork.launch(localNetwork) }
                        !ready -> HubEmpty(Glyphs.Key, "Connect to your machines", Modifier.align(Alignment.Center),
                            "The app needs the token once. It stays on this phone.", HubTone.Accent, "Add the token") { settings = true }
                        else -> {
                            val awake = foreground && !covered
                            val args = remember(activeConfig, awake) { TabArgs(activeConfig, awake, transfers) }
                            HubTabHost(tab, reselect) { it.screen(args) }
                        }
                    }
                }
                if (ready) Column(Modifier.fillMaxWidth().onSizeChanged { below.intValue = it.height }.background(MaterialTheme.colorScheme.surfaceContainerLow)
                    .windowInsetsPadding(hubInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))) {
                    HubStrip(update, link, startUpdate)
                    HubBar(HubTab.entries, tab, HubTab::label, HubTab::icon) { if (it == tab) reselect.again() else tab = it }
                }
            }
            AnimatedVisibility(settingsAt, enter = slideInHorizontally(tween(SlideMs, easing = HubMotion.easeOut)) { it },
                exit = slideOutHorizontally(tween(SlideMs, easing = HubMotion.easeOut)) { it }) {
                Box(Modifier.pointerInput(Unit) {}) {
                    if (activeConfig != null) SettingsScreen(activeConfig, pcSide, update, canCheck = allowed,
                        notificationAllowed = notificationAllowed, liveAlerts = liveAlerts, onBack = { settings = false },
                        onCheck = { updater.check(activeConfig) }, onUpdate = startUpdate,
                        enableNotifications = {
                            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                                PackageManager.PERMISSION_GRANTED && !context.getSharedPreferences("alert_prompt", Context.MODE_PRIVATE)
                                    .getBoolean("asked", false)) {
                                context.getSharedPreferences("alert_prompt", Context.MODE_PRIVATE).edit().putBoolean("asked", true).apply()
                                notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                            }
                        }, setLiveAlerts = { enabled ->
                            attempt { HubAlerts.setLive(context, enabled) }
                            liveAlerts = HubAlerts.running(context)
                        }) { updated ->
                        scope.launch {
                            context.preferences.edit {
                                it[hubKey] = updated.hub
                                it[pcKey] = updated.pcWindows
                                it[pcArchKey] = updated.pcArch
                                it[laptopKey] = updated.laptop
                                it[tokenKey] = updated.token
                            }
                            settings = false
                        }
                    }
                }
            }
            // Leaving it takes ControlScreen out of the composition, which closes its sockets: no stream runs unseen.
            AnimatedVisibility(remoteAt, enter = fadeIn(HubMotion.fade()), exit = fadeOut(HubMotion.fadeOut())) {
                Box(Modifier.pointerInput(Unit) {}) {
                    if (activeConfig != null && ready) RemoteHost(activeConfig, foreground && remote) { remote = false }
                }
            }
        }
      }
    }
}

/** Insets that are only a bottom of [height] pixels. */
private class BottomInsets(private val height: IntState) : WindowInsets {
    override fun getLeft(density: Density, layoutDirection: LayoutDirection) = 0
    override fun getTop(density: Density) = 0
    override fun getRight(density: Density, layoutDirection: LayoutDirection) = 0
    override fun getBottom(density: Density) = height.intValue
}

/** Android 17 asks before an app may talk to the local network; after a second no only Android's own settings can allow it. */
@Composable
private fun BoxScope.NetworkGate(refused: Boolean, ask: () -> Unit) {
    val activity = LocalActivity.current
    val settingsOnly = refused && activity?.shouldShowRequestPermissionRationale(localNetwork) == false
    HubEmpty(Glyphs.Wifi, "Let the app reach your machines", Modifier.align(Alignment.Center),
        if (settingsOnly) "Android won't ask again. Allow nearby devices or local network for home hub in its permissions."
        else "Android asks before an app may talk to your PC and servers.", HubTone.Accent,
        if (settingsOnly) "Open permissions" else "Allow access") {
        if (settingsOnly) attempt {
            activity?.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)))
        } else ask()
    }
}
