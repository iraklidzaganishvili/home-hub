package com.ikohub.claude

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// ---- chat rounds (1.9.1, the user: "i cant tell when claudes last message starts and where the previos ends") ----

/**
 * The ids of the user's messages that open a new round, i.e. a user message right after Claude's reply. A run of queued
 * user messages is one round (only its first gets the boundary); the chat's very first message gets none (nothing
 * above it to tell apart), unless older messages are still unloaded above it.
 */
internal fun cboxRoundStarts(messages: List<CBoxMessage>, hasMore: Boolean = false): Set<String> = buildSet {
    var prev: CBoxMessage? = null
    for (m in messages) {
        if (m.isUser && (if (prev == null) hasMore else !prev.isUser)) add(m.id)
        prev = m
    }
}

// ---- separate messages inside one reply (1.9.2, feedback: "2 different ones there should be a gap ... a really small one") ----

/**
 * The blocks Claude's reply [m] is drawn as: its separate transcript text entries (`parts`, 1.9.2 agents) when there
 * are 2+ and they are exactly what `text` shows (joined with a blank line), else the whole text as one block. A
 * stale or mismatching `parts` (or an older agent) can never drop or repeat text: it falls back to `text`.
 */
internal fun messageParts(m: CBoxMessage): List<String> {
    if (m.isUser || m.parts.size < 2 || m.parts.joinToString("\n\n") != m.text) return listOf(m.text)
    return m.parts.filter(String::isNotBlank).takeIf { it.size >= 2 } ?: listOf(m.text)
}

/**
 * Space between two separate messages of one reply: [MarkdownText]'s own 6 dp between blocks + 8 dp, so the break
 * reads as a new message, not a new paragraph. No rule, no label (the round boundary stays the big break).
 */
internal val CBOX_PART_GAP = 14.dp

/**
 * The phone's calendar day as the round labels see it: today's date, the zone and the 12/24-hour setting. Changes only
 * on resume, at local midnight, or when the zone / clock / format changes, so the labels don't redraw on every tick.
 */
@Immutable
internal data class CBoxDay(val today: LocalDate, val zone: ZoneId, val is24Hour: Boolean, val locale: Locale = Locale.getDefault()) {
    companion object {
        fun of(nowMillis: Long, zone: ZoneId, is24Hour: Boolean, locale: Locale = Locale.getDefault()) =
            CBoxDay(Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate(), zone, is24Hour, locale)
    }
}

/** Milliseconds from [nowMillis] to the next local midnight in [zone] (DST days included), at least 1. */
internal fun millisToNextMidnight(nowMillis: Long, zone: ZoneId): Long {
    val next = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    return (next - nowMillis).coerceAtLeast(1)
}

/** Latest plausible message time (year 2200): anything past it, non-finite or ≤ 0 has no label. */
private const val MAX_ROUND_TIME = 7_258_118_400.0

/**
 * The time above a round, in [day]'s zone: "10:19" today, "Yesterday 22:40", "Nov 21 22:40" this year,
 * "Nov 21, 2025 22:40" before (12-hour phones: "10:19 AM"). Null when the message has no usable time (the boundary is
 * then spacing + rule only).
 */
internal fun roundTimeLabel(created: Double, day: CBoxDay): String? {
    if (!created.isFinite() || created <= 0 || created > MAX_ROUND_TIME) return null
    val at = Instant.ofEpochMilli((created * 1000).toLong()).atZone(day.zone)
    val date = at.toLocalDate()
    val t = DateTimeFormatter.ofPattern(if (day.is24Hour) "HH:mm" else "h:mm a", day.locale).format(at)
    return when {
        date == day.today -> t
        date == day.today.minusDays(1) -> "Yesterday $t"
        date.year == day.today.year -> DateTimeFormatter.ofPattern("MMM d", day.locale).format(date) + " " + t
        else -> DateTimeFormatter.ofPattern("MMM d, yyyy", day.locale).format(date) + " " + t
    }
}

/**
 * [CBoxDay] kept current: re-read on every resume, at local midnight, and on a zone / clock / date change broadcast.
 * [clock], [zone] and [is24Hour] are seams for tests.
 */
@Composable
internal fun rememberCBoxDay(
    clock: () -> Long = System::currentTimeMillis,
    zone: () -> ZoneId = ZoneId::systemDefault,
    is24Hour: (Context) -> Boolean = android.text.format.DateFormat::is24HourFormat,
): CBoxDay {
    val context = LocalContext.current
    val read by rememberUpdatedState { CBoxDay.of(clock(), zone(), is24Hour(context)) }
    var day by remember { mutableStateOf(read()) }
    val refresh = { read().let { if (it != day) day = it } }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }
    LaunchedEffect(day) {
        // A second past midnight, then again (the key changes, so this restarts on the new day).
        while (true) { delay(millisToNextMidnight(clock(), day.zone) + 1_000); refresh() }
    }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = refresh() }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIMEZONE_CHANGED); addAction(Intent.ACTION_TIME_CHANGED); addAction(Intent.ACTION_DATE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    return day
}

/** Above a round's first message: extra room, a thin rule and the round's time in the middle (theme rule / faint). */
@Composable
internal fun RoundBoundary(created: Double, day: CBoxDay) {
    val label = remember(created, day) { roundTimeLabel(created, day) }
    Row(Modifier.fillMaxWidth().padding(top = CBoxSpace.s, bottom = CBoxSpace.m).testTag(CBOX_ROUND_BOUNDARY),
        verticalAlignment = Alignment.CenterVertically) {
        HorizontalDivider(Modifier.weight(1f), color = TermColors.rule)
        if (label != null) {
            Text(label, style = Term.label, color = TermColors.dim, maxLines = 1, modifier = Modifier.padding(horizontal = 10.dp))
            HorizontalDivider(Modifier.weight(1f), color = TermColors.rule)
        }
    }
}

internal const val CBOX_ROUND_BOUNDARY = "cbox-round-boundary"
