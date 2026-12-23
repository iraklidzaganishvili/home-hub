package com.ikohub.claude

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import org.json.JSONArray
import org.json.JSONObject

// ---- 1.10.1: Claude Code's status-line numbers on the phone (pc-agent `GET /api/cbox/usage`) ----
// Account-wide numbers (weekly %) live with the chats list; per-chat ones (context, cache, spend) live with the chat.
// An older pc-agent answers 404: nothing new shows, no error.

/** A rate-limit window: used % and when it resets (PC epoch seconds; null = unknown). */
@Immutable
internal data class CBoxUsageWindow(val pct: Double, val resetsAt: Double? = null)

/** The final reading of an earlier week. */
@Immutable
internal data class CBoxWeekEnd(val resetsAt: Double, val pct: Double)

/** `account`: the newest rate-limit reading across sessions, this week's history and the machine split. */
@Immutable
internal data class CBoxUsageAccount(
    val profile: String? = null,
    /** When the reading was taken (the last API response that reported it). */
    val at: Double? = null,
    val sevenDay: CBoxUsageWindow? = null,
    /** Usually absent (no 5 h window on this account): never shown empty. */
    val fiveHour: CBoxUsageWindow? = null,
    /** This week's (time, %) rows, oldest first. */
    val history: List<Pair<Double, Double>> = emptyList(),
    /** Earlier weeks' final %, newest first. */
    val prevWeeks: List<CBoxWeekEnd> = emptyList(),
    /** USD (API price) per weekly point; null = unknown. */
    val rate: Double? = null,
    /** Points per machine, biggest first. */
    val shares: List<Pair<String, Double>> = emptyList(),
    val sharesAt: Double? = null,
    val reliable: Boolean? = null,
)

/** One chat's bottom bar (`sessions[id]`): context, prompt cache, spend. Every field may be missing. */
@Immutable
internal data class CBoxDiag(
    val at: Double? = null,
    val model: String? = null,
    val profile: String? = null,
    val ctxUsed: Long? = null,
    val ctxWindow: Long? = null,
    /** The bar's scale (200K even on a 1M window), as the status line draws it. */
    val ctxTarget: Long? = null,
    val cacheLastAt: Double? = null,
    val cacheTtl: Double? = null,
    val cacheExpiresAt: Double? = null,
    val usd: Double? = null,
    val pts: Double? = null,
    val mainUsd: Double? = null,
    val agentUsd: Double? = null,
    val agentPts: Double? = null,
    val resetNow: Boolean = false,
    val resetPastUsd: Double? = null,
    val resetPastPts: Double? = null,
) {
    /** When the prompt cache goes cold (PC clock); null = unknown. */
    val cacheExpires: Double?
        get() = cacheExpiresAt ?: if (cacheLastAt != null && cacheTtl != null) cacheLastAt + cacheTtl else null

    /** The context read against the bar's target; null before the first response. */
    val ctx: CBoxCtx?
        get() = if (ctxUsed != null && ctxTarget != null && ctxTarget > 0 && ctxUsed >= 0) CBoxCtx(ctxUsed, ctxTarget, ctxWindow) else null
}

/** The whole `/api/cbox/usage` reply. [now] = the PC's clock when it answered (for the skew). */
@Immutable
internal data class CBoxUsage(val now: Double = 0.0, val account: CBoxUsageAccount? = null, val sessions: Map<String, CBoxDiag> = emptyMap())

// ---- wire ----

internal object CBoxUsageJson {
    /** Lenient: a missing, null or mistyped field is null; unknown keys are ignored. Throws only on a non-object body. */
    fun parse(raw: String): CBoxUsage {
        val j = JSONObject(raw)
        val account = j.uObj("account")?.let { runCatching { account(it) }.getOrNull() }
        val sessions = LinkedHashMap<String, CBoxDiag>()
        j.uObj("sessions")?.let { o ->
            for (k in o.keys()) o.uObj(k)?.let { d -> runCatching { diag(d) }.getOrNull()?.let { sessions[k] = it } }
        }
        return CBoxUsage(j.uNum("now") ?: 0.0, account, sessions)
    }

    private fun window(o: JSONObject?): CBoxUsageWindow? {
        val pct = o?.let { it.uNum("pct") ?: it.uNum("used_percentage") } ?: return null
        return CBoxUsageWindow(pct.coerceAtLeast(0.0), o.uNum("resets_at"))
    }

    private fun account(o: JSONObject): CBoxUsageAccount {
        val history = o.uArr("history")?.let { a ->
            (0 until a.length()).mapNotNull { i ->
                val row = a.opt(i) as? JSONArray ?: return@mapNotNull null
                val t = (row.opt(0) as? Number)?.toDouble()?.takeIf { it.isFinite() }
                val p = (row.opt(1) as? Number)?.toDouble()?.takeIf { it.isFinite() }
                if (t != null && p != null) t to p else null
            }.sortedBy { it.first }
        }.orEmpty()
        val prev = o.uArr("prev_weeks")?.let { a ->
            (0 until a.length()).mapNotNull { i ->
                val w = a.opt(i) as? JSONObject ?: return@mapNotNull null
                val r = w.uNum("resets_at"); val p = w.uNum("pct")
                if (r != null && p != null) CBoxWeekEnd(r, p) else null
            }
        }.orEmpty()
        val shares = o.uObj("shares")?.let { s ->
            s.keys().asSequence().mapNotNull { k -> s.uNum(k)?.let { k to it } }.sortedByDescending { it.second }.toList()
        }.orEmpty()
        return CBoxUsageAccount(
            profile = o.uStr("profile"), at = o.uNum("at"),
            sevenDay = window(o.uObj("seven_day")), fiveHour = window(o.uObj("five_hour")),
            history = history, prevWeeks = prev, rate = o.uNum("rate")?.takeIf { it > 0 },
            shares = shares, sharesAt = o.uNum("shares_at"), reliable = o.uBool("reliable"),
        )
    }

    private fun diag(o: JSONObject): CBoxDiag {
        val ctx = o.uObj("ctx")
        val cache = o.uObj("cache")
        val cost = o.uObj("cost")
        return CBoxDiag(
            at = o.uNum("at"), model = o.uStr("model"), profile = o.uStr("profile"),
            ctxUsed = ctx?.uNum("used")?.roundToLong(), ctxWindow = ctx?.uNum("window")?.roundToLong(),
            ctxTarget = ctx?.uNum("target")?.roundToLong(),
            cacheLastAt = cache?.uNum("last_request_at"), cacheTtl = cache?.uNum("ttl")?.takeIf { it > 0 },
            cacheExpiresAt = cache?.uNum("expires_at"),
            usd = cost?.uNum("usd"), pts = cost?.uNum("pts"), mainUsd = cost?.uNum("main_usd"),
            agentUsd = cost?.uNum("agent_usd"), agentPts = cost?.uNum("agent_pts"),
            resetNow = cost?.uBool("reset_now") == true,
            resetPastUsd = cost?.uNum("reset_past_usd"), resetPastPts = cost?.uNum("reset_past_pts"),
        )
    }

    private fun JSONObject.uRaw(key: String): Any? = if (has(key)) get(key).takeIf { it != JSONObject.NULL } else null
    private fun JSONObject.uNum(key: String): Double? = (uRaw(key) as? Number)?.toDouble()?.takeIf { it.isFinite() }
    private fun JSONObject.uStr(key: String): String? = uRaw(key) as? String
    private fun JSONObject.uBool(key: String): Boolean? = uRaw(key) as? Boolean
    private fun JSONObject.uObj(key: String): JSONObject? = uRaw(key) as? JSONObject
    private fun JSONObject.uArr(key: String): JSONArray? = uRaw(key) as? JSONArray
}

// ---- math and words (no Compose; tested) ----

internal const val WEEK_SECS = 7 * 86_400.0

/** How a number reads: plain, amber (watch it), soft red (over / cold / limit), strong red (well over). */
internal enum class UsageTone { Normal, Amber, Red, Strong }

/** The elapsed fraction of the week (0..1) at [now]; the week starts at resets_at − 7 d. */
internal fun weekElapsed(resetsAt: Double, now: Double): Double = ((now - (resetsAt - WEEK_SECS)) / WEEK_SECS).coerceIn(0.0, 1.0)

/** Red at 100 %, amber from 80 % or when more than 10 points ahead of an even pace ([pacePct]), else normal. */
internal fun weekTone(pct: Double, pacePct: Double?): UsageTone = when {
    pct >= 100 -> UsageTone.Red
    pct >= 80 || (pacePct != null && pct - pacePct > 10) -> UsageTone.Amber
    else -> UsageTone.Normal
}

/** The week this reading belongs to has reset: "New week", no % until a new reading. */
internal fun CBoxUsageAccount.isNewWeek(now: Double): Boolean = sevenDay?.resetsAt?.let { now > it } == true

/** The weekly % to show at [now]; null = no reading, or the week reset since it. */
internal fun CBoxUsageAccount.weekPct(now: Double): Double? = sevenDay?.takeIf { !isNewWeek(now) }?.pct

/** The 5 h window to show: only when present and not reset since the reading. */
internal fun CBoxUsageAccount.fiveHourNow(now: Double): CBoxUsageWindow? = fiveHour?.takeIf { w -> w.resetsAt == null || now <= w.resetsAt }

/** "88%" (whole points, like the status line). */
internal fun pctWords(p: Double): String = "${p.roundToInt()}%"

/** "2h 14m", "14m", "40s". */
internal fun durationWords(seconds: Double): String {
    val s = seconds.coerceAtLeast(0.0).toLong()
    val h = s / 3600; val m = (s % 3600) / 60
    return when { h > 0 -> "${h}h ${m}m"; m > 0 -> "${m}m"; else -> "${s}s" }
}

/** "Mon 9:00" in the phone's zone. */
internal fun weekdayTime(t: Double, zone: ZoneId = ZoneId.systemDefault()): String =
    DateTimeFormatter.ofPattern("EEE H:mm", Locale.US).format(Instant.ofEpochSecond(t.toLong()).atZone(zone))

/** "Thu Nov 26 21:00" in the phone's zone (the chart's ends). */
internal fun weekDate(t: Double, zone: ZoneId = ZoneId.systemDefault()): String =
    DateTimeFormatter.ofPattern("EEE MMM d, H:mm", Locale.US).format(Instant.ofEpochSecond(t.toLong()).atZone(zone))

/** "resets in 2h 14m" within a day, else "resets Mon 9:00". */
internal fun resetWords(resetsAt: Double, now: Double, zone: ZoneId = ZoneId.systemDefault()): String {
    val s = resetsAt - now
    return when {
        s <= 0 -> "resets now"
        s <= 86_400 -> "resets in " + durationWords(s)
        else -> "resets " + weekdayTime(resetsAt, zone)
    }
}

/** "as of 12m ago" once the reading is older than 10 minutes; null while fresh (or untimed). */
internal fun readingAgeWords(at: Double?, now: Double): String? =
    at?.takeIf { it > 0 && now - it > 600 }?.let { "as of ${sessionAge(it, now)} ago" }

/** Token counts the status line's way: "512", "87K", "1M", "1.2M". */
internal fun tokWords(n: Long): String {
    val a = kotlin.math.abs(n)
    return when {
        a < 1_000 -> "$a"
        a < 999_500 -> "${(a / 1000.0).roundToInt()}K"
        else -> String.format(Locale.ROOT, "%.1f", a / 1_000_000.0).removeSuffix(".0") + "M"
    }
}

/** Context against the bar's [target]: "87K left", or past it "12K over" and the bar wraps. */
@Immutable
internal data class CBoxCtx(val used: Long, val target: Long, val window: Long?) {
    val over: Boolean get() = used > target
    val left: Long get() = target - used
    val words: String get() = if (over) "${tokWords(used - target)} over" else "${tokWords(left)} left"
    /** Soft red when over, strong red more than 50K over. */
    val tone: UsageTone get() = when { !over -> UsageTone.Normal; used - target > 50_000 -> UsageTone.Strong; else -> UsageTone.Red }
    /** The bar's fill (0..1): used / target, and past the target the overflow wraps round. */
    val bar: Double get() = if (!over) used.toDouble() / target else ((used - target) % target).toDouble() / target
}

/** Seconds of prompt cache left at [now] (≤ 0 = cold); null = unknown. */
internal fun CBoxDiag.cacheLeft(now: Double): Double? = cacheExpires?.let { it - now }

/** "42m", "30s", "1h" (a countdown: minutes are floored). */
internal fun shortLeft(seconds: Double): String {
    val s = seconds.coerceAtLeast(0.0).toLong()
    return when {
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m"
        else -> "${s / 3600}h" + ((s % 3600) / 60).let { if (it > 0) " ${it}m" else "" }
    }
}

/** One item of the strip's second line. */
@Immutable
internal data class StripItem(val text: String, val tone: UsageTone = UsageTone.Normal)

/** The strip's cache item: "cache 42m" / "cache 30s" / "cache cold" (soft red); null = unknown. */
internal fun cacheItem(d: CBoxDiag, now: Double): StripItem? {
    val left = d.cacheLeft(now) ?: return null
    return if (left <= 0) StripItem("cache cold", UsageTone.Red) else StripItem("cache " + shortLeft(left))
}

/** The strip's weekly item: only at 90 % and up ("week 96%", amber; red from 100 %). */
internal fun weekItem(pct: Double?): StripItem? = pct?.takeIf { it >= 90 }?.let {
    StripItem("week " + pctWords(it), if (it >= 100) UsageTone.Red else UsageTone.Amber)
}

/** Weekly points (1 % of the week each): "1.3%", "<0.1%", "0%". */
internal fun pointsWords(p: Double): String = when {
    p <= 0 -> "0%"
    p < 0.05 -> "<0.1%"
    else -> String.format(Locale.ROOT, "%.1f%%", p)
}

internal fun usdWords(u: Double): String = String.format(Locale.ROOT, "$%.2f", u)

/** This chat's spend: the headline ("1.3% of the week", or "$1.31" when the rate is unknown) and the $ beside it. */
internal fun spendWords(d: CBoxDiag): Pair<String, String?>? = when {
    d.pts != null -> (pointsWords(d.pts) + " of the week") to d.usd?.let(::usdWords)
    d.usd != null -> usdWords(d.usd) to null
    else -> null
}

/** "main 1.1% · agents 0.2%" when agents spent anything; null otherwise. */
internal fun spendSplitWords(d: CBoxDiag): String? {
    val agentUsd = d.agentUsd ?: return null
    if (agentUsd <= 0) return null
    if (d.pts != null && d.agentPts != null) return "main ${pointsWords((d.pts - d.agentPts).coerceAtLeast(0.0))} · agents ${pointsWords(d.agentPts)}"
    val main = d.mainUsd ?: d.usd?.minus(agentUsd) ?: return "agents ${usdWords(agentUsd)}"
    return "main ${usdWords(main.coerceAtLeast(0.0))} · agents ${usdWords(agentUsd)}"
}

/** The reset hint (only when `reset_now`). */
internal fun resetHintWords(d: CBoxDiag): String? {
    if (!d.resetNow) return null
    val past = d.resetPastPts?.takeIf { it > 0 }?.let { "+${pointsWords(it)}" } ?: d.resetPastUsd?.takeIf { it > 0 }?.let { "+${usdWords(it)}" }
    return "A fresh chat would be cheaper now" + (past?.let { " · $it spent past that point" } ?: "")
}

/** The session sheet's context line: "113K used · 87K left of 200K" / "212K used · 12K over 200K". */
internal fun ctxDetailWords(c: CBoxCtx): String =
    "${tokWords(c.used)} used · " + if (c.over) "${tokWords(c.used - c.target)} over ${tokWords(c.target)}" else "${tokWords(c.left)} left of ${tokWords(c.target)}"

// ---- Compose ----

/** Strong red: context well past its target. */
internal val UsageStrongRed = Color(0xFFFF4A3D)

@Composable
@ReadOnlyComposable
internal fun toneColor(tone: UsageTone, normal: Color): Color = when (tone) {
    UsageTone.Normal -> normal
    UsageTone.Amber -> Term.waiting
    UsageTone.Red -> Term.failed
    UsageTone.Strong -> UsageStrongRed
}

/** A rounded bar: [fraction] filled in [color] on a well, with an optional thin [tick] (the even-pace mark). */
@Composable
internal fun UsageBar(fraction: Double, color: Color, modifier: Modifier = Modifier, tick: Double? = null, track: Color = TermColors.bg,
                      tickColor: Color = TermColors.text) {
    Canvas(modifier.height(8.dp)) {
        val r = CornerRadius(size.height / 2, size.height / 2)
        drawRoundRect(track, cornerRadius = r)
        val f = fraction.coerceIn(0.0, 1.0).toFloat()
        if (f > 0f) drawRoundRect(color, size = Size(maxOf(size.height, size.width * f), size.height), cornerRadius = r)
        tick?.let { t ->
            val x = (size.width * t.coerceIn(0.0, 1.0).toFloat()).coerceIn(1.dp.toPx(), size.width - 1.dp.toPx())
            drawLine(tickColor.copy(alpha = 0.85f), Offset(x, -3.dp.toPx()), Offset(x, size.height + 3.dp.toPx()), strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round)
        }
    }
}

/**
 * The week's limit as one quiet line above the chats: `This week 41% ▬▬▬|▬▬ resets Fri 12:35 ›`. The colour comes only when
 * it matters (amber ahead of pace, red near the end); a 5 h limit past half gets its own line. A tap opens the sheet.
 */
@Composable
internal fun CBoxUsageLine(a: CBoxUsageAccount, now: () -> Double, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val t = now()
    val pct = a.weekPct(t)
    val reset = a.sevenDay?.resetsAt
    val pace = reset?.let { weekElapsed(it, t) }
    val color = toneColor(pct?.let { weekTone(it, pace?.times(100)) } ?: UsageTone.Normal, TermColors.dim)
    Column(modifier.fillMaxWidth().clip(CBoxShape.well).clickable(role = Role.Button, onClickLabel = "Usage details", onClick = onClick)
        .heightIn(min = 44.dp).padding(horizontal = 4.dp, vertical = 6.dp), verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(USAGE_TITLE, style = Term.label, color = TermColors.dim)
            Text(if (pct != null) "  " + pctWords(pct) else if (a.isNewWeek(t)) "  just started" else "  no reading yet",
                style = Term.label.copy(fontWeight = FontWeight.SemiBold), color = if (color == TermColors.dim) TermColors.text else color, maxLines = 1,
                modifier = Modifier.semantics { if (pct != null) contentDescription = "${pctWords(pct)} of the weekly limit used" })
            Spacer(Modifier.width(12.dp))
            if (pct != null) UsageBar(pct / 100, color, Modifier.weight(1f), tick = pace, track = TermColors.raisedHigh, tickColor = TermColors.dim)
            else Spacer(Modifier.weight(1f))
            if (pct != null && reset != null) Text("  " + resetWords(reset, t), style = Term.label, color = TermColors.dim, maxLines = 1)
            Text("  ›", style = Term.label, color = TermColors.dim)
        }
        a.fiveHourNow(t)?.takeIf { it.pct >= 50 }?.let { w ->
            val c = toneColor(weekTone(w.pct, null), TermColors.dim)
            Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("5 hours", style = Term.label, color = TermColors.dim)
                Text("  " + pctWords(w.pct), style = Term.label.copy(fontWeight = FontWeight.SemiBold), color = if (c == TermColors.dim) TermColors.text else c)
                Spacer(Modifier.width(12.dp))
                UsageBar(w.pct / 100, c, Modifier.weight(1f), track = TermColors.raisedHigh)
                w.resetsAt?.let { Text("  " + resetWords(it, t), style = Term.label, color = TermColors.dim, maxLines = 1) }
            }
        }
    }
}

/**
 * The "This week" card of the usage sheet (and at the foot of the session sheet): the weekly % big, a bar with the
 * even-pace tick, when it resets, the 5 h row when the account has one, the machine split and the reading's age.
 * [now] = the PC's clock now (read here, so only this card follows the 1 s tick).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CBoxUsageCard(a: CBoxUsageAccount, now: () -> Double, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val t = now()
    val pct = a.weekPct(t)
    val reset = a.sevenDay?.resetsAt
    val pace = reset?.let { weekElapsed(it, t) }
    val tone = pct?.let { weekTone(it, pace?.times(100)) } ?: UsageTone.Normal
    val color = toneColor(tone, TermColors.accent)
    Column(modifier.fillMaxWidth().clip(CBoxShape.card).background(TermColors.raisedHigh)
        .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClickLabel = "Usage details", onClick = onClick) else Modifier)
        .padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(USAGE_TITLE, style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = TermColors.dim, modifier = Modifier.weight(1f))
            if (pct != null && reset != null) Text(resetWords(reset, t), style = Term.small, color = TermColors.dim, maxLines = 1)
            if (onClick != null) Text("  ›", style = Term.small, color = TermColors.dim)
        }
        if (pct == null) {
            // Past resets_at the old % means nothing: say so until the first reading of the new week.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (a.isNewWeek(t)) "New week" else "No reading yet", style = Term.title17, color = TermColors.text)
                Spacer(Modifier.width(10.dp))
                Text(if (a.isNewWeek(t)) "no reading yet" else "", style = Term.small, color = TermColors.dim)
            }
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            // At least the 5 h row's label + % width, so both bars start in line.
            Text(pctWords(pct), style = Term.title, color = color, maxLines = 1,
                modifier = Modifier.widthIn(min = 64.dp).semantics { contentDescription = "${pctWords(pct)} of the weekly limit used" })
            Spacer(Modifier.width(14.dp))
            UsageBar(pct / 100, color, Modifier.weight(1f), tick = pace)
        }
        a.fiveHourNow(t)?.let { w ->
            val c = toneColor(weekTone(w.pct, null), TermColors.accent)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("5h", style = Term.label, color = TermColors.dim, modifier = Modifier.width(24.dp))
                Text(pctWords(w.pct), style = Term.label, color = c, modifier = Modifier.width(40.dp))
                Spacer(Modifier.width(14.dp))
                UsageBar(w.pct / 100, c, Modifier.weight(1f))
                w.resetsAt?.let { Text("  " + resetWords(it, t), style = Term.tiny, color = TermColors.dim, maxLines = 1) }
            }
        }
        val age = readingAgeWords(a.at, t)
        // The split is the reading's week: gone with it on a new week.
        val shares = if (pct == null) emptyList() else a.shares
        if (shares.isNotEmpty() || age != null) Row(verticalAlignment = Alignment.CenterVertically) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                shares.forEach { (name, pts) -> UsageChip("$name ${String.format(Locale.ROOT, "%.1f", pts)}") }
                if (shares.isNotEmpty() && a.reliable == false) UsageChip("⚠", Term.waiting, Modifier.semantics { contentDescription = "Machine split may be off" })
            }
            age?.let { Text(it, style = Term.tiny, color = TermColors.dim, maxLines = 1, modifier = Modifier.padding(start = 8.dp)) }
        }
    }
}

internal const val USAGE_TITLE = "This week"

@Composable
private fun UsageChip(text: String, color: Color = TermColors.dim, modifier: Modifier = Modifier) {
    Box(modifier.background(TermColors.raised, CBoxShape.small).padding(horizontal = 6.dp, vertical = 2.dp)) {
        Text(text, style = Term.tiny, color = color, maxLines = 1)
    }
}

/** Tap on the card: the same numbers, this week's % over time against the even pace, and the earlier weeks. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CBoxUsageSheet(a: CBoxUsageAccount, now: () -> Double) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)
        .navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Weekly usage", style = Term.title17, color = TermColors.text)
        CBoxUsageCard(a, now)
        val reset = a.sevenDay?.resetsAt
        if (reset != null) {
            Text("This week so far", style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = TermColors.dim,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp))
            Column(Modifier.fillMaxWidth().background(TermColors.raisedHigh, CBoxShape.card).padding(horizontal = 12.dp, vertical = 12.dp)) {
                UsageChart(a, reset, now(), Modifier.fillMaxWidth().height(150.dp))
                Row(Modifier.fillMaxWidth().padding(top = 6.dp, start = 32.dp)) {
                    // Start and reset share a weekday and time: the dates tell them apart.
                    Text(weekDate(reset - WEEK_SECS), style = Term.tiny, color = TermColors.dim, modifier = Modifier.weight(1f))
                    Text("resets " + weekDate(reset), style = Term.tiny, color = TermColors.dim)
                }
            }
        }
        if (a.prevWeeks.isNotEmpty()) {
            Text("Previous weeks", style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = TermColors.dim,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                a.prevWeeks.forEach { w ->
                    Row(Modifier.background(TermColors.raisedHigh, CBoxShape.pill).padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(pctWords(w.pct), style = Term.label, color = toneColor(weekTone(w.pct, null), TermColors.text))
                        Text("  ended " + DateTimeFormatter.ofPattern("MMM d", Locale.US).format(Instant.ofEpochSecond(w.resetsAt.toLong()).atZone(ZoneId.systemDefault())),
                            style = Term.tiny, color = TermColors.dim)
                    }
                }
            }
        }
        a.rate?.let { Text("1% of the week ≈ ${usdWords(it)} at API prices", style = Term.tiny, color = TermColors.dim, modifier = Modifier.padding(start = 4.dp)) }
    }
}

/** This week's % as steps over time (one row per change), the even-pace diagonal dashed, the latest reading dotted. */
@Composable
private fun UsageChart(a: CBoxUsageAccount, resetsAt: Double, now: Double, modifier: Modifier) {
    val start = resetsAt - WEEK_SECS
    val pts = buildList {
        addAll(a.history.filter { it.first in start..resetsAt })
        val p = a.sevenDay?.pct
        val at = a.at
        if (p != null && at != null && at in start..resetsAt && (isEmpty() || at > last().first)) add(at to p)
    }
    val top = maxOf(100.0, pts.maxOfOrNull { it.second } ?: 0.0)
    val last = pts.lastOrNull()
    val color = toneColor(last?.let { weekTone(it.second, weekElapsed(resetsAt, it.first) * 100) } ?: UsageTone.Normal, TermColors.accent)
    val grid = TermColors.text.copy(alpha = 0.08f)
    val dim = TermColors.dim
    val surface = TermColors.raisedHigh
    val measurer = rememberTextMeasurer()
    val labelStyle = Term.tiny.copy(color = dim)
    Canvas(modifier.semantics { contentDescription = "This week's usage over time" + (last?.let { ", now ${pctWords(it.second)}" } ?: "") }) {
        val left = 32.dp.toPx()
        val w = size.width - left
        val h = size.height
        fun x(t: Double) = left + (((t - start) / WEEK_SECS).coerceIn(0.0, 1.0) * w).toFloat()
        fun y(p: Double) = (h - (p / top).coerceIn(0.0, 1.0) * h).toFloat()
        for (g in listOf(0.0, 50.0, 100.0)) {
            drawLine(grid, Offset(left, y(g)), Offset(size.width, y(g)), strokeWidth = 1.dp.toPx())
            val tl = measurer.measure("${g.toInt()}%", labelStyle)
            drawText(tl, topLeft = Offset(0f, (y(g) - tl.size.height / 2f).coerceIn(0f, h - tl.size.height)))
        }
        // Even pace: 0 % at the week's start to 100 % at its reset.
        drawLine(dim.copy(alpha = 0.7f), Offset(x(start), y(0.0)), Offset(x(resetsAt), y(100.0)), strokeWidth = 1.5.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())))
        // "pace" under the dashed line near its end (the line rises to the right, so under its left end is clear).
        val pace = measurer.measure("pace", labelStyle)
        val px = size.width - pace.size.width
        val lineY = y(100.0 * ((px - left) / w).coerceIn(0f, 1f))
        drawText(pace, topLeft = Offset(px, lineY + 3.dp.toPx()))
        if (pts.isNotEmpty()) {
            val path = Path()
            pts.forEachIndexed { i, (t, p) ->
                if (i == 0) path.moveTo(x(t), y(p)) else { path.lineTo(x(t), y(pts[i - 1].second)); path.lineTo(x(t), y(p)) }
            }
            // The last reading holds until now.
            val end = minOf(now, resetsAt)
            if (end > pts.last().first) path.lineTo(x(end), y(pts.last().second))
            drawPath(path, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            val dot = Offset(x(maxOf(pts.last().first, minOf(now, resetsAt))), y(pts.last().second))
            drawCircle(surface, 6.dp.toPx(), dot)
            drawCircle(color, 4.dp.toPx(), dot)
        }
    }
}

/**
 * The chat's whole bottom bar, one tap from the strip (or ⋮'s header): model · effort, context (target-scaled bar
 * that wraps past the target), the prompt cache counting down, this chat's spend in weekly points, the reset hint,
 * and the account card at the foot.
 */
@Composable
internal fun CBoxSessionSheet(title: String, modelEffort: String, d: CBoxDiag, account: CBoxUsageAccount?, now: () -> Double,
                              onAccount: (() -> Unit)? = null,
                              /** 12-22: the model in words, why it can't be changed now (null = it can), and Change. */
                              model: String = "", modelNote: String? = null, onModel: (() -> Unit)? = null) {
    val t = now()
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)
        .navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Column {
            Text(title, style = Term.title17, color = TermColors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (modelEffort.isNotEmpty()) Text(modelEffort, style = Term.small, color = TermColors.dim)
        }
        if (model.isNotEmpty() && onModel != null) SheetBlock("Model", null) {
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(model, style = Term.strong, color = TermColors.text)
                    Text(modelNote ?: "Changes this chat only", style = Term.small, color = TermColors.dim)
                }
                if (modelNote == null) TextKey("Change", color = TermColors.accent, bold = true, onClick = onModel)
            }
        }
        d.ctx?.let { c ->
            SheetBlock("Context", c.window?.let { "${tokWords(it)} window" }) {
                val col = toneColor(c.tone, TermColors.accent)
                // Past the target the whole bar is tinted and the overflow wraps round in the red.
                UsageBar(c.bar, col, Modifier.fillMaxWidth(), track = if (c.over) col.copy(alpha = 0.28f) else TermColors.bg)
                Text(ctxDetailWords(c), style = Term.small, color = if (c.over) col else TermColors.text)
            }
        }
        d.cacheExpires?.let { exp ->
            val left = exp - t
            val ttl = d.cacheTtl
            SheetBlock("Prompt cache", null) {
                val warm = left > 0
                UsageBar(if (warm && ttl != null) left / ttl else 0.0, TermColors.accent, Modifier.fillMaxWidth())
                Text(if (warm) "warm · ${shortLeft(left)} left" + (ttl?.let { " of ${shortLeft(it)}" } ?: "") else "cold",
                    style = Term.small, color = if (warm) TermColors.text else Term.failed)
            }
        }
        spendWords(d)?.let { (head, usd) ->
            SheetBlock("This chat's spend", null) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(head, style = Term.strong, color = TermColors.text)
                    usd?.let { Text("   $it", style = Term.small, color = TermColors.dim) }
                }
                spendSplitWords(d)?.let { Text(it, style = Term.small, color = TermColors.dim) }
            }
        }
        resetHintWords(d)?.let { hint ->
            Box(Modifier.fillMaxWidth().background(Term.failed.copy(alpha = 0.12f), CBoxShape.well).padding(horizontal = 12.dp, vertical = 10.dp)) {
                Text(hint, style = Term.small, color = Term.failed)
            }
        }
        account?.let { CBoxUsageCard(it, now, onClick = onAccount) }
    }
}

@Composable
private fun SheetBlock(label: String, aside: String?, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = TermColors.dim, modifier = Modifier.weight(1f))
            aside?.let { Text(it, style = Term.tiny, color = TermColors.dim) }
        }
        content()
    }
}
