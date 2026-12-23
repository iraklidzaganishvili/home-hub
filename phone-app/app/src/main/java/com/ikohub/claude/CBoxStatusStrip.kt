package com.ikohub.claude

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

// ---- R1 1.2: the pinned status strip (what Claude is doing now, with Stop in thumb reach) ----

/**
 * Claude Code's spinner line, parsed: `✻ Running ./gradlew test… (1m 12s · ↓ 3.4k tokens · esc to interrupt)` →
 * label "Running ./gradlew test", elapsed "1m 12s", tokens "↓ 3.4k". The glyph and key hints are gone; anything else
 * in the brackets ("thinking") is kept in [extra].
 */
@Immutable
internal data class CBoxSpinner(val label: String, val elapsed: String? = null, val tokens: String? = null, val extra: List<String> = emptyList())

private val SPIN_GLYPHS = (SPINNER.joinToString("") + "*✦✧⏺●").toSet()
private val ELAPSED = Regex("""^(\d+h\s*)?(\d+m\s*)?\d+s$""")
private val KEY_HINT = Regex("""\b(esc|ctrl\+\w|shift\+\w|tab)\b.*|\binterrupt\b""", RegexOption.IGNORE_CASE)

/** Null for no spinner (PC chats send none; blank or glyph-only lines too). Never throws. */
internal fun parseSpinner(raw: String?): CBoxSpinner? {
    val line = raw?.trim()?.dropWhile { it in SPIN_GLYPHS || it.isWhitespace() }?.trim().orEmpty()
    if (line.isEmpty()) return null
    var head = line
    var elapsed: String? = null
    var tokens: String? = null
    val extra = mutableListOf<String>()
    val open = line.lastIndexOf('(')
    if (line.endsWith(")") && open > 0) {
        val items = line.substring(open + 1, line.length - 1).split('·').map(String::trim).filter(String::isNotEmpty)
        for (item in items) when {
            elapsed == null && ELAPSED.matches(item) -> elapsed = item
            tokens == null && item.contains("token", ignoreCase = true) -> tokens = item.replace(Regex("""\s*tokens?\b""", RegexOption.IGNORE_CASE), "").trim()
            KEY_HINT.containsMatchIn(item) -> {}
            else -> extra += item
        }
        head = line.substring(0, open).trim()
    }
    head = head.trimEnd('…', '.', ' ').ifEmpty { line.trimEnd('…', '.', ' ') }
    if (head.isEmpty()) return null
    return CBoxSpinner(head, elapsed, tokens, extra)
}

/** The strip's clock: "12s", "1m 12s", "1h 05m" (Claude Code's spacing). */
internal fun stripClock(seconds: Double): String {
    val s = maxOf(0.0, seconds).toLong()
    return when {
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m ${s % 60}s"
        else -> "${s / 3600}h ${String.format(java.util.Locale.ROOT, "%02d", (s % 3600) / 60)}m"
    }
}

/**
 * The strip shows while Claude is busy: starting or working (a handed-off Discord chat never). Not while it waits: the
 * card docked above the composer is then the whole story (its deny option / Esc key is the stop), and its room matters.
 */
internal fun cboxStripVisible(s: CBoxSession) = !s.isReadOnly && cboxPhase(s).let { p ->
    // R3: also while Claude is idle but sub-agents or background shells still run ("In background · 1 shell running";
    // a tap opens the Agents sheet, 12-06).
    p.busy || cboxInBackground(s) ||
        // The hooks say Claude waits but no card is docked yet (the PC's screen parse lags): "Waiting: question".
        (p == CBoxPhase.Waiting && !s.promptOpen)
}

/**
 * 1.10.1: the slim strip of an idle chat that has the status line's numbers (`Opus 5.6 · 87K left · cache 42m`):
 * the full strip shows only while Claude is busy, but context and cache matter most between turns.
 */
internal fun cboxSlimStripVisible(s: CBoxSession, diag: CBoxDiag?) =
    diag != null && !s.isReadOnly && !cboxStripVisible(s) && cboxPhase(s) == CBoxPhase.Idle

/**
 * What the strip says, worked out without Compose (tested). [items] = [meta] item by item with their tones (1.10.1:
 * "12K over" soft red, "cache cold", "week 96%" amber); [agents] is the "1 agent ›" item (its own tap: the tree).
 */
@Immutable
internal data class StripText(val label: String, val time: String?, val meta: String, val tokens: String?) {
    // Outside equals: [meta] already says the same words.
    var items: List<StripItem> = emptyList()
        private set
    var agents: String? = null
        private set

    /** This text with its styled items (set once, when it is made). */
    fun withItems(items: List<StripItem>, agents: String?) = copy().also { it.items = items; it.agents = agents }
}

/**
 * The strip's second line: model · effort, the context ("87K left" from the status line's numbers, else today's
 * "ctx 62%" from `live`), the prompt cache, the weekly % only from 90 %, then the agents. [usageNow] = the PC's clock.
 */
internal fun stripItems(s: CBoxSession, diag: CBoxDiag?, weekPct: Double?, usageNow: Double?, agentsMeta: String?): List<StripItem> =
    listOfNotNull(
        // With the numbers the line is full: the effort steps aside (the session sheet and ⋮ still say it).
        modelEffortWords(modelOf(s, diag), if (diag != null) "" else s.effort).ifEmpty { null }?.let { StripItem(it) },
        diag?.ctx?.let { StripItem(it.words, it.tone) } ?: liveContextWords(s)?.let { StripItem(it) },
        diag?.takeIf { usageNow != null }?.let { cacheItem(it, usageNow!!) },
        weekItem(weekPct),
        agentsMeta?.let { StripItem(it) },
    )

/**
 * The strip's single input point. [turnSeconds]: the phone's own clock for this turn (null = untimed); the spinner's
 * elapsed wins when it has one (it is Claude Code's). [staleFor]: seconds since the link dropped (null = live).
 * [serverNow]: the PC's clock now (local + skew), for the hook-driven `live` clocks (null = untimed).
 * R3: with a hook-driven `live` the label is the running tool / Thinking / Compacting… / Waiting: kind and the time
 * runs from that tool's (or the turn's) start; a pid-file `live` or none keeps the spinner rules. "ctx 62%" whenever
 * the PC knows it.
 */
internal fun stripText(s: CBoxSession, turnSeconds: Double?, agents: Int, staleFor: Double?, serverNow: Double? = null,
                       diag: CBoxDiag? = null, weekPct: Double? = null, usageNow: Double? = null): StripText {
    // Not twice: a chat in the background already says "In background · 2 agents running" (the strip opens the sheet).
    val idleAgents = cboxInBackground(s)
    val agentsMeta = when { idleAgents -> null; agents == 1 -> "1 agent ›"; agents > 1 -> "$agents agents ›"; else -> null }
    val items = stripItems(s, diag, weekPct, usageNow, agentsMeta)
    val meta = items.joinToString(" · ") { it.text }
    fun StripText.withItems() = withItems(items, agentsMeta)
    val stale = when {
        staleFor != null && staleFor < 10 -> "Connection lost · reconnecting"
        staleFor != null -> "Last update ${stripClock(staleFor)} ago · reconnecting"
        else -> null
    }
    val live = liveStatus(s)
    if (s.hooksLive != null && s.state != CBoxState.Starting) {
        val label = stale ?: live?.label ?: "Working"
        val time = if (stale != null) null else live?.since?.let { since -> serverNow?.let { stripClock(it - since) } }
        return StripText(label, time, meta, null).withItems()
    }
    val spin = parseSpinner(s.activity)
    val label = when {
        stale != null -> stale
        s.state == CBoxState.Starting -> "Starting Claude…"
        s.state == CBoxState.Waiting -> "Needs you"
        else -> spin?.label ?: "Working"
    }
    val time = if (staleFor != null || s.state == CBoxState.Starting) null
        else spin?.elapsed?.takeIf { s.state == CBoxState.Working } ?: turnSeconds?.let(::stripClock)
    return StripText(label, time, meta, spin?.tokens?.takeIf { staleFor == null && s.state == CBoxState.Working }).withItems()
}

/**
 * The second line as styled text: each item in its tone (dim by default), " · " between them. [withoutAgents]: the
 * agents item is drawn on its own (its own tap, never cut off).
 */
@Composable
private fun stripMeta(t: StripText, withoutAgents: Boolean = false): AnnotatedString {
    val dim = TermColors.dim
    val items = if (withoutAgents && t.agents != null && t.items.lastOrNull()?.text == t.agents) t.items.dropLast(1) else t.items
    val colors = items.map { toneColor(it.tone, dim) }
    return buildAnnotatedString {
        items.forEachIndexed { i, item ->
            if (i > 0) append(" · ")
            if (item.tone == UsageTone.Normal) append(item.text)
            else withStyle(SpanStyle(color = colors[i])) { append(item.text) }
        }
        if (items.size < t.items.size && items.isNotEmpty()) append(" · ")
    }
}

/**
 * 1.10.1: an idle chat's one-line strip (no running line, no Stop): the dim dot, `Opus · high · 87K left · cache
 * 42m`, a chevron; the whole row opens the session sheet. [now] = the PC's clock (read here: only this row ticks).
 */
@Composable
internal fun CBoxSlimStrip(s: CBoxSession, diag: CBoxDiag, account: CBoxUsageAccount?, now: () -> Double, onClick: () -> Unit) {
    val pcNow = now()
    val t = stripText(s, null, 0, null, diag = diag, weekPct = account?.weekPct(pcNow), usageNow = pcNow)
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "Chat details", onClick = onClick)
        .heightIn(min = 40.dp).padding(start = STATE_INSET, end = CBoxSpace.l, top = CBoxSpace.xs),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(TermColors.faint, CircleShape))
        Spacer(Modifier.width(STATE_GAP))
        Text(stripMeta(t), style = Term.label, color = TermColors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f))
        Text("›", style = Term.small, color = TermColors.dim)
    }
}

/**
 * The pinned strip above the composer (plan mockup 1): a dot (green and breathing while Claude works, amber while it
 * asks, grey once the link is down), the parsed spinner and the turn time, model · effort and "N agents ›" (opens
 * the tree), tokens on the right. The top line of the dock ([CBoxDock]): Stop sits under it, in Send's place. [clock] ticks
 * every second while Claude works (read here only); [offline] = the link (or this chat's machine) is down.
 */
@Composable
internal fun CBoxStatusStrip(s: CBoxSession, clock: () -> Double, turnStart: Double?, agents: Int, offline: Boolean,
                             onAgents: () -> Unit, skew: Double = 0.0,
                             diag: CBoxDiag? = null, account: CBoxUsageAccount? = null, usageNow: (() -> Double)? = null,
                             onDiag: (() -> Unit)? = null) {
    val now = clock()
    val turnSeconds = turnStart?.let { now + skew - it }
    val pcNow = usageNow?.invoke()
    val weekPct = pcNow?.let { account?.weekPct(it) }
    // When the link dropped, as the phone saw it: "Last update 40s ago".
    var offlineSince by remember(s.id) { mutableStateOf<Double?>(null) }
    LaunchedEffect(offline) { offlineSince = if (offline) offlineSince ?: now else null }
    val staleFor = offlineSince?.takeIf { offline }?.let { now - it }
    val t = stripText(s, turnSeconds, agents, staleFor ?: if (offline) 0.0 else null, serverNow = now + skew,
        diag = diag, weekPct = weekPct, usageNow = pcNow)
    // 1.10.1: with the status line's numbers the strip opens the session sheet; "1 agent ›" keeps the tree.
    val details = onDiag.takeIf { diag != null }
    val phase = cboxPhase(s)
    val background = cboxInBackground(s)
    val dot = when {
        offline -> TermColors.faint
        phase == CBoxPhase.Waiting -> Term.waiting
        phase == CBoxPhase.Idle -> TermColors.dim
        else -> Term.live
    }
    // 12-06: the Agents sheet (sub-agents and background shells) lives here, not in the top row: the running line opens
    // it whenever something runs besides Claude; with the status line's numbers the second line opens the chat details.
    val agentsTap = agents > 0 || background
    Row(Modifier.fillMaxWidth().padding(start = STATE_INSET, end = CBoxSpace.l), verticalAlignment = Alignment.CenterVertically) {
        // Claude's turn is over but agents / shells still run for it: a green ring (BackgroundDot), not the grey dot.
        if (background && !offline) BackgroundDot(8.dp) else PulseDot(dot, pulse = !offline && phase.busy, size = 8.dp)
        Spacer(Modifier.width(STATE_GAP))
        Column(Modifier.weight(1f).heightIn(min = 52.dp)
            .then(when {
                details != null && !agentsTap -> Modifier.clickable(role = Role.Button, onClickLabel = "Chat details", onClick = details)
                agentsTap && details == null -> Modifier.clickable(role = Role.Button, onClickLabel = "Show agents", onClick = onAgents)
                else -> Modifier
            })
            .padding(vertical = CBoxSpace.s), verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center) {
            Row(Modifier.then(if (agentsTap && details != null)
                Modifier.clickable(role = Role.Button, onClickLabel = "Show agents", onClick = onAgents) else Modifier),
                verticalAlignment = Alignment.CenterVertically) {
                Text(t.label, style = Term.small.copy(fontWeight = FontWeight.SemiBold),
                    color = if (offline) TermColors.dim else TermColors.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).semantics { liveRegion = LiveRegionMode.Polite })
                t.time?.let { Text("  ·  $it", style = Term.small, color = TermColors.dim, maxLines = 1, softWrap = false) }
                if (agentsTap && t.agents == null) Text("  ›", style = Term.small, color = TermColors.dim, maxLines = 1, softWrap = false)
            }
            if (t.meta.isNotEmpty() || t.tokens != null) Row(Modifier.then(if (agentsTap && details != null)
                Modifier.clickable(role = Role.Button, onClickLabel = "Chat details", onClick = details) else Modifier),
                verticalAlignment = Alignment.CenterVertically) {
                // With the numbers "1 agent ›" is its own key (the tree), the rest opens the session sheet.
                val split = details != null && t.agents != null
                Text(stripMeta(t, withoutAgents = split), style = Term.label, color = TermColors.dim,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = !split))
                if (split) Text(t.agents!!, style = Term.label, color = TermColors.dim, maxLines = 1, softWrap = false,
                    modifier = Modifier.clickable(role = Role.Button, onClickLabel = "Show agents", onClick = onAgents))
                t.tokens?.let { Text(it, style = Term.label, color = TermColors.dim, maxLines = 1, softWrap = false) }
            }
        }
    }
}

/** The state dot stands over the paperclip's centre, the state words over the message text. */
private val STATE_INSET = 24.dp
private val STATE_GAP = 22.dp
