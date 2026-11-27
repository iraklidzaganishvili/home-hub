package com.ikohub.claude

import android.content.Intent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.withLink
import com.ikohub.claude.viz.VizFence
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// ---- turns (reference app ClaudeMessageRow / CBoxDeliveryLine) ----

/**
 * One of the user's messages, reference app style: a right-aligned bubble (56 dp inset on the left), files listed above it, dimmed
 * to 60 % until Claude has it; under it, while it isn't delivered, the delivery line (Sending… / Queued + why /
 * Not sent + Retry, Edit). [session] gives the queue reason its state.
 */
@Composable
internal fun UserTurn(m: CBoxMessage, retrying: Boolean = false, onRetry: () -> Unit = {}, onEdit: (() -> Unit)? = null,
                      session: CBoxSession? = null) {
    val state = userTurnState(m, retrying, computer = session?.isComputer == true)
    Column(Modifier.fillMaxWidth()) {
        val dim = state == UserTurnState.Sending || state == UserTurnState.Failed || (m.isLocal && state != UserTurnState.Unconfirmed)
        Column(Modifier.fillMaxWidth().padding(start = 56.dp).alpha(if (dim) 0.6f else 1f),
            horizontalAlignment = Alignment.End) {
            if (m.attachments.isNotEmpty()) Box(Modifier.padding(bottom = 6.dp)) {
                CBoxAttachments(m.attachments, compact = true, horizontal = Alignment.End) {
                    Row(Modifier.background(TermColors.raised, RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        CBoxGlyph(CBoxIcon.Attach, TermColors.dim, CBoxIconSize.inline)
                        Spacer(Modifier.width(6.dp))
                        Text(it.name, style = Term.small, color = TermColors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (m.text.isNotEmpty()) {
                SelectionContainer {
                    Text(m.text, style = Term.body, color = TermColors.text,
                        modifier = Modifier.background(TermColors.raisedHigh, RoundedCornerShape(16.dp))
                            .padding(horizontal = 15.dp, vertical = 10.dp))
                }
            }
            VideoChips(m.text)
        }
        if (state != UserTurnState.Sent) DeliveryLine(m, state, retrying, session, onRetry, onEdit)
    }
}

/** reference app CBoxDeliveryLine, right-aligned under the bubble. */
@Composable
private fun DeliveryLine(m: CBoxMessage, state: UserTurnState, retrying: Boolean, session: CBoxSession?,
                         onRetry: () -> Unit, onEdit: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().padding(start = 56.dp, top = 4.dp), horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically) {
        when (state) {
            UserTurnState.Sending -> {
                Text("◷ ", style = Term.small, color = TermColors.dim)
                if (m.isLocal || retrying || !m.isPending) {
                    Text("Sending…", style = Term.small, color = TermColors.dim)
                } else {
                    Column(horizontalAlignment = Alignment.End) {
                        Text("Queued", style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = TermColors.dim)
                        Text(queueReason(m, session), style = Term.small, color = TermColors.dim, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End)
                    }
                }
            }
            UserTurnState.Failed -> {
                Text("! ", style = Term.small.copy(fontWeight = FontWeight.Bold), color = Term.waiting)
                Text(deliveryErrorText(m.error), style = Term.small, color = Term.waiting, maxLines = 2,
                    overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End, modifier = Modifier.weight(1f, fill = false))
                TextKey("Retry", enabled = !retrying, bold = true, onClick = onRetry)
                onEdit?.let { TextKey("Edit", color = TermColors.text, onClick = it) }
            }
            // 1.9.2 P2-b: a PC chat's send the PC typed but couldn't confirm: neutral, no Retry (the PC refuses a
            // second paste of it anyway, `maybe_sent`), never a second bubble.
            UserTurnState.Unconfirmed -> Text(PC_SENT_UNCONFIRMED, style = Term.small, color = TermColors.dim, maxLines = 2,
                overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End)
            UserTurnState.Sent -> {}
        }
    }
}

internal enum class UserTurnState { Sending, Sent, Failed, Unconfirmed }

/** A PC chat's message the PC typed but couldn't confirm (`failed` + `unconfirmed`): it is most likely there. */
internal const val PC_SENT_UNCONFIRMED = "Sent to the PC — check it there"

/**
 * Why a message the PC holds isn't in Claude yet (reference app CBoxQueue.reason, "GUEST" → "PC"). The session's state says it
 * first; only an idle chat explains its queue with the PC's per-message `hold` (its `send_block`).
 */
internal fun queueReason(m: CBoxMessage, s: CBoxSession?): String {
    when (s?.state) {
        CBoxState.Working, CBoxState.Starting -> return "Waiting for Claude to finish — sends when this turn ends"
        CBoxState.Waiting -> return "Claude is asking something — answer it, then this sends"
        CBoxState.Closing, CBoxState.Stopped, CBoxState.Archived -> return "This chat isn't running — queued"
        CBoxState.Idle, null -> {}
    }
    return when (m.hold) {
        null -> "Sending…"
        "draft" -> "Text is in Claude's input box on the PC — queued until it's empty"
        "screen" -> "Can't read Claude's screen on the PC — queued; check the Terminal tab"
        "unsent_above" -> "Queued on the PC (a message above it is still in Claude's input box)"
        else -> "Queued on the PC (${m.hold})"
    }
}

/**
 * Pending (or a local echo the PC hasn't confirmed) → sending; failed → not sent; else sent. In a PC chat
 * ([computer]) a failed `unconfirmed` send was typed on the PC and only its confirmation is missing → unconfirmed.
 */
internal fun userTurnState(m: CBoxMessage, retrying: Boolean = false, computer: Boolean = false): UserTurnState = when {
    retrying -> UserTurnState.Sending
    m.isFailed && computer && m.error?.trim() == "unconfirmed" -> UserTurnState.Unconfirmed
    m.isFailed -> UserTurnState.Failed
    m.isPending || (m.isLocal && m.delivery == null) -> UserTurnState.Sending
    else -> UserTurnState.Sent
}

/** Messages the user sent that Claude hasn't been given yet (queued or still sending): ending the session drops them. */
internal fun queuedCount(messages: List<CBoxMessage>): Int = messages.count { it.isUser && userTurnState(it) == UserTurnState.Sending }

/** The End-session warning about [n] queued messages; null when there are none. */
internal fun queuedWarning(n: Int): String? = when {
    n <= 0 -> null
    n == 1 -> "1 queued message hasn't reached Claude yet; it will be dropped."
    else -> "$n queued messages haven't reached Claude yet; they will be dropped."
}

/**
 * A failed message's reason (reference app CBoxErrors.delivery, "GUEST" → "PC"): a code in words, a sentence as it came.
 * the user's PC codes (`not_submitted`, `agent_restarted`, `session_stopped`, `write_failed`) get the same shape.
 */
internal fun deliveryErrorText(error: String?): String {
    val e = error?.trim().orEmpty()
    if (e.isEmpty()) return "Not sent"
    if (!Regex("^[a-z0-9_]+$").matches(e)) return e
    return when (e) {
        "backend_restarted", "agent_restarted" -> "Not sent — the PC restarted before Claude got it"
        "closed" -> "Not sent — the chat was closed"
        "claude_exited", "session_stopped" -> "Not sent — Claude exited"
        "unconfirmed" -> "Maybe not sent — the PC lost track mid-send; check Claude's terminal before retrying"
        "held" -> "Not sent — the message before it may not have gone through; check Claude's terminal, then retry"
        "not_submitted" -> "Not sent — a dialog opened before Enter; answer it, then retry (sends Enter only)"
        "write_failed" -> "Not sent — couldn't type it into Claude"
        // 1.9.2: the PC-chat send worker's codes (pc-agent computer.rs); nothing was typed on the PC.
        "tab_changed", "pane_gone" -> "Not sent — this chat's tab on the PC changed; retry in a moment"
        "screen_unclear" -> "Not sent — Claude's screen on the PC wasn't clear; check it, then retry"
        "pc_unreachable" -> "Not sent — couldn't reach the tab on the PC; retry in a moment"
        "pc_draft" -> "Not sent — Someone is typing on the PC (text in Claude's box there)"
        "box_unclear" -> "Not sent — Claude's box on the PC may hold a draft; check the PC"
        "not_recorded" -> "Not sent — the PC couldn't record the send; retry"
        else -> "Not sent — " + e.replace('_', ' ')
    }
}

/**
 * Claude's message, reference app style: full-width markdown (no gutter), typing dots while an empty reply streams, files,
 * an error box, a "Stopped" tag, and once finished a footer (Copy · Share · time · model).
 */
@Composable
internal fun AssistantTurn(m: CBoxMessage) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val streaming = m.status == CBoxMessage.Status.Streaming
        if (m.text.isBlank()) {
            if (streaming && m.attachments.isEmpty()) TypingDots()
        } else {
            // 1.9.2: separate messages of the reply (text → tool → text) a small gap apart ([messageParts]).
            val parts = remember(m.text, m.parts) { messageParts(m) }
            if (parts.size == 1) MarkdownText(m.text, final = !streaming)
            else Column(verticalArrangement = Arrangement.spacedBy(CBOX_PART_GAP)) {
                parts.forEachIndexed { i, part -> MarkdownText(part, final = !streaming || i < parts.lastIndex) }
            }
        }
        CBoxAttachments(m.attachments, compact = false) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CBoxGlyph(CBoxIcon.File, TermColors.dim, CBoxIconSize.inline)
                Spacer(Modifier.width(6.dp))
                Text(it.name, style = Term.small, color = TermColors.text)
            }
        }
        when (m.status) {
            CBoxMessage.Status.Error -> ErrorBox(m.error)
            CBoxMessage.Status.Stopped -> Text("■ Stopped", style = Term.tiny.copy(fontWeight = FontWeight.SemiBold),
                color = TermColors.dim, modifier = Modifier.background(TermColors.raised, RoundedCornerShape(50))
                    .padding(horizontal = 9.dp, vertical = 4.dp))
            else -> {}
        }
        if (!streaming) MessageFooter(m)
    }
}

@Composable
private fun ErrorBox(text: String?) {
    val shape = RoundedCornerShape(10.dp)
    Row(Modifier.fillMaxWidth().background(Term.failed.copy(alpha = 0.1f), shape).border(0.5.dp, Term.failed.copy(alpha = 0.25f), shape)
        .padding(horizontal = 12.dp, vertical = 9.dp)) {
        Text("⚠ ", style = Term.small, color = Term.failed)
        SelectionContainer { Text(text?.takeIf(String::isNotBlank) ?: "Something went wrong", style = Term.small, color = Term.failed) }
    }
}

/** `✓ Copy  Share  3:41 PM · opus` under a finished reply (reference app ClaudeMessageFooter). */
@Composable
private fun MessageFooter(m: CBoxMessage) {
    val meta = messageMeta(m)
    if (m.text.isEmpty() && meta.isEmpty()) return
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var copied by remember(m.id) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_500); copied = false } }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (m.text.isNotEmpty()) {
            TextKey(if (copied) "✓ Copied" else "Copy", color = if (copied) Term.ok else TermColors.dim) {
                clipboard.setText(AnnotatedString(m.text)); copied = true
            }
            TextKey("Share", color = TermColors.dim) {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, m.text)
                runCatching { context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }
        if (meta.isNotEmpty()) Text(meta, style = Term.tiny, color = TermColors.faint, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    }
}

/** "3:41 PM · opus": the reply's time (short, phone's locale) and model, empty parts skipped. */
internal fun messageMeta(m: CBoxMessage, format: (Double) -> String = ::shortTime): String =
    listOfNotNull(m.created.takeIf { it > 0 }?.let(format), m.model?.takeIf(String::isNotEmpty)).joinToString(" · ")

private fun shortTime(unix: Double): String =
    java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date((unix * 1000).toLong()))

/** Three dots pulsing in turn: Claude's reply has started but has no text yet. */
@Composable
private fun TypingDots() {
    val t = rememberInfiniteTransition(label = "typing")
    val phase by t.animateFloat(0f, 3f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "phase")
    Row(Modifier.semantics { contentDescription = "Claude is typing" }.padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        repeat(3) { i ->
            Box(Modifier.size(7.dp).alpha(if (phase.toInt() == i) 1f else 0.35f).background(TermColors.dim, CircleShape))
        }
    }
}

/**
 * Claude is working: its own spinner line from the pane, verbatim ("✻ Cogitating… (12s · ↓ 3.4k tokens)"), one
 * line in the accent colour after the last message (reference app CBoxActivityLine).
 */
@Composable
internal fun ActivityLine(text: String) {
    Text(text, style = Term.small, color = TermColors.accent.copy(alpha = 0.9f), maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Claude is working: $text" })
}

/** Claude's spinner line without its own glyph; null when there is nothing to add. */
internal fun spinnerText(activity: String?): String? =
    activity?.trim()?.trimStart('·', '✢', '✳', '✶', '✻', '✽', '*', ' ')?.ifBlank { null }

// ---- tree (reference app CBoxTreeView) ----

/**
 * The sub-agent tree, a small version of the kaneki skin's agent row: `● coder  grades fix · opus/m · 1m02s · 48k`,
 * children under `├`/`└`. [now] ticks every second from the screen, so every running row (parents too) advances
 * from its own start. Inline (under a turn) at most [maxChildren] per node, then "+K more", which opens the sheet.
 * [fold] (the chat, 1.8.2): finished agents fold like Claude Code's `⎿ Done` ([CBoxInline]); a tap unfolds a line
 * and taps on an unfolded finished row fold it again. The tree sheet passes fold = false (full history).
 */
@Composable
internal fun AgentTree(nodes: List<CBoxNode>, now: Double, skew: Double, maxChildren: Int = CBoxTreeLayout.INLINE_MAX,
                       focus: String? = null, fold: Boolean = false, onMore: () -> Unit) {
    if (nodes.isEmpty()) return
    var blockOpen by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf(emptySet<String>()) }
    if (fold && !blockOpen && CBoxInline.blockDone(nodes)) {
        val line = CBoxInline.blockLine(nodes)
        Text(line, style = Term.codeSmall, color = TermColors.faint, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp).heightIn(min = 28.dp)
                .clickable(role = Role.Button) { blockOpen = true }
                .semantics { contentDescription = "Agents: $line" }.padding(vertical = 4.dp))
        return
    }
    val folded = if (fold) CBoxInline.foldable(nodes) - opened else emptySet()
    Column(Modifier.fillMaxWidth().padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (row in CBoxTreeLayout.rows(nodes, maxChildren, collapsed = folded)) {
            val node = row.node
            if (node == null) {
                val more = row.kind as CBoxTreeLayout.Kind.More
                Text("${row.prefix}+${more.count} more", style = Term.codeSmall, color = TermColors.dim, maxLines = 1,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 28.dp).semantics { contentDescription = "${more.count} more agents" }
                        .clickable(role = Role.Button, onClick = onMore).padding(vertical = 4.dp))
            } else if (fold && node.id in folded) {
                DoneRow(row.prefix, node, now, skew, row.hidden) { opened = opened + node.id }
            } else {
                TreeRow(row.prefix, node, now, skew, focused = node.id == focus,
                    onClick = if (fold && node.id in opened) ({ opened = opened - node.id }) else null)
            }
        }
    }
}

/** A finished agent folded to one dim line (Claude Code `⎿ Done`): `✓ coder  fix desk scaling · Done · 2m14s · 29k`. */
@Composable
private fun DoneRow(prefix: String, node: CBoxNode, now: Double, skew: Double, hidden: Int, onOpen: () -> Unit) {
    val glyphC = if (node.state == CBoxNode.State.Failed) Term.failed else TermColors.faint
    val line = buildAnnotatedString {
        if (prefix.isNotEmpty()) append(prefix)
        withStyle(SpanStyle(color = glyphC)) { append(CBoxInline.glyph(node) + " ") }
        append(CBoxInline.doneLine(node, now, skew, hidden))
    }
    Text(line, style = Term.codeSmall, color = TermColors.faint, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onOpen)
            .semantics { contentDescription = treeRowSpeech(node, now, skew) })
}

@Composable
private fun TreeRow(prefix: String, node: CBoxNode, now: Double, skew: Double, focused: Boolean = false,
                    onClick: (() -> Unit)? = null) {
    val dot = CBoxNodeStyle.dot(node, now, skew)
    val bright = dot != CBoxNodeStyle.Dot.Dim
    val detail = CBoxNodeStyle.detail(node, now, skew)
    val faint = TermColors.faint
    val dotC = dotColor(dot)
    val typeC = if (bright) TermColors.text else TermColors.dim
    val detailC = if (bright) TermColors.dim else TermColors.faint
    val line = buildAnnotatedString {
        if (prefix.isNotEmpty()) withStyle(SpanStyle(color = faint)) { append(prefix) }
        withStyle(SpanStyle(color = dotC)) { append(CBoxNodeStyle.glyph(dot) + " ") }
        withStyle(SpanStyle(color = typeC, fontWeight = FontWeight.SemiBold)) { append(node.type) }
        if (detail.isNotEmpty()) withStyle(SpanStyle(color = detailC)) { append("  $detail") }
    }
    // Opened from a strip row: that agent's row is marked (accent rim on a lifted fill).
    val mark = if (focused) Modifier.background(TermColors.raisedHigh, RoundedCornerShape(6.dp))
        .border(1.dp, TermColors.accent.copy(alpha = 0.6f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp)
        else Modifier
    Text(line, style = Term.codeSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().then(mark).then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).semantics {
            contentDescription = treeRowSpeech(node, now, skew) + if (focused) ", selected" else ""
        })
}

/**
 * The running sub-agents above the composer (the Claude Code agents band): `● coder  fix desk scaling · opus/h ·
 * 2m14s · 29k/1M`, one row each, at most [CBoxStrip.MAX_ROWS] then "+N more". The meta stays whole on the right and the
 * task is cut instead. Draws NOTHING (no height) when no agent runs; a finished agent is gone on the next tree event.
 * A row opens the tree sheet on that agent; "+N more" opens it on the whole tree.
 */
@Composable
internal fun AgentStrip(nodes: List<CBoxNode>?, now: Double, skew: Double, onOpen: (String?) -> Unit) {
    val strip = CBoxStrip.of(nodes)
    if (!strip.visible) return
    Column(Modifier.fillMaxWidth().background(TermColors.raised).padding(horizontal = 12.dp, vertical = 2.dp)
        .semantics { contentDescription = "Running agents" }) {
        for ((prefix, node) in strip.rows) {
            val dot = dotColor(CBoxNodeStyle.dot(node, now, skew))
            Row(Modifier.fillMaxWidth().heightIn(min = 28.dp).clickable(role = Role.Button) { onOpen(node.id) }
                .semantics(mergeDescendants = true) { contentDescription = "Agent: " + CBoxStrip.line(node, now, skew) },
                verticalAlignment = Alignment.CenterVertically) {
                Text(buildAnnotatedString {
                    if (prefix.isNotEmpty()) withStyle(SpanStyle(color = TermColors.faint)) { append(prefix) }
                    withStyle(SpanStyle(color = dot)) { append("● ") }
                    withStyle(SpanStyle(color = TermColors.text, fontWeight = FontWeight.SemiBold)) { append(node.type) }
                }, style = Term.codeTiny, maxLines = 1)
                Text(if (node.label.isEmpty()) "" else "  " + node.label, style = Term.codeTiny, color = TermColors.text,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                val meta = CBoxStrip.meta(node, now, skew)
                if (meta.isNotEmpty()) Text(" · $meta", style = Term.codeTiny, color = TermColors.dim, maxLines = 1, softWrap = false)
            }
        }
        if (strip.more > 0) {
            Text("+${strip.more} more", style = Term.codeTiny, color = TermColors.dim, maxLines = 1,
                modifier = Modifier.fillMaxWidth().heightIn(min = 28.dp).clickable(role = Role.Button) { onOpen(null) }
                    .semantics { contentDescription = "${strip.more} more agents" }.padding(vertical = 6.dp))
        }
    }
}

/** A tree row for TalkBack (reference app): "claude coder, grades fix, running, 1m02s". */
internal fun treeRowSpeech(node: CBoxNode, now: Double, skew: Double): String =
    listOf(node.ai.wire + " " + node.type, node.label, if (node.isRunning) "running" else node.state.wire,
        CBoxNodeStyle.clock(node, now, skew)?.takeIf { it != "—" }.orEmpty())
        .filter(String::isNotEmpty).joinToString(", ")

/**
 * The full tree of one session (reference app CBoxTreeSheet), for the status line's "N agents ›" and "+K more": title
 * "Agents · N running" / "Agents", Done, the whole tree in a panel (no "+K more" cap) and the colour legend; or the
 * empty state. Put it in a bottom sheet; [nodes] = the tree of the tab on screen.
 */
@Composable
internal fun CBoxTreeSheet(nodes: List<CBoxNode>, now: Double, skew: Double, focus: String? = null, onDone: () -> Unit) {
    val running = nodes.count { it.isRunning }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (running > 0) "Agents · $running running" else "Agents", style = Term.strong, color = TermColors.text,
                modifier = Modifier.weight(1f).semantics { heading() })
            TextKey("Done", bold = true, onClick = onDone)
        }
        if (nodes.isEmpty()) {
            Column(Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("No agents in this chat yet", style = Term.strong, color = TermColors.text)
                Text("Sub-agents and Codex jobs show up here while they run.", style = Term.small, color = TermColors.dim,
                    textAlign = TextAlign.Center)
            }
        } else {
            Box(Modifier.fillMaxWidth().background(TermColors.raised, RoundedCornerShape(14.dp)).padding(16.dp)) {
                AgentTree(nodes, now, skew, maxChildren = Int.MAX_VALUE, focus = focus) {}
            }
            Row(Modifier.padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                LegendDot(TermColors.accent, "Claude")
                LegendDot(Term.codex, "Codex")
                LegendDot(Term.agy, "agy")
                LegendDot(TermColors.faint, "done", "◌")
            }
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String, glyph: String = "●") {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(glyph, style = Term.tiny, color = color)
        Text(label, style = Term.tiny, color = TermColors.dim)
    }
}

// ---- prompt card (reference app CBoxPromptCard) ----

/**
 * Claude is asking (permission / question / menu): `!` + heading, one full-width button per option (badge +
 * label), "Show screen" for the dialog's text and "Raw screen". A tap sends the option's id with the prompt's
 * revision; while it's in flight ([busy]) the options are off. [note]: "Prompt changed…" after a stale pick.
 * The chat shows it only for a prompt it can answer whole: anything else (no prompt, `unknown`, clipped) gets the
 * [ScreenCard] ([screenCardNeeded]). The raw screen never opens by itself (1.9.0); "Raw screen" here is the user's tap.
 * [onTerminal] null = no "Raw screen" (computer sessions); [readOnly]: options off + [READ_ONLY_CARD_NOTE].
 */
@Composable
internal fun PromptCard(prompt: CBoxPrompt, busy: Boolean, note: String? = null, onChoose: (CBoxOption) -> Unit,
                        onTerminal: (() -> Unit)?, readOnly: Boolean = false) {
    var showScreen by remember(prompt.revision) { mutableStateOf(false) }
    val shape = RoundedCornerShape(16.dp)
    val context = promptContext(prompt)
    val choosable = promptChoosable(prompt, !busy && !readOnly)
    Column(Modifier.fillMaxWidth().background(TermColors.raised, shape).border(1.dp, Term.waiting.copy(alpha = 0.35f), shape)
        .padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("!", style = Term.strong.copy(fontWeight = FontWeight.Bold), color = Term.waiting)
            Spacer(Modifier.width(8.dp))
            Text(promptHeading(prompt), style = Term.strong, color = TermColors.text, modifier = Modifier.weight(1f))
            if (busy) CircularProgressIndicator(Modifier.size(16.dp), color = TermColors.dim, strokeWidth = 2.dp)
        }
        note?.let { Text(it, style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = Term.waiting) }
        if (readOnly) Text(READ_ONLY_CARD_NOTE, style = Term.small, color = TermColors.dim)
        if (prompt.clipped) Text("Only part of this fits on the phone — the rest is on the PC.", style = Term.small,
            color = Term.waiting)
        if ((prompt.options.isEmpty() || showScreen) && context.isNotEmpty()) {
            Box(Modifier.fillMaxWidth().heightIn(max = 260.dp).background(TermColors.raisedHigh, RoundedCornerShape(8.dp))
                .verticalScroll(rememberScrollState()).padding(12.dp)) {
                SelectionContainer {
                    Text(context.joinToString("\n"), style = Term.tiny, color = TermColors.dim,
                        modifier = Modifier.horizontalScroll(rememberScrollState()))
                }
            }
        }
        prompt.options.forEach { o ->
            val badge = optionBadge(o)
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).alpha(if (choosable) 1f else 0.55f)
                .background(TermColors.raisedHigh, RoundedCornerShape(10.dp))
                .semantics(mergeDescendants = true) { contentDescription = if (badge.first().isDigit()) "$badge, ${o.label}" else o.label }
                .clickable(enabled = choosable, role = Role.Button) { onChoose(o) }
                .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(badge, style = Term.small.copy(fontWeight = FontWeight.Bold), color = TermColors.dim,
                    modifier = Modifier.widthIn(min = 18.dp))
                Spacer(Modifier.width(12.dp))
                Text(o.label, style = Term.body.copy(fontWeight = FontWeight.Medium), color = TermColors.text)
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (prompt.options.isNotEmpty() && context.isNotEmpty())
                TextKey(if (showScreen) "Hide screen" else "Show screen", color = TermColors.dim, bold = true) { showScreen = !showScreen }
            Spacer(Modifier.weight(1f))
            if (onTerminal != null) TextKey("Raw screen", color = TermColors.dim, bold = true, onClick = onTerminal)
        }
    }
}

// ---- screen card (1.9.0: every wait is a chat card, never the raw screen) ----

/** Waiting on something the option card can't answer: no prompt, a prompt without options, or a clipped one. */
internal fun screenCardNeeded(s: CBoxSession): Boolean {
    if (s.state != CBoxState.Waiting) return false
    val p = s.prompt ?: return true
    return p.options.isEmpty() || p.clipped
}

/** Rows the screen card shows: last [SCREEN_ROWS] screen lines; a clipped dialog's whole body (scrollable). */
internal fun screenCardLines(prompt: CBoxPrompt?): List<String> {
    if (prompt == null) return emptyList()
    if (prompt.clipped) return prompt.fullBody.ifEmpty { prompt.body.ifEmpty { prompt.lines } }
    return prompt.lines.ifEmpty { prompt.body }.dropLastWhile(String::isBlank).takeLast(SCREEN_ROWS)
}

internal const val SCREEN_ROWS = 20

/** A computer session whose PC tab couldn't be matched (attach `read_only`): its cards can't be answered from here. */
internal const val READ_ONLY_CARD_NOTE = "Read-only — answer this on the PC."

/** How often the screen card reloads its snapshot while it is shown. Milliseconds. */
internal const val SCREEN_REFRESH_MS = 3_000L

/** The card's line for a refused pick / key (the card reloads right after); null = not a card refusal. */
internal fun screenCardError(code: String, computer: Boolean = false): String? {
    val raw = if (computer) "" else " If it keeps failing, open Raw screen."
    return when (code) {
        "screen_unclear" -> "Claude's screen wasn't clear, so nothing was sent. Refreshed — check it and try again.$raw"
        "prompt_clipped" -> "The PC couldn't pick that from here. Refreshed — try the number keys.$raw"
        "prompt_open" -> "The PC wants a dialog answered first. Refreshed — check the screen and try again.$raw"
        else -> null
    }
}

/** The screen card's explicit way to Claude's raw screen (phone chats only; a tap, never automatic). */
internal const val RAW_SCREEN_LINK = "Raw screen"

/** Quick keys under the snapshot: label to `/keys` name (the digits 1-9 follow). */
internal val SCREEN_KEYS = listOf("Enter" to "Enter", "Esc" to "Escape", "↑" to "Up", "↓" to "Down")

/**
 * Claude waits on a screen the chat can't turn into options ([screenCardNeeded]): a monospace snapshot of its last
 * rows (a clipped dialog: all of it, scrollable), its options when it has them ([onChoose]), quick keys Enter · Esc ·
 * ↑ · ↓ · 1-9 ([onKey], the `/keys` route) and Refresh. Reloads itself every [SCREEN_REFRESH_MS] while shown.
 * [error]: the last refused pick / key ([screenCardError]). [readOnly]: keys and options off + [READ_ONLY_CARD_NOTE]
 * (Refresh still reads).
 */
@Composable
internal fun ScreenCard(prompt: CBoxPrompt?, busy: Boolean, error: String?, note: String? = null,
                        onKey: (String) -> Unit, onChoose: (CBoxOption) -> Unit, onRefresh: () -> Unit,
                        readOnly: Boolean = false, active: Boolean = true, onTerminal: (() -> Unit)? = null) {
    val enabled = !busy && !readOnly
    val refresh by rememberUpdatedState(onRefresh)
    // Only while the app is in front: a locked phone must not poll the PC (each read also keeps its PC-chat scan awake).
    LaunchedEffect(active) { if (active) while (true) { delay(SCREEN_REFRESH_MS); refresh() } }
    val shape = RoundedCornerShape(16.dp)
    val rows = screenCardLines(prompt)
    Column(Modifier.fillMaxWidth().background(TermColors.raised, shape).border(1.dp, Term.waiting.copy(alpha = 0.35f), shape)
        .padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("!", style = Term.strong.copy(fontWeight = FontWeight.Bold), color = Term.waiting)
            Spacer(Modifier.width(8.dp))
            Text(prompt?.let(::promptHeading) ?: "Claude is waiting for you", style = Term.strong, color = TermColors.text,
                modifier = Modifier.weight(1f))
            if (busy) CircularProgressIndicator(Modifier.size(16.dp), color = TermColors.dim, strokeWidth = 2.dp)
            TextKey("Refresh", color = TermColors.dim, bold = true, onClick = onRefresh)
        }
        // Phone chats only, and only on the user's tap (never opened by itself): the way out when no key gets through.
        if (onTerminal != null) TextKey(RAW_SCREEN_LINK, color = TermColors.dim, bold = true, onClick = onTerminal)
        note?.let { Text(it, style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = Term.waiting) }
        error?.let { Text(it, style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = Term.failed) }
        if (readOnly) Text(READ_ONLY_CARD_NOTE, style = Term.small, color = TermColors.dim)
        // The keys come before the snapshot so they stay in reach when the card is cut short above the composer.
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SCREEN_KEYS.forEach { (label, wire) -> ScreenKey(label, wire, enabled, onKey) }
            Spacer(Modifier.width(6.dp))
            (1..9).forEach { n -> ScreenKey("$n", "$n", enabled, onKey) }
        }
        Box(Modifier.fillMaxWidth().heightIn(max = 220.dp).background(TermColors.raisedHigh, RoundedCornerShape(8.dp))
            .verticalScroll(rememberScrollState()).padding(12.dp)) {
            if (rows.isEmpty()) Text("Nothing from Claude's screen yet — tap Refresh.", style = Term.codeTiny, color = TermColors.faint)
            else SelectionContainer {
                Text(rows.joinToString("\n"), style = Term.codeTiny, color = TermColors.text, softWrap = false,
                    modifier = Modifier.horizontalScroll(rememberScrollState()))
            }
        }
        prompt?.options.orEmpty().forEach { o ->
            val badge = optionBadge(o)
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).alpha(if (enabled) 1f else 0.55f)
                .background(TermColors.raisedHigh, RoundedCornerShape(10.dp))
                .semantics(mergeDescendants = true) { contentDescription = if (badge.first().isDigit()) "$badge, ${o.label}" else o.label }
                .clickable(enabled = enabled, role = Role.Button) { onChoose(o) }
                .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(badge, style = Term.small.copy(fontWeight = FontWeight.Bold), color = TermColors.dim,
                    modifier = Modifier.widthIn(min = 18.dp))
                Spacer(Modifier.width(12.dp))
                Text(o.label, style = Term.body.copy(fontWeight = FontWeight.Medium), color = TermColors.text)
            }
        }
    }
}

@Composable
private fun ScreenKey(label: String, wire: String, enabled: Boolean, onKey: (String) -> Unit) {
    Box(Modifier.heightIn(min = 40.dp).widthIn(min = 40.dp).alpha(if (enabled) 1f else 0.55f)
        .background(TermColors.raisedHigh, RoundedCornerShape(8.dp))
        .semantics(mergeDescendants = true) { contentDescription = "Key $wire" }
        .clickable(enabled = enabled, role = Role.Button) { onKey(wire) }
        .padding(horizontal = 12.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
        Text(label, style = Term.codeSmall.copy(fontWeight = FontWeight.Bold), color = TermColors.text)
    }
}

/** The card's heading: the dialog's own title, else by kind (reference app). */
internal fun promptHeading(prompt: CBoxPrompt): String = prompt.title.ifBlank {
    when (prompt.kind) {
        CBoxPrompt.Kind.Permission -> "Claude wants permission"
        CBoxPrompt.Kind.Question -> "Claude has a question"
        CBoxPrompt.Kind.Menu -> "Pick an option"
        CBoxPrompt.Kind.Trust -> "Trust this folder?"
        CBoxPrompt.Kind.Unknown -> "Claude is waiting for you"
    }
}

/** Badge before an option's label: its digit for numbered options, else "❯" on the one the cursor is on, else a dot (reference app). */
internal fun optionBadge(o: CBoxOption): String = when {
    o.key.length == 1 && o.key[0].isDigit() -> o.key
    o.selected -> "❯"
    else -> "·"
}

/** Options can be tapped: the card is live and shows the whole dialog. */
internal fun promptChoosable(prompt: CBoxPrompt, enabled: Boolean) = enabled && !prompt.clipped

/** What "Show screen" shows: the dialog body without its title line, else the screen's last lines (reference app: 12). */
internal fun promptContext(prompt: CBoxPrompt): List<String> {
    if (prompt.body.isNotEmpty()) {
        val body = prompt.body.toMutableList()
        if (prompt.title.isNotBlank() && body.lastOrNull()?.trim() == prompt.title.trim()) body.removeAt(body.lastIndex)
        return body.dropWhile(String::isBlank).dropLastWhile(String::isBlank)
    }
    val optionRow = Regex("""^\s*[❯>]?\s*\d+[.)]\s""")
    return prompt.lines.filterNot { prompt.options.isNotEmpty() && optionRow.containsMatchIn(it) }
        .dropWhile(String::isBlank).dropLastWhile(String::isBlank).takeLast(12)
}

/** A small text button in the terminal style. */
@Composable
internal fun TextKey(label: String, enabled: Boolean = true, color: Color = Color.Unspecified, description: String? = null,
                     bold: Boolean = false, onClick: () -> Unit) {
    // [description]: what TalkBack reads for a symbol-only key ("+" would be read as "plus").
    val a11y = if (description != null) Modifier.semantics { contentDescription = description } else Modifier
    Text(label, style = if (bold) Term.small.copy(fontWeight = FontWeight.Bold) else Term.small,
        color = if (!enabled) TermColors.faint else if (color != Color.Unspecified) color else TermColors.accent,
        modifier = Modifier.heightIn(min = 40.dp).then(a11y).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 10.dp))
}

// ---- markdown ----

/** Claude's markdown. [final] is false while the reply streams (an open visual fence is a placeholder then). */
@Composable
internal fun MarkdownText(source: String, final: Boolean = true) {
    val blocks = remember(source, final) { Markdown.parse(source, final) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (b in blocks) when (b) {
            // reference app ClaudeMarkdownView: an accent bar before headings, accent bullets / numbers, an accent quote bar.
            is MdBlock.Heading -> Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(4.dp).height(if (b.level == 1) 22.dp else if (b.level == 2) 20.dp else 17.dp)
                    .background(TermColors.accent, RoundedCornerShape(2.dp)))
                Spacer(Modifier.width(10.dp))
                Text(inline(b.text), style = Term.body.copy(fontSize = if (b.level == 1) 19.sp else if (b.level == 2) 18.sp else 16.sp,
                    lineHeight = 24.sp, fontWeight = if (b.level <= 2) FontWeight.ExtraBold else FontWeight.Bold), color = TermColors.text)
            }
            is MdBlock.Paragraph -> SelectionContainer { Text(inline(b.text), style = Term.body, color = TermColors.text) }
            is MdBlock.Item -> Row(Modifier.padding(start = (b.depth * 18 + if (b.ordinal == null) 3 else 0).dp)) {
                if (b.ordinal != null) Text("${b.ordinal}", style = Term.small.copy(fontWeight = FontWeight.Bold), color = TermColors.accent,
                    modifier = Modifier.padding(top = 1.dp))
                else Text(if (b.depth == 0) "●" else "○", style = Term.tiny.copy(fontSize = 8.sp, fontWeight = FontWeight.Bold),
                    color = TermColors.accent, modifier = Modifier.padding(top = 5.dp))
                Spacer(Modifier.width(10.dp))
                SelectionContainer { Text(inline(b.text), style = Term.body, color = TermColors.text) }
            }
            is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
                Box(Modifier.width(3.dp).fillMaxHeight().background(TermColors.accent.copy(alpha = 0.7f), RoundedCornerShape(2.dp)))
                Spacer(Modifier.width(10.dp))
                Text(inline(b.text), style = Term.body, color = TermColors.text.copy(alpha = 0.8f))
            }
            is MdBlock.Code -> Column(Modifier.fillMaxWidth().background(TermColors.raisedHigh, RoundedCornerShape(4.dp)).padding(8.dp)) {
                if (b.lang.isNotBlank()) Text(b.lang, style = Term.tiny, color = TermColors.faint)
                b.note?.let { Text("⚠ $it", style = Term.tiny, color = Term.waiting, modifier = Modifier.padding(bottom = 4.dp)) }
                SelectionContainer {
                    Text(b.text, style = Term.codeSmall, color = TermColors.text, softWrap = false,
                        modifier = Modifier.horizontalScroll(rememberScrollState()))
                }
            }
            is MdBlock.Table -> TableView(b)
            is MdBlock.Visual -> VizFence(b.lang, b.height, b.source, Modifier.fillMaxWidth())
            is MdBlock.VisualPending -> VisualPlaceholder(b)
            MdBlock.Rule -> HorizontalDivider(Modifier.padding(vertical = 4.dp), color = TermColors.rule)
        }
    }
}

/** A visual fence still being written: its reserved height, so the reply doesn't jump when it lands. */
@Composable
private fun VisualPlaceholder(b: MdBlock.VisualPending) {
    val shape = RoundedCornerShape(8.dp)
    val what = when (b.lang) { "chart" -> "Drawing chart…"; "mermaid" -> "Drawing diagram…"; else -> "Writing HTML…" }
    Box(Modifier.fillMaxWidth().height(b.height.dp).background(TermColors.raised, shape).border(0.5.dp, TermColors.rule, shape)
        .semantics { contentDescription = what }, contentAlignment = Alignment.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = TermColors.dim)
            Spacer(Modifier.width(8.dp))
            Text(what, style = Term.small, color = TermColors.dim)
        }
    }
}

@Composable
private fun TableView(t: MdBlock.Table) {
    // Column widths from the longest cell at 8 dp a character (a monospace cell's width, roomy for the app's face), capped so a phone can still scroll it; every row uses the same.
    val widths = remember(t) {
        t.header.indices.map { c -> (listOf(t.header) + t.rows).maxOf { it.getOrElse(c) { "" }.length }.coerceIn(3, 28) * 8 + 16 }
    }
    Column(Modifier.horizontalScroll(rememberScrollState()).border(1.dp, TermColors.rule, RoundedCornerShape(4.dp))) {
        (listOf(t.header) + t.rows).forEachIndexed { r, row ->
            if (r > 1) HorizontalDivider(Modifier.width(widths.sum().dp), thickness = 0.5.dp, color = TermColors.rule.copy(alpha = 0.5f))
            Row(Modifier.background(if (r == 0) TermColors.raised else Color.Transparent)) {
                row.forEachIndexed { c, cell ->
                    Text(inline(cell), style = if (r == 0) Term.small.copy(fontWeight = FontWeight.SemiBold) else Term.small,
                        color = if (r == 0) TermColors.accent else TermColors.text,
                        textAlign = when (t.align.getOrElse(c) { MdAlign.None }) {
                            MdAlign.Center -> TextAlign.Center
                            MdAlign.Right -> TextAlign.End
                            else -> TextAlign.Start
                        },
                        modifier = Modifier.width(widths[c].dp).padding(horizontal = 8.dp, vertical = 4.dp))
                }
            }
        }
    }
}

/** Opens [url] in whatever handles it (browser; the YouTube app takes `t=`). Only http(s): nothing else leaves the app. */
internal fun openLink(context: android.content.Context, url: String) {
    if (!Markdown.openable(url)) return
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url.trim())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/** A chip per video link in the user's message (contract §4): `▶ YouTube · dQw4w9WgXcQ`, tap opens it. No thumbnails. */
@Composable
private fun VideoChips(text: String) {
    val chips = remember(text) { VideoLinks.chips(text) }
    if (chips.isEmpty()) return
    val context = LocalContext.current
    Column(Modifier.padding(top = 6.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        chips.forEach { chip ->
            Text(chip.label, style = Term.tiny.copy(fontWeight = FontWeight.SemiBold), color = TermColors.accent, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { contentDescription = "Open ${chip.video.site} video ${chip.video.id}" }
                    .background(TermColors.raised, RoundedCornerShape(50)).border(0.5.dp, TermColors.rule, RoundedCornerShape(50))
                    .clickable(role = Role.Button) { openLink(context, chip.url) }
                    .padding(horizontal = 10.dp, vertical = 5.dp))
        }
    }
}

@Composable
private fun inline(text: String): AnnotatedString {
    val codeBg = TermColors.raisedHigh
    val accent = TermColors.accent
    val pillBg = accent.copy(alpha = 0.16f)
    val context = LocalContext.current
    return remember(text, codeBg, accent, context) {
        buildAnnotatedString {
            for (s in Markdown.inline(text)) {
                val url = s.link
                val pill = url?.let { VideoLinks.pill(s.text, it) }
                val style = SpanStyle(
                    fontFamily = if (s.code) Term.mono else null,
                    fontWeight = if (s.bold || pill != null) FontWeight.Bold else null,
                    fontStyle = if (s.italic) FontStyle.Italic else null,
                    background = when { pill != null -> pillBg; s.code -> codeBg; else -> Color.Unspecified },
                    color = when { s.code || url != null -> accent; else -> Color.Unspecified },
                    textDecoration = if (url != null && pill == null) TextDecoration.Underline else null,
                )
                val shown = if (pill != null) " $pill " else s.text
                if (url != null && Markdown.openable(url)) {
                    withLink(LinkAnnotation.Clickable(url, TextLinkStyles(style)) { openLink(context, url) }) { append(shown) }
                } else {
                    withStyle(style) { append(shown) }
                }
            }
        }
    }
}
