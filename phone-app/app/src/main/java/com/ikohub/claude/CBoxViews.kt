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
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.wrapContentHeight
import com.ikohub.ui.kit.Glyph
import com.ikohub.ui.kit.Glyphs
import com.ikohub.ui.kit.HubTile
import com.ikohub.ui.kit.HubTone
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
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
    TurnCounts.count(m.id)
    val state = userTurnState(m, retrying, computer = session?.isComputer == true)
    Column(Modifier.fillMaxWidth()) {
        val dim = state == UserTurnState.Sending || state == UserTurnState.Failed || (m.isLocal && state != UserTurnState.Unconfirmed)
        Column(Modifier.fillMaxWidth().padding(start = 56.dp).alpha(if (dim) 0.6f else 1f),
            horizontalAlignment = Alignment.End) {
            if (m.attachments.isNotEmpty()) Box(Modifier.padding(bottom = 6.dp)) {
                CBoxAttachments(m.attachments, compact = true, horizontal = Alignment.End) {
                    Row(Modifier.background(TermColors.raised, CBoxShape.well)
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
                        modifier = Modifier.background(TermColors.raisedHigh, CBoxShape.card)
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
            // R1 1.5: the reason wraps whole under the bubble (it was cut at 2 lines), the keys under it.
            UserTurnState.Failed -> Column(horizontalAlignment = Alignment.End) {
                Text(deliveryErrorText(m.error), style = Term.small, color = Term.waiting, textAlign = TextAlign.End)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextKey("Retry", enabled = !retrying, bold = true, onClick = onRetry)
                    onEdit?.let { TextKey("Edit", color = TermColors.text, onClick = it) }
                }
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
        // 1.17.0: pc-arch's post refusals (Linux pc-agent).
        "stopped_on_pc" -> "Not sent — Claude on the PC holds phone messages after a Stop; type something there first"
        "pc_command" -> "Not sent — slash and ! commands go only from the PC's keyboard"
        "inbox_unavailable" -> "Not sent — this chat on the PC can't take phone messages; restart it in tmux"
        else -> "Not sent — " + e.replace('_', ' ')
    }
}

/**
 * Claude's message, reference app style: full-width markdown (no gutter), typing dots while an empty reply streams, files,
 * an error box, a "Stopped" tag, and once finished a footer (Copy · Share · time · model).
 */
@Composable
internal fun AssistantTurn(m: CBoxMessage, state: CBoxState? = null, latest: Boolean = true) {
    TurnCounts.count(m.id)
    val streaming = m.status == CBoxMessage.Status.Streaming
    // R1 1.1: the reply's tool rows ([state] = the chat's, so the last row of a streaming reply reads running / waiting).
    val blocks = m.blocks.isNotEmpty()
    val tools = remember(m.activity, streaming, state, blocks) { if (blocks) emptyList() else CBoxToolRows.rows(m.activity, streaming, state) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(CBoxSpace.s)) {
        // R2: a pc-transcript agent's ordered blocks (text and tool rows in run order); an older agent's flat text +
        // activity below, exactly as R1 drew it.
        if (blocks) BlockTurnBody(m, state)
        else if (m.text.isBlank()) {
            if (streaming && m.attachments.isEmpty() && tools.isEmpty()) TypingDots()
        } else {
            // 1.9.2: separate messages of the reply (text → tool → text) a small gap apart ([messageParts]).
            val parts = remember(m.text, m.parts) { messageParts(m) }
            if (parts.size == 1) MarkdownText(m.text, final = !streaming)
            else Column(verticalArrangement = Arrangement.spacedBy(CBOX_PART_GAP)) {
                parts.forEachIndexed { i, part -> MarkdownText(part, final = !streaming || i < parts.lastIndex) }
            }
        }
        // One block after the text: the wire has no order between text parts and tools yet (plan 3.1).
        ToolRows(tools, live = streaming, key = "tools:" + m.id)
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
        if (!streaming) MessageFooter(m, keys = latest)
    }
}

/** R1 1.5: Claude's API error in words ("Claude's servers are overloaded (529)."), the raw JSON behind Details. */
@Composable
private fun ErrorBox(text: String?) {
    var open by remember(text) { mutableStateOf(false) }
    val (words, raw) = remember(text) { apiErrorWords(text) }
    Column(Modifier.fillMaxWidth().background(Term.failed.copy(alpha = 0.1f), CBoxShape.well)
        .border(0.5.dp, Term.failed.copy(alpha = 0.25f), CBoxShape.well).padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(words, style = Term.small, color = Term.failed, modifier = Modifier.weight(1f).padding(vertical = 6.dp))
            if (raw != null) TextKey(if (open) "Hide" else "Details", color = TermColors.dim) { open = !open }
        }
        if (open && raw != null) SelectionContainer {
            Text(raw, style = Term.codeTiny, color = TermColors.dim, modifier = Modifier.padding(end = 8.dp, bottom = 6.dp))
        }
    }
}

/**
 * An assistant error in words + the raw text when the words hide something (else null): `API Error: 529 {…overloaded…}`
 * → "Claude's servers are overloaded (529). Try again in a minute."; another `API Error: 500 …` → "Claude's API
 * returned an error (500)."; plain sentences stay as they are.
 */
internal fun apiErrorWords(text: String?): Pair<String, String?> {
    val t = text?.trim().orEmpty()
    if (t.isEmpty()) return "Something went wrong" to null
    val code = Regex("""API Error:?\s*(\d{3})""", RegexOption.IGNORE_CASE).find(t)?.groupValues?.get(1)
    return when {
        code == "529" || t.contains("overloaded", ignoreCase = true) ->
            "Claude's servers are overloaded" + (code?.let { " ($it)" } ?: "") + ". Try again in a minute." to t
        code == "429" || t.contains("rate_limit", ignoreCase = true) -> "Claude's rate limit was hit" + (code?.let { " ($it)" } ?: "") + "." to t
        code != null -> "Claude's API returned an error ($code)." to t
        t.contains('{') -> "Claude's API returned an error." to t
        else -> t to null
    }
}

/**
 * `✓ Copy  Share  3:41 PM · opus` under a finished reply (reference app ClaudeMessageFooter). 12-03: the Copy and Share keys
 * only under the latest reply ([keys]); an older one keeps its one meta line (two 48 dp keys under every reply doubled
 * the scroll of a long chat), and a tap or long-press on that line offers Copy reply / Share reply.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun MessageFooter(m: CBoxMessage, keys: Boolean = true) {
    val meta = messageMeta(m)
    if (m.text.isEmpty() && meta.isEmpty()) return
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var copied by remember(m.id) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_500); copied = false } }
    fun copy() { clipboard.setText(AnnotatedString(m.text)); copied = true }
    fun share() {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, m.text)
        runCatching { context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
    if (!keys && m.text.isNotEmpty()) {
        var menu by remember(m.id) { mutableStateOf(false) }
        Box {
            Row(Modifier.fillMaxWidth().heightIn(min = 32.dp).clip(CBoxShape.well)
                .combinedClickable(onClickLabel = "Copy or share", onLongClickLabel = "Copy or share",
                    onLongClick = { menu = true }) { menu = true }, verticalAlignment = Alignment.CenterVertically) {
                Text(meta, style = Term.label, color = if (copied) Term.ok else TermColors.dim, maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis, modifier = Modifier.weight(1f))
                if (copied) Text("Copied", style = Term.label, color = Term.ok)
            }
            androidx.compose.material3.DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = TermColors.raised) {
                androidx.compose.material3.DropdownMenuItem(text = { Text(COPY_REPLY, style = Term.body, color = TermColors.text) },
                    onClick = { menu = false; copy() }, modifier = Modifier.heightIn(min = 48.dp))
                androidx.compose.material3.DropdownMenuItem(text = { Text(SHARE_REPLY, style = Term.body, color = TermColors.text) },
                    onClick = { menu = false; share() }, modifier = Modifier.heightIn(min = 48.dp))
            }
        }
        return
    }
    // R2 2.2 (plan mockup 2): `Worked for 2m 05s · 10:48 · opus` in Label dim on the left (it was 11 sp faint, too weak
    // for what it says), Copy and Share as 48 dp icon keys on the right.
    // 32 dp tall so the meta line sits as close to the reply as the steps line does; the keys keep their 48 dp to touch.
    Row(Modifier.fillMaxWidth().height(32.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(meta, style = Term.label, color = TermColors.dim, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
            modifier = Modifier.weight(1f))
        if (m.text.isNotEmpty()) Row(Modifier.wrapContentHeight(unbounded = true)) {
            IconKey(if (copied) CBoxIcon.Check else CBoxIcon.Copy, if (copied) "Copied" else COPY_REPLY,
                if (copied) Term.ok else TermColors.dim) { copy() }
            IconKey(CBoxIcon.Share, SHARE_REPLY, TermColors.dim) { share() }
        }
    }
}

internal const val COPY_REPLY = "Copy reply"
internal const val SHARE_REPLY = "Share reply"

/** A bare icon key, 48 dp to touch, labelled for TalkBack. */
@Composable
internal fun IconKey(icon: CBoxIcon, description: String, tint: Color, onClick: () -> Unit) {
    Box(Modifier.size(CBoxSpace.touch).semantics { contentDescription = description }
        .clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        CBoxGlyph(icon, tint, CBoxIconSize.key)
    }
}

/** "Worked for 2m 05s · 3:41 PM · opus": the turn's length (R2), the reply's time (short, phone's locale) and model, empty parts skipped. */
internal fun messageMeta(m: CBoxMessage, format: (Double) -> String = ::shortTime): String =
    listOfNotNull(m.workedSecs?.let(CBoxBlocks::workedText), m.created.takeIf { it > 0 }?.let(format),
        m.model?.takeIf(String::isNotEmpty)).joinToString(" · ")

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
                       focus: String? = null, fold: Boolean = false, wrap: Boolean = false, onMore: () -> Unit) {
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
                TreeRow(row.prefix, node, now, skew, focused = node.id == focus, wrap = wrap,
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
                    onClick: (() -> Unit)? = null, wrap: Boolean = false) {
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
        // Name, then what it does, then the numbers: three weights, so the eye finds the task.
        val task = node.label.takeIf { it.isNotEmpty() && detail.startsWith(it) }.orEmpty()
        if (task.isNotEmpty()) withStyle(SpanStyle(color = if (bright) TermColors.text else TermColors.dim)) { append("  $task") }
        val rest = detail.removePrefix(task)
        if (rest.isNotEmpty()) withStyle(SpanStyle(color = detailC)) { append(if (task.isEmpty()) "  $rest" else rest) }
    }
    // Opened from a strip row: that agent's row is marked (an accent wash).
    val mark = if (focused) Modifier.background(TermColors.accent.copy(alpha = 0.18f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp)
        else Modifier
    Text(line, style = Term.codeSmall, maxLines = if (wrap) 2 else 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().then(mark).then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).semantics {
            contentDescription = treeRowSpeech(node, now, skew) + if (focused) ", selected" else ""
        })
}

/*
 * R1 1.2: the guest's agents band above the composer (one row per running agent) folded into the status strip's
 * "N agents ›" ([CBoxStatusStrip]); [CBoxStrip] stays for its rules.
 *
 * The running sub-agents above the composer (feedback's Claude Code agents band): `● coder  fix desk scaling · opus/h ·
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
 * empty state. Put it in a bottom sheet; [nodes] = the tree of the tab on screen. 12-06: the status strip opens it (the
 * top row's Agents key is gone) and it also lists the chat's background shells / monitors ([tasks], live engine).
 */
@Composable
internal fun CBoxTreeSheet(nodes: List<CBoxNode>, now: Double, skew: Double, focus: String? = null,
                           tasks: List<CBoxLive.Agent> = emptyList(), tasksRunning: Int = 0, onDone: () -> Unit) {
    val running = nodes.count { it.isRunning }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(CBoxSpace.m)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (running > 0) "Agents · $running running" else "Agents", style = Term.strong, color = TermColors.text,
                modifier = Modifier.weight(1f).semantics { heading() })
            TextKey("Done", bold = true, onClick = onDone)
        }
        if (tasks.isNotEmpty() || tasksRunning > 0) {
            Text("Background", style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = TermColors.dim,
                modifier = Modifier.padding(start = 4.dp).semantics { heading() })
            Column(Modifier.fillMaxWidth().background(TermColors.raisedHigh, CBoxShape.well).padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                tasks.forEach { t ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PulseDot(Term.live, pulse = true, size = 8.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(taskNoun(t.type).replaceFirstChar { it.uppercaseChar() }, style = Term.small, color = TermColors.text,
                            modifier = Modifier.weight(1f))
                        t.startedAt?.let { Text(stripClock(now + skew - it), style = Term.codeTiny, color = TermColors.dim) }
                    }
                }
                val more = tasksRunning - tasks.size
                if (more > 0) Text("+$more more", style = Term.codeTiny, color = TermColors.dim)
            }
        }
        // Only background shells: their list above is the whole story (no "No agents yet").
        val onlyTasks = nodes.isEmpty() && (tasks.isNotEmpty() || tasksRunning > 0)
        if (onlyTasks) Unit
        else if (nodes.isEmpty()) {
            Column(Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("No agents in this chat yet", style = Term.strong, color = TermColors.text)
                Text("Sub-agents and Codex jobs show up here while they run.", style = Term.small, color = TermColors.dim,
                    textAlign = TextAlign.Center)
            }
        } else {
            Box(Modifier.fillMaxWidth().background(TermColors.raisedHigh, CBoxShape.well).padding(horizontal = 12.dp, vertical = 10.dp)) {
                AgentTree(nodes, now, skew, maxChildren = Int.MAX_VALUE, focus = focus, wrap = true) {}
            }
            // R2 2.5: the colour key only when the dots can mean different things (more than one kind of agent).
            if (nodes.map { it.ai }.distinct().size > 1) Row(Modifier.padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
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
 * Claude is asking (permission / question / menu), R1 1.3: what is asked is on the card without a tap. The dialog's
 * body (the command, the file and its diff) sits in a mono well that wraps and scrolls on its own; Claude Code's
 * "Do you want to…?" under it; then the options, always visible (the well gives way, never "No"). Labels are Claude
 * Code's own minus key hints and with the home folder as ~ ([optionLabel]); the first (Yes) is filled, the deny option
 * outlined. A question gets a neutral "?" header, its free-text option a quiet outlined row. "Terminal ›" opens the
 * raw screen (the user's tap only). A tap sends the option's id with the prompt's revision; while it's in flight ([busy])
 * the options are off. [note]: "Prompt changed…" after a stale pick. [onTerminal] null = no Terminal link (computer
 * sessions); [readOnly]: options off + [READ_ONLY_CARD_NOTE]. [modifier] carries the height the chat leaves it.
 */
@Composable
internal fun PromptCard(prompt: CBoxPrompt, busy: Boolean, note: String? = null, onChoose: (CBoxOption) -> Unit,
                        onTerminal: (() -> Unit)?, readOnly: Boolean = false, modifier: Modifier = Modifier) {
    val context = remember(prompt) { promptContext(prompt) }
    val question = context.lastOrNull { ASKS.containsMatchIn(it.trim()) }?.trim()
    val well = remember(context) { promptWellLines(prompt, context) }
    val choosable = promptChoosable(prompt, !busy && !readOnly)
    val asking = prompt.kind == CBoxPrompt.Kind.Question || prompt.kind == CBoxPrompt.Kind.Menu
    Column(modifier.fillMaxWidth().background(TermColors.raised, CBoxShape.card)
        .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HubTile(promptGlyph(prompt), HubTone.Warn, 32.dp)
            Spacer(Modifier.width(12.dp))
            Text(promptHeading(prompt), style = if (asking) Term.title17.copy(lineHeight = 22.sp) else Term.title17, color = TermColors.text, modifier = Modifier.weight(1f))
            if (busy) CircularProgressIndicator(Modifier.size(16.dp), color = TermColors.dim, strokeWidth = 2.dp)
            // In the header, so it never competes with the options for room on a short screen.
            if (onTerminal != null) TextKey(TERMINAL_LINK, color = TermColors.dim, bold = true, onClick = onTerminal)
        }
        note?.let { Text(it, style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = Term.waiting) }
        if (readOnly) Text(READ_ONLY_CARD_NOTE, style = Term.small, color = TermColors.dim)
        if (prompt.clipped) Text("Only part of this fits on the phone — the rest is on the PC.", style = Term.small,
            color = Term.waiting)
        if (well.isNotEmpty()) PromptWell(well, Modifier.weight(1f, fill = false))
        if (question != null && question != promptHeading(prompt)) Text(question, style = Term.body, color = TermColors.text)
        val deny = prompt.options.indexOfLast { optionLabel(it.label).startsWith("No", ignoreCase = true) }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            prompt.options.forEachIndexed { i, o ->
                val label = optionLabel(o.label)
                val free = label.startsWith("Type something", ignoreCase = true)
                val primary = i == 0 && !asking && !free
                val refuse = !asking && i == deny
                // A yes that goes on past this once ("don't ask again", "allow all edits"): amber mark, so it is never
                // taken for the plain yes above it.
                val lasting = !asking && !primary && !refuse && label.startsWith("Yes", ignoreCase = true)
                val ink = if (primary) TermColors.bg else if (free) TermColors.dim else TermColors.text
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).alpha(if (choosable) 1f else 0.55f)
                    .clip(CBoxShape.well).background(if (primary) TermColors.accent else TermColors.raisedHigh)
                    .semantics(mergeDescendants = true) { contentDescription = if (o.key.length == 1 && o.key[0].isDigit()) "${o.key}, $label" else label }
                    .clickable(enabled = choosable, role = Role.Button) { onChoose(o) }
                    .padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                    val mark = when { primary -> Glyphs.Tick; refuse -> Glyphs.Close; lasting -> Glyphs.Key; free -> Glyphs.Edit; else -> null }
                    if (mark != null) {
                        Glyph(mark, when { primary -> TermColors.bg; refuse -> Term.failed; lasting -> Term.waiting; else -> TermColors.dim }, 19.dp)
                        Spacer(Modifier.width(12.dp))
                    }
                    Text(label, style = Term.body.copy(fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium), color = ink)
                }
            }
        }
    }
}

/** The prompt card's way to Claude's raw screen (was "Raw screen" + "Show screen", R1 1.3). */
internal const val TERMINAL_LINK = "Terminal ›"

private val ASKS = Regex("""^do you want to""", RegexOption.IGNORE_CASE)
private val DIFF_LINE = Regex("""^\s*\d+\s*([+-])(\s|$)""")

/** How often each turn was composed, counted only while a test asks ([on]): a streaming chat must recompose one turn. */
internal object TurnCounts {
    var on = false
    val seen = HashMap<String, Int>()
    fun count(id: String) { if (on) seen[id] = (seen[id] ?: 0) + 1 }
}

/** What the card is about, before a word is read: a command, an edit, a folder, a question. */
private fun promptGlyph(p: CBoxPrompt): Glyphs = when {
    p.kind == CBoxPrompt.Kind.Question || p.kind == CBoxPrompt.Kind.Menu -> Glyphs.Message
    p.kind == CBoxPrompt.Kind.Trust -> Glyphs.Folder
    p.title.contains("edit", ignoreCase = true) || p.title.contains("write", ignoreCase = true) || p.title.contains("file", ignoreCase = true) -> Glyphs.Edit
    p.title.contains("command", ignoreCase = true) || p.title.contains("bash", ignoreCase = true) -> Glyphs.Terminal
    else -> Glyphs.Hand
}

/** The dialog body in a mono well: wraps (never clipped), scrolls on its own, fading out while there is more below. */
@Composable
private fun PromptWell(lines: List<String>, modifier: Modifier) {
    val kinds = remember(lines) { lines.map { DIFF_LINE.find(it)?.groupValues?.get(1) } }
    val scroll = rememberScrollState()
    val ground = TermColors.bg
    Box(modifier.fillMaxWidth().clip(CBoxShape.well).background(ground.copy(alpha = 0.55f))
        .drawWithContent {
            drawContent()
            if (scroll.canScrollForward) drawRect(Brush.verticalGradient(0f to Color.Transparent, 1f to ground.copy(alpha = 0.9f),
                startY = size.height - 36.dp.toPx(), endY = size.height))
        }
        .verticalScroll(scroll).padding(vertical = 10.dp)) {
        SelectionContainer {
            if (kinds.all { it == null }) Text(lines.joinToString("\n"), style = Term.mono125, color = TermColors.text,
                modifier = Modifier.padding(horizontal = 12.dp))
            else Column {
                lines.forEachIndexed { i, l ->
                    Text(l, style = Term.mono125, color = when (kinds[i]) { "+" -> Term.diffAdd; "-" -> Term.diffDel; else -> TermColors.text },
                        modifier = Modifier.fillMaxWidth()
                            .background(when (kinds[i]) { "+" -> Term.diffAddWell; "-" -> Term.diffDelWell; else -> Color.Transparent })
                            .padding(horizontal = 12.dp))
                }
            }
        }
    }
}

/**
 * The card's body well: the dialog minus its "Do you want to…?" line and minus lines that only repeat the card's heading
 * (R2: a question showed itself twice, heading + well); a question's `☐ Topic` chip line goes too (the heading asks it).
 */
internal fun promptWellLines(prompt: CBoxPrompt, context: List<String> = promptContext(prompt)): List<String> {
    // Claude's own line there says a pick becomes the default, which the PC avoids.
    if (prompt.sessionOnly) return listOf(MODEL_THIS_CHAT)
    val heading = promptHeading(prompt).trim()
    val asking = prompt.kind == CBoxPrompt.Kind.Question || prompt.kind == CBoxPrompt.Kind.Menu
    return dedent(context.filterNot { l ->
        val t = l.trim()
        ASKS.containsMatchIn(t) || (t.isNotEmpty() && t == heading) || (asking && CHIP_LINE.matches(t))
    }).dropWhile(String::isBlank).dropLastWhile(String::isBlank)
}

internal const val MODEL_THIS_CHAT = "Changes this chat only. New chats keep your default."

private val CHIP_LINE = Regex("""^[☐☒✔✓□■]\s.*""")

/** Drops the indent all non-blank lines share (the dialog's box margin). */
internal fun dedent(lines: List<String>): List<String> {
    val cut = lines.filter(String::isNotBlank).minOfOrNull { l -> l.indexOfFirst { !it.isWhitespace() } } ?: 0
    return lines.map { if (it.length >= cut) it.substring(cut) else it.trimStart() }
}

/**
 * An option's label as the card shows it: Claude Code's own words, minus a trailing key hint ("(esc)",
 * "(shift+tab)") and with the home folder as ~ (`C:\Users\User\Desktop\home-hub` → `~\Desktop\home-hub`).
 */
internal fun optionLabel(label: String): String = label
    .replace(Regex("""\s*\((esc|enter|tab|shift\+tab|ctrl\+\w)\)\s*$""", RegexOption.IGNORE_CASE), "")
    .replace(Regex("""[A-Za-z]:\\Users\\[^\\\s]+""", RegexOption.IGNORE_CASE), "~")
    .replace(Regex("""/(home|Users)/[^/\s]+"""), "~")
    .trim()
    // A menu's columns ("Opus 5.6 ✔             For complex work"): the padding is for a terminal.
    .replace(Regex("""\s{2,}"""), " · ")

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
    val shape = CBoxShape.card
    val rows = screenCardLines(prompt)
    Column(Modifier.fillMaxWidth().background(TermColors.raised, shape).border(1.dp, Term.waiting.copy(alpha = 0.35f), shape)
        .padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("!", style = Term.strong.copy(fontWeight = FontWeight.Bold), color = Term.waiting)
            Spacer(Modifier.width(8.dp))
            Text(prompt?.let(::promptHeading) ?: "Claude is waiting for you", style = Term.strong, color = TermColors.text,
                modifier = Modifier.weight(1f))
            if (busy) CircularProgressIndicator(Modifier.size(16.dp), color = TermColors.dim, strokeWidth = 2.dp)
            // R3 2.4: Refresh is an icon key in the header (was a text key).
            CBoxRoundKey(CBoxIcon.Refresh, "Refresh", tint = TermColors.dim, fill = Color.Transparent, iconSize = CBoxIconSize.key,
                modifier = Modifier.defaultMinSize(48.dp, 48.dp), onClick = onRefresh)
        }
        note?.let { Text(it, style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = Term.waiting) }
        error?.let { Text(it, style = Term.small.copy(fontWeight = FontWeight.SemiBold), color = Term.failed) }
        if (readOnly) Text(READ_ONLY_CARD_NOTE, style = Term.small, color = TermColors.dim)
        // R3 2.4: the keys wrap onto two rows (every digit in reach, no sideways scroll). They stay above the snapshot:
        // with the snapshot first (the plan) the after-r3 shot showed the card cut short above the composer hiding 2-9.
        @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
        androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SCREEN_KEYS.forEach { (label, wire) -> ScreenKey(label, wire, enabled, onKey) }
            (1..9).forEach { n -> ScreenKey("$n", "$n", enabled, onKey) }
        }
        Box(Modifier.fillMaxWidth().heightIn(max = 200.dp).background(TermColors.raisedHigh, CBoxShape.well)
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
                .clip(CBoxShape.well).background(TermColors.raisedHigh)
                .semantics(mergeDescendants = true) { contentDescription = if (badge.first().isDigit()) "$badge, ${o.label}" else o.label }
                .clickable(enabled = enabled, role = Role.Button) { onChoose(o) }
                .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(badge, style = Term.small.copy(fontWeight = FontWeight.Bold), color = TermColors.dim,
                    modifier = Modifier.widthIn(min = 18.dp))
                Spacer(Modifier.width(12.dp))
                Text(o.label, style = Term.body.copy(fontWeight = FontWeight.Medium), color = TermColors.text)
            }
        }
        // Phone chats only, and only on the user's tap (never opened by itself): the way out when no key gets through.
        if (onTerminal != null) TextKey(RAW_SCREEN_LINK, color = TermColors.dim, bold = true, onClick = onTerminal)
    }
}

@Composable
private fun ScreenKey(label: String, wire: String, enabled: Boolean, onKey: (String) -> Unit) {
    Box(Modifier.heightIn(min = 44.dp).widthIn(min = 44.dp).alpha(if (enabled) 1f else 0.55f)
        .clip(CBoxShape.small).background(TermColors.raisedHigh)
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
                     bold: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    // [description]: what TalkBack reads for a symbol-only key ("+" would be read as "plus").
    val a11y = if (description != null) Modifier.semantics { contentDescription = description } else Modifier
    Text(label, style = if (bold) Term.small.copy(fontWeight = FontWeight.Bold) else Term.small,
        color = if (!enabled) TermColors.faint else if (color != Color.Unspecified) color else TermColors.accent,
        // R3 2.4: a 48 dp hit box (was 40); the text sits centred in it.
        modifier = modifier.heightIn(min = 48.dp).wrapContentHeight(Alignment.CenterVertically).then(a11y)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 14.dp))
}

// ---- markdown ----

/**
 * Claude's markdown. [final] is false while the reply streams (an open visual fence is a placeholder then). R2 2.3: one
 * selection across the whole reply (paragraphs, lists, quotes); a finished reply longer than [LONG_REPLY_LINES] shows
 * its first blocks and "Show all · N more lines" (kept per text across recomposition).
 */
@Composable
internal fun MarkdownText(source: String, final: Boolean = true) {
    val blocks = remember(source, final) { Markdown.parse(source, final) }
    var all by rememberSaveable(source.length, source.hashCode()) { mutableStateOf(false) }
    val cut = remember(blocks, final) { if (final) longReplyCut(blocks) else null }
    val shown = if (cut != null && !all) blocks.take(cut.first) else blocks
    SelectionContainer {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (b in shown) when (b) {
            // reference app ClaudeMarkdownView: an accent bar before headings, accent bullets / numbers, an accent quote bar.
            is MdBlock.Heading -> Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(4.dp).height(if (b.level == 1) 22.dp else if (b.level == 2) 20.dp else 17.dp)
                    .background(TermColors.accent, RoundedCornerShape(2.dp)))
                Spacer(Modifier.width(10.dp))
                Text(inline(b.text), style = Term.body.copy(fontSize = if (b.level == 1) 19.sp else if (b.level == 2) 18.sp else 16.sp,
                    lineHeight = 24.sp, fontWeight = if (b.level <= 2) FontWeight.ExtraBold else FontWeight.Bold), color = TermColors.text)
            }
            is MdBlock.Paragraph -> Text(inline(b.text), style = Term.body, color = TermColors.text)
            is MdBlock.Item -> Row(Modifier.padding(start = (b.depth * 18 + if (b.ordinal == null) 3 else 0).dp)) {
                if (b.ordinal != null) Text("${b.ordinal}", style = Term.small.copy(fontWeight = FontWeight.Bold), color = TermColors.accent,
                    modifier = Modifier.padding(top = 1.dp))
                else Text(if (b.depth == 0) "●" else "○", style = Term.tiny.copy(fontSize = 8.sp, fontWeight = FontWeight.Bold),
                    color = TermColors.accent, modifier = Modifier.padding(top = 5.dp))
                Spacer(Modifier.width(10.dp))
                Text(inline(b.text), style = Term.body, color = TermColors.text)
            }
            is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
                Box(Modifier.width(3.dp).fillMaxHeight().background(TermColors.accent.copy(alpha = 0.7f), RoundedCornerShape(2.dp)))
                Spacer(Modifier.width(10.dp))
                Text(inline(b.text), style = Term.body, color = TermColors.text.copy(alpha = 0.8f))
            }
            is MdBlock.Code -> CodeBlock(b)
            is MdBlock.Table -> TableView(b)
            is MdBlock.Visual -> VizFence(b.lang, b.height, b.source, Modifier.fillMaxWidth())
            is MdBlock.VisualPending -> VisualPlaceholder(b)
            MdBlock.Rule -> HorizontalDivider(Modifier.padding(vertical = 4.dp), color = TermColors.rule)
        }
        if (cut != null) TextKey(if (all) "Show less" else "Show all · ${cut.second} more lines", color = TermColors.accent, bold = true) { all = !all }
    }
    }
}

/** A finished reply folds past this many source lines (plan 2.3 "replies longer than ~40 lines fold"). */
internal const val LONG_REPLY_LINES = 40
/** A code block shows this many lines, then "+N lines". */
internal const val CODE_FOLD_LINES = 15

/**
 * Where a long reply is cut: (blocks kept, rough lines left out), or null when it is short enough. Keeps whole blocks
 * up to ~30 lines (at least one), so a fold never splits a paragraph, a table or a code block.
 */
internal fun longReplyCut(blocks: List<MdBlock>): Pair<Int, Int>? {
    val lines = blocks.map(::blockLines)
    val total = lines.sum()
    if (total <= LONG_REPLY_LINES) return null
    var kept = 0
    var used = 0
    while (kept < blocks.size && (kept == 0 || used + lines[kept] <= 30)) { used += lines[kept]; kept++ }
    return if (kept >= blocks.size) null else kept to (total - used)
}

/** A block's height in rough lines (a paragraph wraps at ~45 characters on a phone). */
private fun blockLines(b: MdBlock): Int = when (b) {
    is MdBlock.Paragraph -> 1 + b.text.length / 45
    is MdBlock.Item -> 1 + b.text.length / 45
    is MdBlock.Quote -> 1 + b.text.length / 45
    is MdBlock.Code -> 2 + minOf(b.text.lines().size, CODE_FOLD_LINES + 1)
    is MdBlock.Table -> 1 + b.rows.size
    is MdBlock.Visual, is MdBlock.VisualPending -> 10
    is MdBlock.Heading, MdBlock.Rule -> 1
}

/**
 * A code block (R2 2.3): language and a Copy key on top, the code in a 12 dp well scrolling sideways; past
 * [CODE_FOLD_LINES] lines it folds to "+N lines".
 */
@Composable
private fun CodeBlock(b: MdBlock.Code) {
    val clipboard = LocalClipboardManager.current
    val lines = remember(b.text) { b.text.lines() }
    var open by rememberSaveable(b.text.hashCode()) { mutableStateOf(false) }
    var copied by remember(b.text) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_500); copied = false } }
    val folds = lines.size > CODE_FOLD_LINES + 2
    Column(Modifier.fillMaxWidth().background(TermColors.raisedHigh, CBoxShape.well)) {
        Row(Modifier.fillMaxWidth().height(40.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(b.lang.ifBlank { "code" }, style = Term.label, color = TermColors.dim, modifier = Modifier.weight(1f))
            IconKey(if (copied) CBoxIcon.Check else CBoxIcon.Copy, if (copied) "Copied" else "Copy code",
                if (copied) Term.ok else TermColors.dim) { clipboard.setText(AnnotatedString(b.text)); copied = true }
        }
        b.note?.let { Text("⚠ $it", style = Term.label, color = Term.waiting, modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 4.dp)) }
        Text(if (folds && !open) lines.take(CODE_FOLD_LINES).joinToString("\n") else b.text, style = Term.mono125, color = TermColors.text,
            softWrap = false, modifier = Modifier.horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp,
                bottom = if (folds) 0.dp else 12.dp))
        if (folds) TextKey(if (open) "Show less" else "+${lines.size - CODE_FOLD_LINES} lines", color = TermColors.accent, bold = true,
            modifier = Modifier.padding(start = 8.dp)) { open = !open }
    }
}

/** A visual fence still being written: its reserved height, so the reply doesn't jump when it lands. */
@Composable
private fun VisualPlaceholder(b: MdBlock.VisualPending) {
    val shape = CBoxShape.well
    val what = when (b.lang) { "chart" -> "Drawing chart…"; "mermaid" -> "Drawing diagram…"; else -> "Writing HTML…" }
    Box(Modifier.fillMaxWidth().height(b.height.dp).background(TermColors.raised, shape)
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
    // R2 2.3: a table wider than the phone scrolls sideways; the edge that has more fades into the background.
    val scroll = rememberScrollState()
    val bg = TermColors.bg
    Box(Modifier.drawWithContent {
        drawContent()
        val w = 28.dp.toPx()
        if (scroll.canScrollForward) drawRect(Brush.horizontalGradient(listOf(Color.Transparent, bg), startX = size.width - w, endX = size.width),
            topLeft = Offset(size.width - w, 0f), size = Size(w, size.height))
        if (scroll.canScrollBackward) drawRect(Brush.horizontalGradient(listOf(bg, Color.Transparent), startX = 0f, endX = w),
            size = Size(w, size.height))
    }) {
    Column(Modifier.horizontalScroll(scroll).clip(CBoxShape.well).background(TermColors.raised)) {
        (listOf(t.header) + t.rows).forEachIndexed { r, row ->
            if (r > 1) HorizontalDivider(Modifier.width(widths.sum().dp), thickness = 0.5.dp, color = TermColors.rule.copy(alpha = 0.5f))
            Row(Modifier.background(if (r == 0) TermColors.raisedHigh else Color.Transparent)) {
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
                    .clip(RoundedCornerShape(50)).background(TermColors.raised).border(0.5.dp, TermColors.rule, RoundedCornerShape(50))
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
                    // R2 2.2: peach means live or tappable: inline code keeps the text colour on its subtle well, only links are peach.
                    color = when { url != null -> accent; else -> Color.Unspecified },
                    textDecoration = TextDecoration.combine(listOfNotNull(
                        TextDecoration.Underline.takeIf { url != null && pill == null }, TextDecoration.LineThrough.takeIf { s.strike })),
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
