package com.ikohub.claude

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ikohub.HubTab
import com.ikohub.OpenTab
import com.ikohub.R
import com.ikohub.attempt
import com.ikohub.notify.HubAlerts
import com.ikohub.hubConfigs
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

// ---- 1.10.2: weekly usage away from the app (notifications at 80 / 90 / 100 % and on the reset; the home-screen widget) ----

/** One weekly reading: [at] = when Claude reported it, [resetsAt] = the week's end (both PC epoch seconds). */
internal data class UsageReading(val at: Double, val pct: Double, val resetsAt: Double)

/**
 * What has been said about the weekly usage, kept across process death (SharedPreferences).
 * [week] = `resets_at` of the week the thresholds belong to; [fired] = the highest threshold announced in it (0 = none);
 * [lastAt] = the newest reading acted on (an older one is never alerted from); [resetSaid] = the week whose reset was announced.
 */
internal data class UsageAlertState(val week: Double? = null, val fired: Int = 0, val lastAt: Double? = null, val resetSaid: Double? = null)

internal sealed interface UsageNotice {
    /** The weekly % crossed [threshold] (80 / 90 / 100). A jump over several says only the highest. */
    data class Crossed(val threshold: Int, val pct: Double, val resetsAt: Double) : UsageNotice
    /** The first reading of a new week arrived ("New week: 0% used"). */
    data class NewWeek(val pct: Double, val resetsAt: Double) : UsageNotice
    /** The old week's `resets_at` passed and no reading of the new week came yet. */
    data class WeekReset(val at: Double) : UsageNotice
}

internal object UsageAlertLogic {
    val THRESHOLDS = listOf(100, 90, 80)

    fun crossed(pct: Double): Int = THRESHOLDS.firstOrNull { pct >= it } ?: 0

    /**
     * One check: [r] = the newest reading (null = none: PC out of reach, or no reading on the PC), [now] = the PC's clock.
     * The first check ever only takes the baseline (no burst of alerts on install or update). A reading not newer than
     * the last one acted on, or of an earlier week, changes nothing. The reset is said once per week: "Week reset" when
     * the old `resets_at` passes first, else "New week" with the first reading of the new week.
     */
    fun step(state: UsageAlertState, r: UsageReading?, now: Double): Pair<UsageAlertState, List<UsageNotice>> {
        var s = state
        val out = ArrayList<UsageNotice>(2)
        val fresh = r != null && (s.lastAt == null || r.at > s.lastAt!!)
        if (r != null && fresh) {
            val week = s.week
            when {
                week == null -> s = UsageAlertState(r.resetsAt, crossed(r.pct), r.at, r.resetsAt.takeIf { now > it })
                r.resetsAt < week -> {}   // a reading of an earlier week: nothing to say
                r.resetsAt > week -> {
                    if (s.resetSaid != week) {
                        out += UsageNotice.NewWeek(r.pct, r.resetsAt)
                        s = UsageAlertState(r.resetsAt, crossed(r.pct), r.at, week)
                    } else {
                        s = UsageAlertState(r.resetsAt, 0, r.at, week)
                        s = threshold(s, r, now, out)
                    }
                }
                else -> s = threshold(s.copy(lastAt = r.at), r, now, out)
            }
        }
        val week = s.week
        if (week != null && now > week && s.resetSaid != week) {
            out += UsageNotice.WeekReset(week)
            s = s.copy(resetSaid = week)
        }
        return s to out
    }

    private fun threshold(s: UsageAlertState, r: UsageReading, now: Double, out: MutableList<UsageNotice>): UsageAlertState {
        if (now > r.resetsAt) return s   // its week is over: the % means nothing now
        val c = crossed(r.pct)
        if (c <= s.fired) return s
        out += UsageNotice.Crossed(c, r.pct, r.resetsAt)
        return s.copy(fired = c)
    }

    /** "Claude: 83% of the week used" + "Passed 80% · resets Thu 21:03". */
    fun words(n: UsageNotice): Pair<String, String> = when (n) {
        is UsageNotice.Crossed ->
            if (n.threshold >= 100) "Claude: weekly limit reached (${pctWords(n.pct)})" to "Resets " + weekdayTime(n.resetsAt)
            else "Claude: ${pctWords(n.pct)} of the week used" to "Passed ${n.threshold}% · resets " + weekdayTime(n.resetsAt)
        is UsageNotice.NewWeek -> "New week: ${pctWords(n.pct)} used" to "Claude's weekly usage reset. Next reset " + weekdayTime(n.resetsAt)
        is UsageNotice.WeekReset -> "Week reset" to "Claude's weekly limit reset at " + weekdayTime(n.at)
    }
}

/** The last fetch, for the widget (and the skew to read the PC's times against the phone's clock). */
internal data class UsageSnapshot(
    val status: Status,
    val pct: Double? = null,
    val resetsAt: Double? = null,
    val at: Double? = null,
    /** PC clock − phone clock at the fetch. */
    val skew: Double = 0.0,
    val fetchedAt: Double = 0.0,
    /** The newest chat's context (by its diag's `at`). */
    val ctxUsed: Long? = null,
    val ctxTarget: Long? = null,
) {
    enum class Status { None, Ok, NoReading, Unavailable }

    companion object {
        fun of(u: CBoxUsage, phoneNow: Double): UsageSnapshot {
            val w = u.account?.sevenDay
            val ctx = u.sessions.values.filter { it.ctx != null }.maxByOrNull { it.at ?: 0.0 }?.ctx
            return UsageSnapshot(if (w?.resetsAt != null) Status.Ok else Status.NoReading, w?.pct, w?.resetsAt, u.account?.at,
                if (u.now > 0) u.now - phoneNow else 0.0, phoneNow, ctx?.used, ctx?.target)
        }
    }
}

internal object ClaudeUsageAlerts {
    private const val PREFS = "claude_usage_alerts"
    private const val CHANNEL = "claude_usage"
    private const val TAG = "claude-usage"
    private const val WORK = "claude-usage"
    private const val WORK_NOW = "claude-usage-now"
    private const val ENABLED = "enabled"

    fun prefs(context: Context): SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** the user's ⋮ switch "Weekly usage alerts" (default on). */
    fun enabled(context: Context) = prefs(context).getBoolean(ENABLED, true)

    fun setEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(ENABLED, on).apply()
        sync(context)
    }

    // ---- persistence (doubles as raw long bits: exact, and absent = null) ----

    private fun SharedPreferences.double(key: String): Double? =
        if (contains(key)) java.lang.Double.longBitsToDouble(getLong(key, 0)) else null

    private fun SharedPreferences.Editor.double(key: String, v: Double?): SharedPreferences.Editor =
        if (v == null) remove(key) else putLong(key, java.lang.Double.doubleToRawLongBits(v))

    fun loadState(p: SharedPreferences) = UsageAlertState(p.double("week"), p.getInt("fired", 0), p.double("lastAt"), p.double("resetSaid"))

    fun saveState(p: SharedPreferences, s: UsageAlertState) {
        p.edit().double("week", s.week).putInt("fired", s.fired).double("lastAt", s.lastAt).double("resetSaid", s.resetSaid).commit()
    }

    fun loadSnapshot(p: SharedPreferences): UsageSnapshot {
        val status = p.getString("snap.status", null)?.let { n -> UsageSnapshot.Status.entries.firstOrNull { it.name == n } } ?: UsageSnapshot.Status.None
        return UsageSnapshot(status, p.double("snap.pct"), p.double("snap.resetsAt"), p.double("snap.at"), p.double("snap.skew") ?: 0.0,
            p.double("snap.fetchedAt") ?: 0.0, p.double("snap.ctxUsed")?.toLong(), p.double("snap.ctxTarget")?.toLong())
    }

    fun saveSnapshot(p: SharedPreferences, s: UsageSnapshot) {
        p.edit().putString("snap.status", s.status.name).double("snap.pct", s.pct).double("snap.resetsAt", s.resetsAt).double("snap.at", s.at)
            .double("snap.skew", s.skew).double("snap.fetchedAt", s.fetchedAt).double("snap.ctxUsed", s.ctxUsed?.toDouble())
            .double("snap.ctxTarget", s.ctxTarget?.toDouble()).commit()
    }

    // ---- the check (the worker's body; tests call it with a fake fetch) ----

    /**
     * Fetches once, updates the widget's snapshot and the alert state, and returns what to post (empty when switched off).
     * A 404 (older pc-agent) = "not available", nothing posted. The PC out of reach = the last snapshot stays; only the
     * clock-based "Week reset" can still be said.
     */
    @Synchronized
    fun check(p: SharedPreferences, alertsOn: Boolean, phoneNow: Double, fetch: () -> CBoxUsage): List<UsageNotice> {
        val usage: CBoxUsage? = try {
            fetch()
        } catch (e: CancellationException) {
            throw e
        } catch (e: CBoxHttpException) {
            if (e.code == 404) {
                saveSnapshot(p, UsageSnapshot(UsageSnapshot.Status.Unavailable, fetchedAt = phoneNow))
                return emptyList()
            }
            null
        } catch (_: Exception) {
            null   // out of reach, timed out, garbled: keep the last snapshot
        }
        val old = loadSnapshot(p)
        if (old.status == UsageSnapshot.Status.Unavailable && usage == null) return emptyList()
        val snap = usage?.let { UsageSnapshot.of(it, phoneNow) }
        if (snap != null) saveSnapshot(p, snap)
        val skew = snap?.skew ?: old.skew
        val reading = usage?.account?.let { a -> val w = a.sevenDay; if (a.at != null && w?.resetsAt != null) UsageReading(a.at, w.pct, w.resetsAt) else null }
        val (next, notices) = UsageAlertLogic.step(loadState(p), reading, phoneNow + skew)
        saveState(p, next)
        return if (alertsOn) notices else emptyList()
    }

    /** The worker's whole run: fetch, post, refresh the widgets. */
    suspend fun run(context: Context) {
        val config = context.hubConfigs().first()
        val wantsAlerts = enabled(context)
        if (config.token.isBlank() || !HubAlerts.networkAllowed(context)) return
        if (!wantsAlerts && !ClaudeUsageWidget.any(context)) return
        val fetched: Result<CBoxUsage> = try {
            Result.success(withTimeout(20_000) { CBoxHttp(config).usage() })
        } catch (e: TimeoutCancellationException) {
            Result.failure(IOException("timed out", e))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        val notices = check(prefs(context), wantsAlerts && HubAlerts.allowed(context), System.currentTimeMillis() / 1000.0) {
            fetched.getOrThrow()
        }
        notices.forEach { post(context, it) }
        ClaudeUsageWidget.refresh(context)
    }

    private fun channel(context: Context): NotificationManager =
        context.getSystemService(NotificationManager::class.java).apply {
            createNotificationChannel(NotificationChannel(CHANNEL, "Claude weekly usage", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "When Claude's weekly usage passes 80, 90 and 100%, and when the week resets."
            })
        }

    /** One notification for the weekly usage: a newer one replaces it. */
    fun post(context: Context, n: UsageNotice) {
        if (!HubAlerts.allowed(context)) return
        val manager = channel(context)
        val (title, body) = UsageAlertLogic.words(n)
        val builder = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_claude_notification)
            .setContentTitle(title).setContentText(body).setAutoCancel(true).setContentIntent(OpenTab.intent(context, HubTab.Claude))
            .setCategory(NotificationCompat.CATEGORY_STATUS).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            // Its own group, with nothing else in it: Android 16 silences a loose one beside another of the app.
            .setGroup(TAG).setOnlyAlertOnce(false)
        attempt { manager.notify(TAG, 0, builder.build()) }
    }

    /**
     * The 15-minute check runs while the alerts are on or a widget is placed, and is cancelled otherwise. Needs a
     * network; a failed fetch is not retried (the next period is the retry).
     */
    fun sync(context: Context) {
        attempt {
            val wm = WorkManager.getInstance(context)
            if (enabled(context) || ClaudeUsageWidget.any(context)) {
                val work = PeriodicWorkRequestBuilder<ClaudeUsageWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
                wm.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, work)
            } else wm.cancelUniqueWork(WORK)
        }
    }

    /** A widget was just placed: one check now instead of waiting up to 15 minutes. */
    fun checkSoon(context: Context) {
        attempt {
            val work = OneTimeWorkRequestBuilder<ClaudeUsageWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NOW, ExistingWorkPolicy.KEEP, work)
        }
    }
}

class ClaudeUsageWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        attempt { ClaudeUsageAlerts.run(applicationContext) }
        return Result.success()
    }
}
