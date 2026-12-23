package com.ikohub.claude

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// ---- R2: a reply drawn from pc-agent's ordered `blocks` (text and tool rows in run order, markers, lazy output) ----

/** A reply's blocks grouped for drawing: text, a run of steps on one rail, or a marker. [key] is stable across re-sends. */
@Immutable
internal sealed interface TurnPiece {
    val key: String
    data class Text(val text: String, override val key: String) : TurnPiece
    data class Steps(val steps: List<Step>, override val key: String) : TurnPiece
    data class Compacted(val tokens: Long?, override val key: String) : TurnPiece
    data class Recap(val text: String, override val key: String) : TurnPiece
}

internal object CBoxBlocks {
    /** Typed tool block → the row model R1's view draws. The label is pc-agent's short name ("Bash", "Library"). */
    fun toolRow(b: CBoxBlock.Tool, streaming: Boolean, state: CBoxState?): ToolRow {
        val name = b.label.ifBlank { b.name }.ifBlank { "Tool" }
        val kind = when (name) {
            "Bash", "PowerShell" -> ToolRow.Kind.Command
            "Read", "Edit", "Write", "Fetch" -> ToolRow.Kind.Path
            else -> ToolRow.Kind.Other
        }
        return ToolRow(name, b.summary.trim(), kind, status(b.status, streaming, state), id = b.id, desc = b.desc,
            note = b.note, errorLine = b.errorLine, preview = b.preview.dropLastWhile(String::isBlank),
            outputLines = b.outputLines, diff = b.diff?.takeIf { it.hunks.isNotEmpty() || it.added + it.removed > 0 })
    }

    /**
     * A running call is live only while its reply streams and the chat works: waiting = the card is about it; a reply
     * no longer streaming = stopped (the PC says so too); the link down (null) = unknown, never green on old news.
     */
    fun status(s: CBoxBlock.ToolStatus, streaming: Boolean, state: CBoxState?): ToolRow.Status = when (s) {
        CBoxBlock.ToolStatus.Ok -> ToolRow.Status.Done
        CBoxBlock.ToolStatus.Error -> ToolRow.Status.Failed
        CBoxBlock.ToolStatus.Stopped -> ToolRow.Status.Stopped
        CBoxBlock.ToolStatus.Running -> when {
            !streaming -> ToolRow.Status.Stopped
            state == CBoxState.Working -> ToolRow.Status.Running
            state == CBoxState.Waiting -> ToolRow.Status.Waiting
            else -> ToolRow.Status.Unknown
        }
    }

    /** The blocks in order; tool / thinking / note / elided runs become one [TurnPiece.Steps] between the texts. */
    fun pieces(blocks: List<CBoxBlock>, streaming: Boolean, state: CBoxState?): List<TurnPiece> = buildList {
        var run = mutableListOf<Step>()
        var runKey: String? = null
        fun flush() {
            if (run.isNotEmpty()) add(TurnPiece.Steps(run, "s:" + (runKey ?: "$size")))
            run = mutableListOf(); runKey = null
        }
        blocks.forEachIndexed { i, b ->
            when (b) {
                is CBoxBlock.Text -> { flush(); add(TurnPiece.Text(b.text, "t$i")) }
                is CBoxBlock.Tool -> {
                    if (runKey == null && b.id.isNotEmpty()) runKey = b.id
                    run += Step.Tool(toolRow(b, streaming, state))
                }
                is CBoxBlock.Note -> run += Step.Tool(CBoxToolRows.parse(b.text))
                is CBoxBlock.Thinking -> run += Step.Thinking(b.secs)
                is CBoxBlock.Elided -> run += Step.Elided(b.tools)
                is CBoxBlock.Compacted -> { flush(); add(TurnPiece.Compacted(b.tokens, "c$i")) }
                is CBoxBlock.Recap -> { flush(); add(TurnPiece.Recap(b.text, "r$i")) }
            }
        }
        flush()
    }

    /** A finished turn's one fold row: `7 steps · 1 failed · 3 Bash · …`, or "Thought for 8s" when it only thought. */
    fun foldSummary(pieces: List<TurnPiece>): String? {
        val steps = pieces.filterIsInstance<TurnPiece.Steps>().flatMap { it.steps }
        val rows = steps.filterIsInstance<Step.Tool>().map { it.row }
        val elided = steps.filterIsInstance<Step.Elided>().sumOf { it.tools }
        if (rows.isEmpty() && elided == 0) return steps.filterIsInstance<Step.Thinking>().firstOrNull()?.let { thoughtText(it.secs) }
        return CBoxToolRows.summary(rows, elided)
    }

    /** Key of the run the folded turn's one summary row stands in for: the first run after a text, else the first run. */
    fun foldAt(pieces: List<TurnPiece>): String? {
        val firstText = pieces.indexOfFirst { it is TurnPiece.Text }
        return (pieces.drop(firstText + 1).firstOrNull { it is TurnPiece.Steps } ?: pieces.firstOrNull { it is TurnPiece.Steps })?.key
    }

    fun thoughtText(secs: Int?): String = if (secs == null) "Thought" else "Thought for " + clock(secs.toLong())

    fun elidedText(tools: Int): String = when {
        tools == 1 -> "1 earlier step not shown"
        tools > 1 -> "$tools earlier steps not shown"
        else -> "Earlier steps not shown"
    }

    /** "Worked for 2m 05s" (turn footer). */
    fun workedText(secs: Long): String = "Worked for " + clock(secs)

    /** "Conversation compacted (259k tokens)". */
    fun compactedText(tokens: Long?): String = "Conversation compacted" + (tokens?.let { t ->
        " (" + (if (t >= 1000) "${(t + 500) / 1000}k" else "$t") + " tokens)"
    } ?: "")

    /** "8s", "2m 05s", "1h 05m". */
    fun clock(secs: Long): String {
        val s = secs.coerceAtLeast(0)
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m ${"%02d".format(s % 60)}s"
            else -> "${s / 3600}h ${"%02d".format((s % 3600) / 60)}m"
        }
    }

    /** Diff lines with their numbers: `-` the old file's, the rest the new file's. Hunks are joined by a null (a gap). */
    fun numbered(hunks: List<CBoxHunk>): List<Pair<Int, String>?> = buildList {
        hunks.forEachIndexed { h, hunk ->
            if (h > 0) add(null)
            var old = hunk.oldStart
            var new = hunk.newStart
            for (l in hunk.lines) when (l.firstOrNull()) {
                '-' -> add(old++ to l)
                '+' -> add(new++ to l)
                else -> { add(new to l); old++; new++ }
            }
        }
    }

    /** At most [FULL_LINES] lines / [FULL_CHARS] characters of a full output drawn at once (the PC sends up to 256 KB). */
    const val FULL_LINES = 400
    const val FULL_CHARS = 60_000
}

/**
 * The body of a reply that carries `blocks`: the pieces in order. Live: every run of steps open, the last
 * [CBoxToolRows.LIVE_TAIL] rows each. Finished: the texts and markers stay, every run folds into one `▸ N steps · …` row
 * where the first run was (the user's R2 choice); a tap opens all of them in place.
 */
@Composable
internal fun BlockTurnBody(m: CBoxMessage, state: CBoxState?) {
    val streaming = m.status == CBoxMessage.Status.Streaming
    val pieces = remember(m.blocks, streaming, state) { CBoxBlocks.pieces(m.blocks, streaming, state) }
    val summary = remember(pieces, streaming) { if (streaming) null else CBoxBlocks.foldSummary(pieces) }
    var open by rememberSaveable("turn:" + m.id) { mutableStateOf(false) }
    val lastText = pieces.lastOrNull { it is TurnPiece.Text }
    // The fold row sits where the first run after a text was (mockup 2: under the opening words), else at the first run.
    val foldAt = remember(pieces) { CBoxBlocks.foldAt(pieces) }
    for (p in pieces) key(p.key) {
        when (p) {
            is TurnPiece.Text -> MarkdownText(p.text, final = !streaming || p !== lastText)
            is TurnPiece.Steps -> when {
                summary == null -> StepRows(p.steps, tail = streaming, key = m.id + p.key)
                else -> {
                    if (p.key == foldAt) FoldRow(summary, open, chevron = true) { open = !open }
                    FoldBody(open) { StepRows(p.steps, tail = false, key = m.id + p.key) }
                }
            }
            is TurnPiece.Compacted -> CompactedDivider(p.tokens)
            is TurnPiece.Recap -> RecapCard(p.text)
        }
    }
}

/** A thin rule with "Conversation compacted (259k tokens)" in the middle. */
@Composable
private fun CompactedDivider(tokens: Long?) {
    val text = CBoxBlocks.compactedText(tokens)
    Row(Modifier.fillMaxWidth().padding(vertical = CBoxSpace.s).semantics(mergeDescendants = true) { contentDescription = text },
        verticalAlignment = Alignment.CenterVertically) {
        HorizontalDivider(Modifier.weight(1f), color = TermColors.rule)
        Text(text, style = Term.label, color = TermColors.dim, maxLines = 1, modifier = Modifier.padding(horizontal = CBoxSpace.m))
        HorizontalDivider(Modifier.weight(1f), color = TermColors.rule)
    }
}

/** Claude Code's "while you were away" recap: a raised card, its own heading. */
@Composable
private fun RecapCard(text: String) {
    Column(Modifier.fillMaxWidth().background(TermColors.raised, CBoxShape.well).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(CBoxSpace.xs)) {
        Text("While you were away", style = Term.label, color = TermColors.dim, modifier = Modifier.semantics { heading() })
        Text(text, style = Term.body, color = TermColors.text)
    }
}

// ---- tool detail: preview, diff, "Show full output" ----

/** Per (chat, tool id) state of a "Show full output" fetch; kept by the model for the screen's life. */
internal class CBoxToolOutputs(private val fetch: suspend (String, String) -> CBoxToolDetail, private val scope: CoroutineScope) {
    sealed interface State {
        data object Loading : State
        data class Loaded(val detail: CBoxToolDetail) : State
        data class Failed(val message: String) : State
    }

    private val states = mutableStateMapOf<String, State>()

    fun state(sessionId: String, toolId: String): State? = states["$sessionId/$toolId"]

    /** Fetches once; a failed fetch can be asked again. Never blocks: the row shows Loading meanwhile. */
    fun load(sessionId: String, toolId: String) {
        val k = "$sessionId/$toolId"
        if (toolId.isEmpty() || states[k] is State.Loading || states[k] is State.Loaded) return
        states[k] = State.Loading
        scope.launch {
            states[k] = try {
                State.Loaded(fetch(sessionId, toolId))
            } catch (e: CancellationException) {
                states.remove(k); throw e
            } catch (e: Exception) {
                State.Failed(toolOutputError(e))
            }
        }
    }
}

/** A failed fetch in words: 404 = this PC can't serve it (older pc-agent, or the call left the transcript). */
internal fun toolOutputError(e: Exception): String = when {
    e is CBoxHttpException && e.code == 404 -> "The PC doesn't have this output."
    else -> "Couldn't load the output."
}

/** The tool outputs of the chat on screen, bound to its id (null = no fetching here, e.g. a preview). */
@Stable
internal class ToolOutputHost(val sessionId: String, private val outputs: CBoxToolOutputs) {
    fun state(toolId: String) = outputs.state(sessionId, toolId)
    fun load(toolId: String) = outputs.load(sessionId, toolId)
}

internal val LocalToolOutputs = staticCompositionLocalOf<ToolOutputHost?> { null }

/**
 * Under an open row: Claude's description and note, then the diff (Edit / Write) or the output preview, then "Show full
 * output" (fetched on tap, with its loading / error states; the list never waits for it).
 */
@Composable
internal fun ToolDetail(r: ToolRow, modifier: Modifier) {
    val host = LocalToolOutputs.current
    val fetched = if (r.id.isEmpty()) null else host?.state(r.id)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        r.desc?.takeIf { it != r.arg }?.let { Text(it, style = Term.small, color = TermColors.dim) }
        r.note?.let { Text(it, style = Term.label, color = TermColors.dim) }
        when {
            fetched is CBoxToolOutputs.State.Loaded -> FullOutput(fetched.detail, r)
            r.diff != null && r.diff.hunks.isNotEmpty() -> DiffWell(r.diff.hunks)
            r.preview.isNotEmpty() -> OutputWell(r.preview, errorLine = r.errorLine?.trim()?.takeIf { r.status == ToolRow.Status.Failed })
        }
        val more = fullKey(r)
        if (host != null && more != null && fetched !is CBoxToolOutputs.State.Loaded) when (fetched) {
            CBoxToolOutputs.State.Loading -> Row(Modifier.heightIn(min = CBoxSpace.touch), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(14.dp), color = TermColors.dim, strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("Loading output…", style = Term.label, color = TermColors.dim)
            }
            is CBoxToolOutputs.State.Failed -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(fetched.message, style = Term.small, color = Term.failed, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(8.dp))
                TextKey("Try again", color = TermColors.text, bold = true) { host.load(r.id) }
            }
            else -> TextKey(more, color = TermColors.accent, bold = true) { host.load(r.id) }
        }
    }
}

/** The "show more" key a row offers, or null: not while it runs, not for a whole diff, not without an id. */
internal fun fullKey(r: ToolRow): String? {
    if (r.id.isEmpty() || r.status == ToolRow.Status.Running || r.status == ToolRow.Status.Waiting) return null
    val diff = r.diff
    if (diff != null && diff.hunks.isNotEmpty()) return if (diff.truncated) "Show full diff" else null
    val n = r.outputLines
    if (n != null && n <= r.preview.size) return null
    return "Show full output" + if (n != null && n > 1) " · $n lines" else ""
}

/** Output lines in a well, one row each (cut at the edge): the preview's ≤3 lines; a failed call's error line in coral. */
@Composable
private fun OutputWell(lines: List<String>, errorLine: String?) {
    Column(Modifier.fillMaxWidth().background(TermColors.raisedHigh, CBoxShape.well).padding(horizontal = 12.dp, vertical = 8.dp)) {
        lines.forEach { l ->
            Text(l, style = Term.mono125, color = if (errorLine != null && l.trim() == errorLine) Term.failed else TermColors.text, maxLines = 1,
                softWrap = false, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The fetched call: its diff (whole) or its output, scrollable both ways in a well of at most 360 dp. */
@Composable
private fun FullOutput(d: CBoxToolDetail, r: ToolRow) {
    val diff = d.diff
    if (diff != null && diff.hunks.isNotEmpty() && r.diff != null) { DiffWell(diff.hunks, maxHeight = 360); return }
    val (text, note) = remember(d) { fullText(d) }
    if (text.isEmpty()) {
        Text(note ?: "No output", style = Term.label, color = TermColors.dim)
        return
    }
    Box(Modifier.fillMaxWidth().heightIn(max = 360.dp).clip(CBoxShape.well).background(TermColors.raisedHigh)
        .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp)) {
        SelectionContainer {
            Text(text, style = Term.mono125, color = TermColors.text, softWrap = false, modifier = Modifier.horizontalScroll(rememberScrollState()))
        }
    }
    note?.let { Text(it, style = Term.label, color = TermColors.dim) }
}

/** The text drawn for a fetched output (capped, [CBoxBlocks.FULL_LINES]) and a note on what was left out. */
internal fun fullText(d: CBoxToolDetail): Pair<String, String?> {
    val lines = d.output.trimEnd().lines()
    var text = lines.take(CBoxBlocks.FULL_LINES).joinToString("\n")
    if (text.length > CBoxBlocks.FULL_CHARS) text = text.take(CBoxBlocks.FULL_CHARS)
    val shown = text.count { it == '\n' } + 1
    val total = d.outputLines ?: lines.size
    val notes = buildList {
        if (d.output.isBlank()) add(if (d.images > 0) "${d.images} image${if (d.images > 1) "s" else ""}, not shown on the phone" else "No output")
        else if (shown < total || d.outputTruncated) add("First $shown of $total lines")
        if (d.output.isNotBlank() && d.images > 0) add("${d.images} image${if (d.images > 1) "s" else ""} not shown")
    }
    return (if (d.output.isBlank()) "" else text) to notes.joinToString(" · ").ifEmpty { null }
}

/**
 * A patch as Claude Code draws it: line numbers dim, `+` lines green on a green wash, `-` lines coral on a coral wash,
 * hunks parted by `⋯`. The same colours as the permission card's diff ([PromptWell]). Lines wrap, never clip.
 */
@Composable
internal fun DiffWell(hunks: List<CBoxHunk>, maxHeight: Int? = null) {
    val rows = remember(hunks) { CBoxBlocks.numbered(hunks) }
    val width = remember(rows) { rows.maxOfOrNull { it?.first?.toString()?.length ?: 1 } ?: 1 }
    val faint = TermColors.faint
    val shown = rows.take(CBoxBlocks.FULL_LINES)
    Column(Modifier.fillMaxWidth().then(if (maxHeight != null) Modifier.heightIn(max = maxHeight.dp) else Modifier)
        .clip(CBoxShape.well).background(TermColors.raisedHigh)
        .then(if (maxHeight != null) Modifier.verticalScroll(rememberScrollState()) else Modifier).padding(vertical = 6.dp)) {
        shown.forEach { row ->
            if (row == null) {
                Text("⋯", style = Term.mono125, color = faint, modifier = Modifier.padding(horizontal = 12.dp))
                return@forEach
            }
            val (n, l) = row
            val sign = l.firstOrNull()
            val (fg, wash) = when (sign) {
                '+' -> Term.diffAdd to Term.diffAddWell
                '-' -> Term.diffDel to Term.diffDelWell
                else -> TermColors.text to Color.Transparent
            }
            // The number in its own column, so a wrapped line hangs under the code, not under the number.
            Row(Modifier.fillMaxWidth().background(wash).padding(horizontal = 12.dp)) {
                Text(n.toString().padStart(width) + " ", style = Term.mono125, color = faint, softWrap = false)
                Text(if (sign == '+' || sign == '-' || sign == ' ') l else " $l", style = Term.mono125, color = fg,
                    modifier = Modifier.weight(1f))
            }
        }
        if (rows.size > shown.size) Text("… ${rows.size - shown.size} more lines", style = Term.label, color = TermColors.dim,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
    }
}
