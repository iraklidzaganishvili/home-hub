package com.ikohub.claude

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

// 1.6.4 K8: the "/" command popup over the composer and the sheet a command's menu opens in, laid out like reference app 0.10.1's
// CBoxSlashPopup.swift (colours + font are the user's). Pure rules are in CBoxSlash.kt.

private val ROW_HEIGHT = 52.dp
private val MAX_HEIGHT = 300.dp

/**
 * The list above the field while the user types "/…". Tap a row: run it (or put "/name " in the field when it needs an
 * argument); a long-press always puts it in the field. R3 2.4: no per-row ↖ key any more (it read as clutter), the
 * list opens scrolled to its top and starts again there as the query changes (prefix matches come first).
 */
@Composable
internal fun CBoxSlashPopup(commands: List<CBoxSlashCommand>, query: String, loading: Boolean, failed: Boolean,
                            onPick: (CBoxSlashCommand, Boolean) -> Unit, onRetry: () -> Unit) {
    val rows = remember(commands, query) { CBoxSlash.filter(commands, query) }
    val shape = RoundedCornerShape(12.dp)
    Column(Modifier.fillMaxWidth().background(TermColors.raised, shape).border(0.5.dp, TermColors.rule, shape)
        .semantics { contentDescription = "Commands" }) {
        if (rows.isEmpty()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    loading && commands.isEmpty() -> {
                        CircularProgressIndicator(Modifier.size(14.dp), color = TermColors.dim, strokeWidth = 1.5.dp)
                        Text("Loading commands…", style = Term.small, color = TermColors.dim)
                    }
                    failed && commands.isEmpty() -> {
                        Text("Couldn't load commands. A typed one still sends.", style = Term.small, color = TermColors.dim,
                            modifier = Modifier.weight(1f))
                        Box(Modifier.heightIn(min = 44.dp).clickable(role = Role.Button, onClick = onRetry).padding(horizontal = 6.dp),
                            contentAlignment = Alignment.Center) {
                            Text("Retry", style = Term.small, color = TermColors.accent)
                        }
                    }
                    else -> Text(if (query.isEmpty()) "No commands" else "No command matches /$query", style = Term.small,
                        color = TermColors.dim)
                }
            }
        } else {
            val list = rememberLazyListState()
            LaunchedEffect(query) { list.scrollToItem(0) }
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = MAX_HEIGHT), state = list) {
                itemsIndexed(rows, key = { _, c -> c.name }) { i, c ->
                    SlashRow(c, onPick)
                    if (i < rows.lastIndex) HorizontalDivider(Modifier.padding(start = 16.dp), thickness = 0.5.dp, color = TermColors.rule)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SlashRow(c: CBoxSlashCommand, onPick: (CBoxSlashCommand, Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val hint = if (c.needsArgument) "Puts it in the message field" else "Runs it in this session"
        Column(Modifier.weight(1f).heightIn(min = ROW_HEIGHT)
            .semantics(mergeDescendants = true) {
                contentDescription = CBoxSlash.speech(c); onClick(hint) { onPick(c, false); true }
                onLongClick("Put ${c.slash} in the message field") { onPick(c, true); true }
            }
            .combinedClickable(role = Role.Button, onLongClick = { onPick(c, true) }) { onPick(c, false) }
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 6.dp), verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(c.slash, style = Term.strong, color = TermColors.text, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                    modifier = Modifier.weight(1f, fill = false))
                c.argumentHint?.takeIf { it.isNotEmpty() }?.let {
                    Text(it, style = Term.tiny, color = TermColors.faint, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false))
                }
                Spacer(Modifier.weight(0.0001f))
                if (c.menu) MenuGlyph(TermColors.dim, 13.dp)
                c.tag?.let {
                    Text(it, style = Term.tiny, color = TermColors.dim,
                        modifier = Modifier.background(TermColors.raisedHigh, RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 1.dp))
                }
            }
            if (c.description.isNotEmpty()) Text(c.description, style = Term.tiny, color = TermColors.dim, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
        }
    }
}

/** list.bullet.rectangle: a rounded box with three lines. */
@Composable
private fun MenuGlyph(tint: Color, size: Dp) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width
        val sw = w * 0.09f
        drawRoundRect(tint, style = Stroke(sw), cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.18f))
        for (k in 1..3) {
            val y = w * (0.12f + 0.19f * k)
            drawLine(tint, Offset(w * 0.26f, y), Offset(w * 0.74f, y), sw, StrokeCap.Round)
        }
    }
}

/**
 * The menu a "/" command opened in Claude Code (/model, /config …), as a sheet: the options the PC parsed off the
 * screen, one tap each (the prompt card), or "Waiting for Claude…" until it shows. Cancel (Esc) closes Claude's menu
 * without choosing; it is off unless the prompt is still open and no pick is in flight. The composer closes the sheet
 * once the prompt is gone.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CBoxSlashMenuSheet(s: CBoxSession, picking: Boolean, slash: CBoxSlashStore,
                                onChoose: (CBoxPrompt, CBoxOption) -> Unit, onKey: (String) -> Unit,
                                onRawScreen: (() -> Unit)?, onClose: () -> Unit,
                                notes: Map<String, Long> = emptyMap(), error: String? = null, onDismissError: () -> Unit = {}) {
    var cancelling by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val canCancel = !cancelling && CBoxSlashMenuArm.canCancel(s, picking)
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false),
        containerColor = TermColors.bg) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp)
            .navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            val p = s.prompt
            if (s.state == CBoxState.Waiting && p != null) {
                PromptCard(p, busy = picking, note = promptNote(notes[s.id], p.revision),
                    onChoose = { o -> slash.armBriefly(s.id); onChoose(p, o) }, onTerminal = onRawScreen)
            } else {
                Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center) {
                    CircularProgressIndicator(Modifier.size(14.dp), color = TermColors.dim, strokeWidth = 1.5.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Waiting for Claude…", style = Term.small, color = TermColors.dim)
                }
            }
            // The screen's error line sits under the sheet's scrim: a failed pick / Cancel says so here instead.
            error?.let { e ->
                Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(onClickLabel = "Dismiss", onClick = onDismissError)
                    .semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("! ", style = Term.small, color = Term.failed)
                    Text(e, style = Term.small, color = Term.failed, modifier = Modifier.weight(1f))
                }
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp)).background(TermColors.raised)
                .semantics { contentDescription = "Cancel (Esc), closes Claude's menu without choosing"; if (!canCancel) disabled() }
                .clickable(enabled = canCancel, role = Role.Button) {
                    cancelling = true
                    scope.launch {
                        val ok = slash.cancelMenu(s.id)
                        cancelling = false
                        if (ok) onClose()
                    }
                }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                if (cancelling) {
                    CircularProgressIndicator(Modifier.size(14.dp), color = TermColors.dim, strokeWidth = 1.5.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text("Cancel (Esc)", style = Term.strong, color = if (canCancel) TermColors.text.copy(alpha = 0.85f) else TermColors.faint)
            }
        }
    }
}
