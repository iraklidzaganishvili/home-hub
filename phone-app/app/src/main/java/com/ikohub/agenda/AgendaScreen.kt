package com.ikohub.agenda

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.ikohub.HubConfig
import com.ikohub.attempt
import com.ikohub.notify.HubAlerts
import com.ikohub.notify.NotifyCategory
import com.ikohub.notify.NotifyPrefs
import com.ikohub.mail.MailAlerts
import com.ikohub.ui.HubRefresh
import com.ikohub.ui.kit.*
import java.time.LocalDate
import kotlinx.coroutines.delay

private const val SYNC_MS = 120_000L
private const val BAR_MS = 5_000L
private const val LATE_TAP_MS = 1_000L
private const val GONE = "That item is no longer in your agenda."
/** A window lower than this (a phone held sideways) has no room for a month and a list. */
private const val MONTH_DP = 560

/**
 * Where the user is in the calendar: the [day] he picked instead of today, and a day of the week or month in view ([shown]).
 * Good for as long as today is [on] and nothing outside the app has opened the tab since ([tap]); then it is today again.
 */
private data class Place(val on: LocalDate, val tap: Long, val shown: LocalDate = on, val day: LocalDate? = null)

private val placeSaver = listSaver<Place, Long>({ listOf(it.on.toEpochDay(), it.tap, it.shown.toEpochDay()) + listOfNotNull(it.day?.toEpochDay()) },
    { Place(LocalDate.ofEpochDay(it[0]), it[1], LocalDate.ofEpochDay(it[2]), it.getOrNull(3)?.let(LocalDate::ofEpochDay)) })

/**
 * What does the user have to do now, and where does he have to be today? One tap ticks, one more puts off. [openId] is the
 * item a notification asked for, [openAdd] the widget's "+"; [openTaken] is called once it is open, or the screen said
 * that the item is gone. [tap]: see [AgendaOpen.tap].
 */
@Composable
internal fun AgendaScreen(config: HubConfig, foreground: Boolean, openId: String?, openAdd: Boolean, tap: Long, openTaken: () -> Unit) {
    val context = LocalContext.current
    AgendaScreen(remember(config) { AgendaModel(context, config) }, foreground, openId, openAdd, tap, openTaken)
}

@Composable
internal fun AgendaScreen(model: AgendaModel, foreground: Boolean, openId: String? = null, openAdd: Boolean = false, tap: Long = 0, openTaken: () -> Unit = {}) {
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf(false) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(model, foreground) { if (foreground) model.watch() }
    LaunchedEffect(model, foreground) { while (foreground) { model.gate.reload(); delay(SYNC_MS) } }

    val state by model.state.collectAsState()
    val synced = state?.synced == true
    val known = synced || state?.items?.isNotEmpty() == true
    val here = state?.items?.any { it.id == openId } == true
    LaunchedEffect(openId, here, synced) {
        if (openId == null || !here && !synced) return@LaunchedEffect
        if (here) { adding = false; open = openId }
        else if (state?.gone(openId) == true) model.failed = GONE
        openTaken()
    }

    LaunchedEffect(openAdd) { if (openAdd) { open = null; adding = true; openTaken() } }

    val today = model.page?.today ?: dayOf(model.now(), model.zone())
    val home = Place(today, tap)
    var kept by rememberSaveable(stateSaver = placeSaver) { mutableStateOf(home) }
    val place = kept.takeIf { it.on == today && it.tap == tap } ?: home
    var month by rememberSaveable { mutableStateOf(false) }
    val roomy = LocalConfiguration.current.screenHeightDp >= MONTH_DP
    // Before the first frame: a turned phone would flash today's list.
    remember(model) { model.look(place.day, atOnce = true) }
    LaunchedEffect(model, place.day) { model.look(place.day) }
    BackHandler(foreground && place.day != null) { kept = home }

    val page = model.page
    Column(Modifier.fillMaxSize()) {
        HubHeader(page?.title ?: dateText(place.day ?: today), subtitle = page?.takeUnless { it.waiting }?.line ?: " ") {
            if (roomy) HubTextButton(if (month) "Week" else "Month") { month = !month }
        }
        AgendaStrip(page?.marks ?: AgendaMarks(today), place.shown, place.day, month && roomy, onShown = { kept = place.copy(shown = it) },
            onDay = { kept = if (it == today) home else Place(today, tap, it, it.takeIf { it != place.day }) }, onToday = { kept = home })
        Notices(model, page, foreground)
        Box(Modifier.fillMaxWidth().weight(1f)) {
            HubRefresh(model.gate, enabled = foreground) {
                when {
                    page == null || page.waiting && page.notice == null -> AgendaSkeleton()
                    page.waiting -> Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
                        HubEmpty(Glyphs.WifiOff, "Your agenda is not on this phone yet", text = "${page.notice} Check that this phone is online and Tailscale is on.",
                            tone = HubTone.Bad, action = "Try again") { model.gate.pull(scope) }
                    }
                    // Each day has its own scroll, and the normal list is where he left it when he comes back.
                    else -> AnimatedContent(page, transitionSpec = { fadeIn(HubMotion.fade()) togetherWith fadeOut(HubMotion.fadeOut()) using null },
                        contentKey = { it.day }, label = "list") { of ->
                        AgendaList(of, if (of.day == null) list else rememberLazyListState(), onOpen = { open = it }, onFold = model::toggleDone,
                            onMail = { MailAlerts.openMail.value = it }, onAdd = model::accept, onDecline = model::decline, onMove = model::move, onDrop = model::drop,
                            onTick = { haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); model.tick(it) })
                    }
                }
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(HubSpace.gutter)) {
                UndoBar(model)
                if (page?.waiting == false) AddButton(Modifier.align(Alignment.End)) { adding = true }
            }
        }
    }

    val item = remember(state, open) { state?.items?.find { it.id == open } }
    if (item != null) {
        key(item.id) {
            AgendaDetail(item, model.now(), model.zone(), remember(model) {
                DetailActions({ haptics.performHapticFeedback(HapticFeedbackType.SegmentTick); model.tick(it.id) }, model::move, model::drop, model::restore)
            }) { open = null }
        }
    } else if (open != null && known) LaunchedEffect(open) {
        // Deleted elsewhere, and the list that has just come knows: the sheet would go without a word.
        if (open?.let { state?.gone(it) } == true) model.failed = GONE
        open = null
    }
    if (adding) AgendaAddSheet(model.now, model.zone(), place.day, model::add) { adding = false }
}

/** What stands between the user and a reminder, or between him and a fresh list. One line each, and only when it is so. */
@Composable
private fun Notices(model: AgendaModel, page: AgendaPage?, foreground: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var silent by remember { mutableStateOf(silencedBy(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { silent = silencedBy(context) }
    LaunchedEffect(foreground, page) { silent = silencedBy(context) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { silent = silencedBy(context) }
    Column(Modifier.fillMaxWidth().padding(horizontal = HubSpace.gutter)) {
        val place = Modifier.padding(vertical = 6.dp)
        silent?.let { by ->
            HubNotice("Reminders can't ring: ${by.why}", place, action = "Turn on") {
                when (by) {
                    Silencer.App -> {
                        // Android asks only once or twice; after that its settings page is the only way.
                        val prompt = context.getSharedPreferences("alert_prompt", Context.MODE_PRIVATE)
                        if (Build.VERSION.SDK_INT >= 33 && !prompt.getBoolean("asked", false) &&
                            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                            prompt.edit().putBoolean("asked", true).apply()
                            ask.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                        } else settings(context, Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    }
                    Silencer.Switch -> NotifyPrefs.set(context, NotifyCategory.Agenda, true)
                    Silencer.Android -> settings(context, Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                }
                silent = silencedBy(context)
            }
        }
        model.failed?.let { HubNotice(it, place.semantics { liveRegion = LiveRegionMode.Polite }, action = "OK") { model.failed = null } }
        val refused = model.state.collectAsState().value?.refused.orEmpty()
        if (refused.isNotEmpty()) HubNotice(refused.joinToString(" "), place.semantics { liveRegion = LiveRegionMode.Polite }, action = "OK") { model.seen(refused) }
        if (page != null && !page.waiting) page.notice?.let { HubNotice(it, place, HubTone.Warn, action = "Retry") { model.gate.pull(scope) } }
    }
}

private enum class Silencer(val why: String) {
    App("notifications are off for Home Hub."), Switch("Agenda is switched off in Settings."), Android("Android has the Agenda reminders silenced.")
}

private fun silencedBy(context: Context): Silencer? = when {
    !HubAlerts.allowed(context) -> Silencer.App
    NotifyCategory.Agenda !in NotifyPrefs.enabled(context) -> Silencer.Switch
    // The channel exists only after the first reminder.
    context.getSystemService(NotificationManager::class.java).getNotificationChannel(AgendaNotify.CHANNEL)
        ?.let { it.importance < NotificationManager.IMPORTANCE_DEFAULT } == true -> Silencer.Android
    else -> null
}

private fun settings(context: Context, page: String) {
    attempt {
        context.startActivity(Intent(page).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            .putExtra(Settings.EXTRA_CHANNEL_ID, AgendaNotify.CHANNEL))
    }
}

/** The kit has no floating button; this one is its selected chip, larger, over the list. */
@Composable
private fun AddButton(modifier: Modifier, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(modifier.shadow(8.dp, HubShape.pill).hubPress(HubShape.pill, onClick = onClick).background(c.primaryContainer).heightIn(min = 54.dp)
        .padding(start = 18.dp, end = 22.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(Glyphs.Plus, c.onPrimaryContainer, 20.dp)
        Text("Add", Modifier.padding(start = HubSpace.s), style = MaterialTheme.typography.labelLarge, color = c.onPrimaryContainer)
    }
}

/** Says what the last tap did, and takes it back. */
@Composable
private fun UndoBar(model: AgendaModel) {
    val bar = model.bar
    val patience = LocalAccessibilityManager.current
    LaunchedEffect(bar) {
        if (bar == null) return@LaunchedEffect
        delay(patience?.calculateRecommendedTimeoutMillis(BAR_MS, containsText = true, containsControls = true) ?: BAR_MS)
        if (model.bar === bar) model.bar = null
    }
    // Keeps its words while it leaves.
    var shown by remember { mutableStateOf(bar) }
    if (bar != null) shown = bar
    // Its place takes taps a moment longer: an Undo tapped too late must not reach the list below.
    var guarded by remember { mutableStateOf(false) }
    LaunchedEffect(bar != null) { if (bar == null) delay(LATE_TAP_MS); guarded = bar != null }
    Box(if (guarded) Modifier.fillMaxWidth().heightIn(min = 64.dp).pointerInput(Unit) {} else Modifier, contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(bar != null, enter = expandVertically(HubMotion.move()) + fadeIn(HubMotion.fade()),
            exit = shrinkVertically(HubMotion.move()) + fadeOut(HubMotion.fadeOut())) {
            val said = shown ?: return@AnimatedVisibility
            val c = MaterialTheme.colorScheme
            Row(Modifier.padding(bottom = HubSpace.m).fillMaxWidth().shadow(8.dp, HubShape.card).background(c.surfaceContainerHighest)
                .heightIn(min = 52.dp).padding(start = HubSpace.l, end = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically) {
                Text(said.said, style = MaterialTheme.typography.labelLarge, color = c.onSurface, maxLines = 1)
                Text(" · ${said.title}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                said.undo?.let { undo -> HubTextButton("Undo", onClick = undo) }
            }
        }
    }
}
