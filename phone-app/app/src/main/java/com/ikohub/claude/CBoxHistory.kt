package com.ikohub.claude

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToLong

// ---- History sheet: reference app v0.10.1 CBoxHistoryView, in the user's colours and font ----

/**
 * "2 hours ago" for [then] seen at [now] (both epoch seconds), like Apple's named relative format: "now", "1 minute
 * ago", "yesterday", "last week", "3 months ago". Empty when there is no time.
 */
internal fun historyWhen(then: Double, now: Double): String {
    if (then <= 0) return ""
    val s = (now - then).coerceAtLeast(0.0)
    fun ago(n: Long, unit: String) = "$n $unit${if (n == 1L) "" else "s"} ago"
    val minutes = (s / 60).toLong()
    val hours = (s / 3600).toLong()
    val days = (s / 86_400).toLong()
    return when {
        s < 1 -> "now"
        s < 60 -> ago(s.toLong(), "second")
        minutes < 60 -> ago(minutes, "minute")
        hours < 24 -> ago(hours, "hour")
        days == 1L -> "yesterday"
        days < 7 -> ago(days, "day")
        days < 30 -> (days / 7).let { if (it == 1L) "last week" else ago(it, "week") }
        days < 365 -> (s / (30.44 * 86_400)).roundToLong().coerceIn(1, 11).let { if (it == 1L) "last month" else ago(it, "month") }
        else -> (days / 365).let { if (it == 1L) "last year" else ago(it, "year") }
    }
}

/** "archived" or "stopped": why a session is in History. */
internal fun historyWord(s: CBoxSession) = if (s.isArchived) "archived" else "stopped"

/** A row's second line: "~\proj · archived · 2 hours ago" (empty parts skipped). */
internal fun historyMeta(s: CBoxSession, now: Double): String =
    listOf(shortCwd(s.cwd), historyWord(s), historyWhen(s.lastMessageAt, now)).filter(String::isNotEmpty).joinToString(" · ")

/** One row read as a whole by TalkBack: "fix grades, ~\proj, archived, 2 hours ago" (reference app `CBoxSpeech.historyRow`). */
internal fun historySpeech(s: CBoxSession, now: Double): String =
    listOf(s.displayTitle, shortCwd(s.cwd), historyWord(s), historyWhen(s.lastMessageAt, now)).filter(String::isNotEmpty).joinToString(", ")

/**
 * ⋯ History: archived and stopped chats, newest first. Tap reopens one as a tab ([onOpen]: unarchive if needed, then
 * select; the call site closes the sheet). [load] fetches the archived list when the sheet opens ("Loading history…"
 * until it returns); [onDone] adds the reference app's "Done" in the header.
 */
@Composable
internal fun HistorySheet(history: List<CBoxSession>, load: (suspend () -> Unit)? = null, onDone: (() -> Unit)? = null,
                          skew: Double = 0.0, onOpen: (CBoxSession) -> Unit) {
    var loading by remember { mutableStateOf(load != null) }
    LaunchedEffect(Unit) {
        try { load?.invoke() } finally { loading = false }
    }
    // The rows' times are the PC's clock: read "now" on it too (phone clock + the store's skew).
    val now = remember(history, skew) { System.currentTimeMillis() / 1000.0 + skew }
    Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
        SheetHeader("History", trailing = onDone?.let { "Done" to it })
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp).padding(top = 6.dp, bottom = 24.dp)) {
            when {
                history.isEmpty() && loading -> StatePanel {
                    CircularProgressIndicator(Modifier.size(20.dp), color = TermColors.dim, strokeWidth = 2.dp)
                    Text("Loading history…", style = Term.body, color = TermColors.dim)
                }
                history.isEmpty() -> StatePanel {
                    HistoryClock(TermColors.faint, Modifier.size(24.dp))
                    Text("No old chats", style = Term.body.copy(fontWeight = FontWeight.Medium), color = TermColors.text)
                    Text("Stopped and archived Claude chats show up here.", style = Term.body, color = TermColors.dim,
                        textAlign = TextAlign.Center)
                }
                // 12-03: the group clips its rows (their press highlight was square at the rounded corners); the rows
                // carry the side padding, so the highlight spans the card.
                else -> Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(TermColors.raisedHigh)) {
                    history.forEachIndexed { i, s ->
                        if (i > 0) Box(Modifier.padding(horizontal = 16.dp).fillMaxWidth().height(1.dp).background(TermColors.text.copy(alpha = 0.07f)))
                        HistoryRow(s, now) { onOpen(s) }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryRow(s: CBoxSession, now: Double, onClick: () -> Unit) {
    val speech = historySpeech(s, now)
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
        .semantics(mergeDescendants = true) { contentDescription = speech }
        .clickable(onClickLabel = "Opens it as a tab", role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(s.state.glyph, style = Term.small.copy(fontWeight = FontWeight.Bold), color = stateColor(s.state))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(s.displayTitle, style = Term.body.copy(fontWeight = FontWeight.Medium), color = TermColors.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(historyMeta(s, now), style = Term.small, color = TermColors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        UturnLeft(TermColors.faint, Modifier.size(12.dp))
    }
}

/** reference app `StateView` in a panel: centred column, 10 dp apart. */
@Composable
private fun StatePanel(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().background(TermColors.raisedHigh, RoundedCornerShape(18.dp)).padding(16.dp)
        .padding(vertical = 20.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
}

/** SF Symbol `arrow.uturn.left`: a hook bending back to an arrowhead on the left. Decorative. */
@Composable
private fun UturnLeft(tint: Color, modifier: Modifier) = Canvas(modifier) {
    val w = size.width; val h = size.height; val sw = w * 0.14f
    val stroke = Stroke(sw, cap = StrokeCap.Round)
    // Upper bar from the arrowhead to the bend, the bend, and the tail back to the left.
    drawLine(tint, Offset(w * 0.15f, h * 0.35f), Offset(w * 0.6f, h * 0.35f), sw, StrokeCap.Round)
    drawArc(tint, -90f, 180f, false, Offset(w * 0.4f, h * 0.35f), Size(w * 0.45f, h * 0.45f), style = stroke)
    drawLine(tint, Offset(w * 0.62f, h * 0.8f), Offset(w * 0.4f, h * 0.8f), sw, StrokeCap.Round)
    drawLine(tint, Offset(w * 0.15f, h * 0.35f), Offset(w * 0.35f, h * 0.15f), sw, StrokeCap.Round)
    drawLine(tint, Offset(w * 0.15f, h * 0.35f), Offset(w * 0.35f, h * 0.55f), sw, StrokeCap.Round)
}

/** SF Symbol `clock.arrow.circlepath` (simplified): an open circle with a clock's hands. Decorative. */
@Composable
private fun HistoryClock(tint: Color, modifier: Modifier) = Canvas(modifier) {
    val w = size.width; val sw = w * 0.08f
    val stroke = Stroke(sw, cap = StrokeCap.Round)
    drawArc(tint, 200f, 300f, false, Offset(w * 0.1f, w * 0.1f), Size(w * 0.8f, w * 0.8f), style = stroke)
    drawLine(tint, Offset(w * 0.12f, w * 0.28f), Offset(w * 0.12f, w * 0.44f), sw, StrokeCap.Round)
    drawLine(tint, Offset(w * 0.5f, w * 0.5f), Offset(w * 0.5f, w * 0.28f), sw, StrokeCap.Round)
    drawLine(tint, Offset(w * 0.5f, w * 0.5f), Offset(w * 0.66f, w * 0.6f), sw, StrokeCap.Round)
}
