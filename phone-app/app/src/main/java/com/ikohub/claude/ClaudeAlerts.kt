package com.ikohub.claude

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.ikohub.HubConfig
import com.ikohub.HubTab
import com.ikohub.JustPosted
import com.ikohub.MainActivity
import com.ikohub.OpenTab
import com.ikohub.R
import com.ikohub.attempt
import com.ikohub.notify.HubAlerts
import com.ikohub.watchedHubConfigs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * R3 3.7 (plan option a, app only): "Claude needs you" notifications. While a chat started from the phone works, a
 * foreground service ([ClaudeWatchService]) keeps its own Claude event stream open and feeds [ClaudeTurnWatch]; the
 * service ends itself once nothing has worked for [IDLE_STOP_S]. The permission check is the shared one
 * ([HubAlerts.allowed]).
 * 12-05 reform (the user: ~25 notifications per Claude session): no "done" notifications at all, and "needs you" only for
 * phone chats (`!isComputer`; the CLI Claudes on pc are watched at pc), grouped and alerting once.
 */
internal object ClaudeAlerts {
    const val OPEN_CHAT = "com.ikohub.claude.OPEN_CHAT"
    const val SESSION_ID = "sessionId"
    const val WATCH_ID = 2
    private const val WATCH = "claude_watch"
    /** The old "Claude finished" channel, deleted so it leaves the app's notification settings. */
    private const val DONE = "claude_done"
    private const val NEEDS = "claude_needs"
    private const val TAG = "claude:"
    private const val GROUP = "com.ikohub.claude.NEEDS"
    private const val SUMMARY_TAG = "claude-summary"
    private const val PREFS = "claude_alerts"
    private const val NOTIFY = "notify"

    /** Stop the watch after this long with nothing working (seconds). */
    const val IDLE_STOP_S = 180.0
    /** …or after this long without reaching the PC. */
    const val OFFLINE_STOP_S = 600.0
    /** …and never run longer than this in one go (a chat stuck "working" must not keep it forever). */
    const val MAX_RUN_S = 6 * 3600.0
    /** A second alert of the same chat within this many seconds is posted silently (no storm of buzzes). */
    const val QUIET_REPEAT_S = 60.0

    /** The chat the user is looking at right now (app in front, that chat open): never notified. */
    @Volatile var focused: String? = null

    /** A notification tap asked to open this chat; the Claude tab selects it and clears this. */
    val openChat = MutableStateFlow<String?>(null)

    private val lastLoud = HashMap<String, Double>()

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** the user's ⋮ switch "Notify when a phone chat needs you" (default on). */
    fun enabled(context: Context) = prefs(context).getBoolean(NOTIFY, true)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(NOTIFY, on).apply()
        if (!on) attempt { context.stopService(Intent(context, ClaudeWatchService::class.java)) }
    }

    /** Switched on and Android lets the app post (and reach the network). */
    fun wanted(context: Context) = enabled(context) && HubAlerts.allowed(context) && HubAlerts.networkAllowed(context)

    /** A chat works: make sure the watch runs. Call only while the app is in front (Android refuses a background start). */
    fun ensureWatching(context: Context) {
        if (!wanted(context) || ClaudeWatchService.running) return
        attempt {
            ContextCompat.startForegroundService(context, Intent(context, ClaudeWatchService::class.java))
            ClaudeWatchService.running = true
        }
    }

    private fun channels(context: Context): NotificationManager =
        context.getSystemService(NotificationManager::class.java).apply {
            createNotificationChannels(listOf(
                NotificationChannel(NEEDS, "Claude needs you", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "A Claude chat started from the phone stopped to ask a question or for permission."
                },
                NotificationChannel(WATCH, "Watching Claude chats", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "Shown while the app follows a working phone chat to tell you when it needs you."
                },
            ))
            attempt { deleteNotificationChannel(DONE) }
        }

    fun watchNotification(context: Context): Notification {
        channels(context)
        return NotificationCompat.Builder(context, WATCH).setSmallIcon(R.drawable.ic_claude_notification)
            .setContentTitle("Watching Claude").setContentText("You'll hear when a phone chat needs you")
            .setOngoing(true).setContentIntent(OpenTab.intent(context, HubTab.Claude)).setShowWhen(false).setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .build()
    }

    /** "fix grades: done · worked 2m 05s" / "fix grades needs you". */
    fun titleOf(a: ClaudeAlert): String = when (a) {
        is ClaudeAlert.Done -> a.title + ": done" + (a.workedSecs?.let { " · " + CBoxBlocks.workedText(it).replaceFirst("Worked for", "worked") } ?: "")
        is ClaudeAlert.NeedsYou -> a.title + " needs you"
    }

    /** Loud unless the same chat already buzzed within [QUIET_REPEAT_S] (or a quiet "done"). */
    @Synchronized
    fun loud(a: ClaudeAlert, now: Double): Boolean {
        if (a is ClaudeAlert.Done && a.quiet) return false
        val last = lastLoud[a.sessionId]
        if (last != null && now - last < QUIET_REPEAT_S) return false
        lastLoud[a.sessionId] = now
        return true
    }

    private fun openIntent(context: Context, sessionId: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).setAction(OPEN_CHAT)
            // The data URI makes each chat's PendingIntent distinct, so a tap never opens another chat.
            .setData(Uri.parse("ikohub://claude/chat/" + Uri.encode(sessionId))).putExtra(SESSION_ID, sessionId)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** One notification per chat (a newer one replaces it without buzzing again), grouped under one summary. */
    fun post(context: Context, a: ClaudeAlert.NeedsYou, now: Double = System.currentTimeMillis() / 1000.0) {
        if (!HubAlerts.allowed(context)) return
        val manager = channels(context)
        val builder = NotificationCompat.Builder(context, NEEDS)
            .setSmallIcon(R.drawable.ic_claude_notification)
            .setContentTitle(titleOf(a)).setContentText(a.what)
            .setStyle(NotificationCompat.BigTextStyle().bigText(a.what))
            .setAutoCancel(true).setContentIntent(openIntent(context, a.sessionId))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setGroup(GROUP).setOnlyAlertOnce(true)
            .setSilent(!loud(a, now))
        JustPosted.add(TAG + a.sessionId)
        attempt { manager.notify(TAG + a.sessionId, 0, builder.build()) }
        attempt { summarize(context, manager) }
    }

    /**
     * The group summary, once two chats need the user; gone with the last of them. Until then every post renews it: Android
     * ends it 3 days after its own last one, and it takes the chats along.
     */
    private fun summarize(context: Context, manager: NotificationManager, cleared: Set<String> = emptySet()) {
        JustPosted.remove(cleared)
        val active = manager.activeNotifications.mapNotNull { it.tag }
        val shown = (active.filter { it.startsWith(TAG) }.toSet() + JustPosted.tags(TAG) - cleared).size
        if (shown == 0) { manager.cancel(SUMMARY_TAG, 0); return }
        if (shown < 2 && SUMMARY_TAG !in active) return
        manager.notify(SUMMARY_TAG, 0, NotificationCompat.Builder(context, NEEDS)
            .setSmallIcon(R.drawable.ic_claude_notification)
            .setContentTitle(if (shown == 1) "1 Claude chat needs you" else "$shown Claude chats need you")
            .setContentText("Open the Claude tab to answer.")
            .setGroup(GROUP).setGroupSummary(true).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setOnlyAlertOnce(true).setAutoCancel(true)
            .setContentIntent(OpenTab.intent(context, HubTab.Claude))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).build())
    }

    /** the user opened [sessionId]: its notification has done its job. */
    fun clear(context: Context, sessionId: String) {
        attempt {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.cancel(TAG + sessionId, 0)
            summarize(context, manager, setOf(TAG + sessionId))
        }
    }
}

/** A chat whose "needs you" may notify: started from the phone, not one of the CLI Claudes running on pc. */
internal fun notifiable(s: CBoxSession) = !s.isComputer

/**
 * Keeps one Claude event stream open while a chat works (its own [ClaudeBoxModel], not the screen's: the screen stops
 * its stream when the user leaves the tab) and posts [ClaudeAlerts] from [ClaudeTurnWatch]. Ends itself once nothing has
 * worked for [ClaudeAlerts.IDLE_STOP_S], the PC was out of reach for [ClaudeAlerts.OFFLINE_STOP_S], after
 * [ClaudeAlerts.MAX_RUN_S], or when the user switches the notifications off.
 */
class ClaudeWatchService : Service() {
    companion object {
        @Volatile internal var running = false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (job?.isActive != true) {
            startForeground(ClaudeAlerts.WATCH_ID, ClaudeAlerts.watchNotification(this))
            running = true
            job = scope.launch {
                try {
                    // 1.17.0: watched, so a switch of pc's OS mid-watch moves the watch to the booted side.
                    watchedHubConfigs().collectLatest { config -> watch(config); stopSelf() }
                } finally {
                    running = false
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun watch(config: HubConfig) {
        if (config.token.isBlank()) return
        coroutineScope {
            val model = ClaudeBoxModel(CBoxRouter.of(config, CBoxMachinePrefs.Shared(applicationContext)), this)
            model.start()
            val watch = ClaudeTurnWatch()
            fun clock() = System.currentTimeMillis() / 1000.0
            val began = clock()
            var lastBusy = began
            var offlineSince: Double? = null
            while (isActive) {
                delay(1_000)
                val now = clock()
                val ui = model.ui.value
                if (ui.loaded) {
                    val store = ui.store
                    // Phone chats only, and only "needs you": a finished turn is information, not a call to act.
                    val alerts = watch.step(store.sessions.values.filter(::notifiable), store.serverNow(now), ClaudeAlerts.focused)
                    for (a in alerts.filterIsInstance<ClaudeAlert.NeedsYou>()) ClaudeAlerts.post(this@ClaudeWatchService, a, now)
                    if (watch.busy || watch.pending) lastBusy = now
                }
                offlineSince = if (ui.link == Link.Live) null else offlineSince ?: now
                val gone = offlineSince?.let { now - it > ClaudeAlerts.OFFLINE_STOP_S } == true
                if (!ClaudeAlerts.wanted(this@ClaudeWatchService) || now - lastBusy > ClaudeAlerts.IDLE_STOP_S || gone ||
                    now - began > ClaudeAlerts.MAX_RUN_S) break
            }
            model.stop()
            coroutineContext.cancelChildren()
        }
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
