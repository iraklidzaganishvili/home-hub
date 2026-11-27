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
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.ikohub.claude.CBoxTermTarget
import com.ikohub.claude.ClaudeBoxScreen
import com.ikohub.machines.MachinesScreen
import com.ikohub.term.TermTarget
import com.ikohub.term.TerminalPane
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val Context.preferences by preferencesDataStore("hub_settings")
private val hubKey = stringPreferencesKey("hub")
private val pcKey = stringPreferencesKey("pc")
private val tokenKey = stringPreferencesKey("token")
internal const val localNetwork = "android.permission.ACCESS_LOCAL_NETWORK"

internal fun Context.hubConfigs() = preferences.data.map {
    val defaults = HubConfig.defaults
    HubConfig(it[hubKey] ?: defaults.hub, it[pcKey] ?: defaults.pc, it[tokenKey] ?: defaults.token)
}

private enum class Tab { Claude, Control, Files, Machines }

class MainActivity : ComponentActivity() {
    private val transfers by viewModels<FilesModel>()
    private val updates by viewModels<UpdatesModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) receive(intent)
        setContent { Hub(transfers, updates) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent) {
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

private val HubColors = darkColorScheme(
    primary = Color(0xFFFFAD77),
    onPrimary = Color(0xFF49240E),
    primaryContainer = Color(0xFF653C24),
    onPrimaryContainer = Color(0xFFFFDBC6),
    secondaryContainer = Color(0xFF49372B),
    onSecondaryContainer = Color(0xFFFFDDCA),
    background = Color(0xFF151210),
    surface = Color(0xFF1C1714),
    surfaceContainer = Color(0xFF241C18),
    surfaceContainerHigh = Color(0xFF30241D),
    surfaceVariant = Color(0xFF352922),
    onBackground = Color(0xFFF8EEE8),
    onSurface = Color(0xFFF8EEE8),
    onSurfaceVariant = Color(0xFFD3BCAD),
    outline = Color(0xFF9D8473),
    outlineVariant = Color(0xFF4D3C31),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Hub(transfers: FilesModel, updater: UpdatesModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    val lifecycle by owner.lifecycle.currentStateAsState()
    val foreground = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val configFlow = remember(context) { context.hubConfigs() }
    val config by configFlow.collectAsStateWithLifecycle(initialValue = null)
    val shared by transfers.shared.collectAsStateWithLifecycle()
    val update by updater.updates.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableStateOf(Tab.Claude) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    fun canConnect() = Build.VERSION.SDK_INT < 37 ||
        context.checkSelfPermission(localNetwork) == PackageManager.PERMISSION_GRANTED
    var allowed by remember { mutableStateOf(canConnect()) }
    val requestNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        allowed = it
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
            tab = Tab.Files
            transfers.uploadShared(config!!)
        }
    }

    MaterialTheme(colorScheme = HubColors) {
        val compactControl = tab == Tab.Control && resourcesLandscape()
        Scaffold(
            topBar = {
                // The Claude box takes the whole height (Settings moves into its ⋮ menu).
                if (!compactControl && tab != Tab.Claude) TopAppBar(
                    title = {
                        Text("Home Hub", style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface)
                    },
                    actions = { TextButton(onClick = { showSettings = true }) { Text("Settings") } },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
                )
            },
            bottomBar = {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                    Tab.entries.forEach { destination ->
                        NavigationBarItem(selected = tab == destination, onClick = { tab = destination },
                            icon = { TabIcon(destination, tab == destination) }, label = { Text(destination.name) },
                            alwaysShowLabel = !compactControl)
                    }
                }
            }
        ) { padding ->
            // consumeWindowInsets: the Claude box's imePadding must not add the bottom bar's inset twice.
            Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                if (allowed && !showSettings && update.release != null) {
                    UpdateBanner(update, startUpdate, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                }
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    val activeConfig = config
                    when {
                        activeConfig == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                        !allowed -> Column(
                            Modifier.align(Alignment.Center).padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text("Allow local network access to connect to your servers.")
                            Button(onClick = { requestNetwork.launch(localNetwork) }) { Text("Allow access") }
                        }
                        tab == Tab.Control -> ControlScreen(activeConfig, foreground, compactControl)
                        tab == Tab.Machines -> MachinesScreen(activeConfig, foreground)
                        tab == Tab.Claude -> {
                            val api = remember(activeConfig) { HubApi(activeConfig) }
                            ClaudeBoxScreen(activeConfig, foreground, onSettings = { showSettings = true }) { target, modifier ->
                                TerminalPane(target.toTermTarget(), api, modifier)
                            }
                        }
                        else -> FilesScreen(activeConfig, transfers, foreground)
                    }
                }
            }
        }
        if (showSettings && config != null) {
            SettingsSheet(config!!, onDismiss = { showSettings = false }, update = update,
                onCheck = { config?.let { updater.check(it) } }, onUpdate = startUpdate, canCheck = allowed) { updated ->
                scope.launch {
                    context.preferences.edit {
                        it[hubKey] = updated.hub
                        it[pcKey] = updated.pc
                        it[tokenKey] = updated.token
                    }
                    showSettings = false
                }
            }
        }
    }
}

private fun CBoxTermTarget.toTermTarget(): TermTarget = when (this) {
    is CBoxTermTarget.Session -> TermTarget.Session(sessionId)
}

@Composable
private fun resourcesLandscape(): Boolean =
    androidx.compose.ui.platform.LocalConfiguration.current.orientation ==
        android.content.res.Configuration.ORIENTATION_LANDSCAPE

@Composable
private fun TabIcon(tab: Tab, selected: Boolean) {
    val color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(23.dp)) {
        val stroke = 1.7.dp.toPx()
        fun line(x: Float, y: Float, x2: Float, y2: Float) =
            drawLine(color, Offset(size.width * x, size.height * y), Offset(size.width * x2, size.height * y2), stroke)
        fun rect(x: Float, y: Float, w: Float, h: Float) = drawRoundRect(color,
            topLeft = Offset(size.width * x, size.height * y), size = Size(size.width * w, size.height * h),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(2.dp.toPx()), style = Stroke(stroke))
        when (tab) {
            Tab.Control -> {
                rect(.10f, .13f, .80f, .55f)
                line(.50f, .68f, .50f, .85f)
                line(.34f, .86f, .66f, .86f)
            }
            Tab.Files -> {
                rect(.10f, .34f, .80f, .51f)
                line(.16f, .34f, .16f, .20f)
                line(.16f, .20f, .44f, .20f)
                line(.44f, .20f, .55f, .34f)
            }
            Tab.Machines -> {
                rect(.12f, .14f, .76f, .30f)
                rect(.12f, .56f, .76f, .30f)
                line(.24f, .29f, .36f, .29f)
                line(.24f, .71f, .36f, .71f)
            }
            Tab.Claude -> {
                rect(.10f, .16f, .80f, .68f)
                line(.24f, .36f, .38f, .48f)
                line(.38f, .48f, .24f, .60f)
                line(.46f, .62f, .66f, .62f)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsSheet(
    config: HubConfig,
    onDismiss: () -> Unit,
    update: UpdateState,
    onCheck: () -> Unit,
    onUpdate: () -> Unit,
    canCheck: Boolean,
    onSave: (HubConfig) -> Unit,
) {
    var hub by rememberSaveable { mutableStateOf(config.hub) }
    var pc by rememberSaveable { mutableStateOf(config.pc) }
    var token by remember { mutableStateOf(config.token) }
    val validUrls = attempt { baseUrl(hub); baseUrl(pc) }.isSuccess
    val validToken = token.trim().isNotEmpty() && token.trim().all { it in '!'..'~' }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Connection settings", style = MaterialTheme.typography.headlineSmall)
            OutlinedTextField(hub, { hub = it }, Modifier.fillMaxWidth(),
                label = { Text("Home server URL") }, singleLine = true)
            OutlinedTextField(pc, { pc = it }, Modifier.fillMaxWidth(),
                label = { Text("PC URL") }, singleLine = true)
            OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(),
                label = { Text("API token") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
            if (!validUrls) Text("Use HTTPS or a Tailscale IP over HTTP.",
                color = MaterialTheme.colorScheme.error)
            Button(onClick = { onSave(HubConfig(hub.trim(), pc.trim(), token.trim())) },
                enabled = validUrls && validToken) { Text("Save") }
            HorizontalDivider()
            Text("Installed version ${BuildConfig.VERSION_NAME}")
            OutlinedButton(onClick = onCheck, enabled = canCheck && !update.busy) {
                Text(if (update.checking) "Checking for updates…" else "Check for updates")
            }
            if (update.release != null) {
                UpdateBanner(update, onUpdate)
            } else {
                update.message?.let {
                    Text(it, color = if (update.failed) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun UpdateBanner(update: UpdateState, onUpdate: () -> Unit, modifier: Modifier = Modifier) {
    val release = update.release ?: return
    val percent = update.progress
    Surface(modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Update available v${release.versionName}", Modifier.weight(1f))
                when {
                    percent != null -> Text("Downloading $percent%")
                    update.installing -> Text("Waiting for Android…")
                    else -> TextButton(onClick = onUpdate) { Text("Update") }
                }
            }
            if (percent != null) {
                LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
            }
            update.message?.let {
                Text(it, color = if (update.failed) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
